package outbound

import (
	"context"
	"strings"
	"sync"
	"time"

	"github.com/go-gost/core/chain"
	"github.com/go-gost/core/hop"
)

const (
	probeInterval     = 10 * time.Second
	probeTimeout      = 3 * time.Second
	probeFreshness    = 3*probeInterval + probeTimeout
	failureThreshold  = 3
	recoveryThreshold = 2
)

// Bound concurrent probe dials across all services, including stalled routes.
var probeSlots = make(chan struct{}, 32)

type HealthSnapshot struct {
	State             string `json:"state"`
	Eligible          bool   `json:"eligible"`
	CheckedAt         int64  `json:"checkedAt"`
	Failures          int    `json:"failures"`
	Successes         int    `json:"successes"`
	FailureThreshold  int    `json:"failureThreshold"`
	RecoveryThreshold int    `json:"recoveryThreshold"`
	IntervalSeconds   int    `json:"intervalSeconds"`
	TimeoutSeconds    int    `json:"timeoutSeconds"`
}

type targetHealth struct {
	mu                  sync.Mutex
	checkedAt           time.Time
	failures, successes int
	eligible, withdrawn bool
}

func (h *targetHealth) record(ok bool, now time.Time) {
	h.mu.Lock()
	defer h.mu.Unlock()
	if h.expired(now) {
		h.eligible = false
		h.withdrawn = true
		h.failures, h.successes = 0, 0
	}
	h.checkedAt = now
	if ok {
		h.failures = 0
		h.successes = min(h.successes+1, recoveryThreshold)
		if !h.withdrawn || h.successes >= recoveryThreshold {
			h.eligible = true
			h.withdrawn = false
		}
	} else {
		h.successes = 0
		h.failures = min(h.failures+1, failureThreshold)
		if h.failures >= failureThreshold {
			h.eligible = false
			h.withdrawn = true
		}
	}
}

func (h *targetHealth) expired(now time.Time) bool {
	return !h.checkedAt.IsZero() && now.Sub(h.checkedAt) > probeFreshness
}

func (h *targetHealth) canSelect(now time.Time) bool {
	h.mu.Lock()
	defer h.mu.Unlock()
	return h.eligible && !h.expired(now)
}

func (h *targetHealth) snapshot(now time.Time) *HealthSnapshot {
	if h == nil {
		return nil
	}
	h.mu.Lock()
	defer h.mu.Unlock()
	state := "checking"
	eligible := h.eligible
	if !h.checkedAt.IsZero() {
		switch {
		case h.expired(now):
			state = "stale"
			eligible = false
		case h.eligible && h.failures > 0:
			state = "degraded"
		case h.eligible:
			state = "healthy"
		case h.successes > 0:
			state = "recovering"
		case h.withdrawn:
			state = "unhealthy"
		}
	}
	checked := int64(0)
	if !h.checkedAt.IsZero() {
		checked = h.checkedAt.UnixMilli()
	}
	return &HealthSnapshot{
		State: state, Eligible: eligible, CheckedAt: checked,
		Failures: h.failures, Successes: h.successes,
		FailureThreshold: failureThreshold, RecoveryThreshold: recoveryThreshold,
		IntervalSeconds: int(probeInterval / time.Second), TimeoutSeconds: int(probeTimeout / time.Second),
	}
}

// Configure only direct multi-target TCP/relay services. The injected router
// preserves the forwarding interface, resolver, network namespace and chain.
func (r *Routes) SetProbeDialer(dial Dialer) {
	if r == nil || r.tcp == nil || len(r.tcp.Nodes()) < 2 || dial == nil {
		return
	}
	byAddress := make(map[string]*targetHealth)
	for _, entry := range r.rows {
		if entry.protocol == "tcp" {
			h := byAddress[entry.node.Addr]
			if h == nil {
				h = &targetHealth{}
				byAddress[entry.node.Addr] = h
			}
			entry.health = h
		}
	}
	r.probeDial = dial
}

// Select applies health exclusions before the hop's single-candidate shortcut.
// A failed target is never a business-traffic fallback, even if all peers fail.
func (r *Routes) selectTarget(ctx context.Context, hp selectableHop, excluded map[string]struct{}, opts ...hop.SelectOption) *chain.Node {
	if r.probeDial == nil || hp != r.tcp {
		return hp.SelectExcept(ctx, excluded, opts...)
	}
	var blocked map[string]struct{}
	now := time.Now()
	for _, node := range hp.Nodes() {
		entry := r.byNode[node]
		if entry != nil && entry.health != nil && entry.health.canSelect(now) {
			continue
		}
		if blocked == nil {
			blocked = make(map[string]struct{}, len(excluded)+1)
			for address := range excluded {
				blocked[address] = struct{}{}
			}
		}
		blocked[node.Addr] = struct{}{}
	}
	if blocked == nil {
		blocked = excluded
	}
	return hp.SelectExcept(ctx, blocked, opts...)
}

func (r *Routes) Select(ctx context.Context, opts ...hop.SelectOption) *chain.Node {
	var options hop.SelectOptions
	for _, opt := range opts {
		opt(&options)
	}
	hp := r.tcp
	if strings.HasPrefix(options.Network, "udp") {
		hp = r.udp
	}
	if hp == nil {
		if r.Hop != nil {
			return r.Hop.Select(ctx, opts...)
		}
		return nil
	}
	return r.selectTarget(ctx, hp, nil, opts...)
}

func (r *Routes) StartHealth(ctx context.Context) {
	if r == nil {
		return
	}
	r.healthMu.Lock()
	defer r.healthMu.Unlock()
	if r.closed || r.probeDial == nil || r.probeCancel != nil {
		return
	}
	ctx, r.probeCancel = context.WithCancel(ctx)
	done := make(chan struct{})
	r.probeDone = done
	go func() {
		defer close(done)
		ticker := time.NewTicker(probeInterval)
		defer ticker.Stop()
		r.probeCycle(ctx)
		for {
			select {
			case <-ctx.Done():
				return
			case <-ticker.C:
				r.probeCycle(ctx)
			}
		}
	}()
}

func (r *Routes) StopHealth() {
	if r == nil {
		return
	}
	r.healthMu.Lock()
	r.closed = true
	cancel, done := r.probeCancel, r.probeDone
	r.healthMu.Unlock()
	if cancel != nil {
		cancel()
		<-done
	}
}

func (r *Routes) probeCycle(ctx context.Context) {
	jobs := make(chan *route)
	var wg sync.WaitGroup
	for range min(4, len(r.tcp.Nodes())) {
		wg.Add(1)
		go func() {
			defer wg.Done()
			for entry := range jobs {
				r.probeOne(ctx, entry)
			}
		}()
	}
	seen := make(map[*targetHealth]bool)
	for _, entry := range r.rows {
		if entry.protocol != "tcp" || entry.health == nil || seen[entry.health] {
			continue
		}
		seen[entry.health] = true
		select {
		case jobs <- entry:
		case <-ctx.Done():
			close(jobs)
			wg.Wait()
			return
		}
	}
	close(jobs)
	wg.Wait()
}

func (r *Routes) probeOne(parent context.Context, entry *route) {
	select {
	case probeSlots <- struct{}{}:
	case <-parent.Done():
		return
	}
	defer func() { <-probeSlots }()
	if parent.Err() != nil {
		return
	}
	ctx, cancel := context.WithTimeout(parent, probeTimeout)
	defer cancel()
	conn, err := r.probeDial(ctx, entry.node)
	if conn != nil {
		conn.Close()
	}
	// Shutdown/cancellation is not an endpoint failure.
	if parent.Err() != nil {
		return
	}
	entry.health.record(conn != nil && err == nil && ctx.Err() == nil, time.Now())
}

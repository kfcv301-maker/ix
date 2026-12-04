package outbound

import (
	"context"
	"errors"
	"net"
	"regexp"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	"github.com/go-gost/core/chain"
	"github.com/go-gost/core/hop"
)

const (
	maxAttempts   = 8
	dialBudget    = 12 * time.Second
	attemptBudget = 3 * time.Second
)

var serviceName = regexp.MustCompile(`^[0-9]+_[0-9]+_[0-9]+_(tcp|udp|tls)$`)

func ManagedProtocol(service, handler string) string {
	if !serviceName.MatchString(service) {
		return ""
	}
	switch {
	case handler == "tcp" && strings.HasSuffix(service, "_tcp"), handler == "udp" && strings.HasSuffix(service, "_udp"):
		return handler
	case handler == "relay" && strings.HasSuffix(service, "_tls"):
		return "relay"
	default:
		return ""
	}
}

type selectableHop interface {
	hop.Hop
	Nodes() []*chain.Node
	SelectExcept(context.Context, map[string]struct{}, ...hop.SelectOption) *chain.Node
}

type route struct {
	node     *chain.Node
	protocol string
	position int
	upload   atomic.Uint64
	download atomic.Uint64
	active   atomic.Int64
	lastDial atomic.Int64 // Negative Unix milliseconds represent a failed dial.
	health   *targetHealth
}

type Row struct {
	Service  string          `json:"service"`
	Protocol string          `json:"protocol"`
	Position int             `json:"position"`
	Address  string          `json:"address"`
	Strategy string          `json:"strategy"`
	Upload   uint64          `json:"uploadBytes,string"`
	Download uint64          `json:"downloadBytes,string"`
	Active   int64           `json:"active"`
	LastDial int64           `json:"lastDial"`
	Health   *HealthSnapshot `json:"health,omitempty"`
}

type Routes struct {
	hop.Hop
	service     string
	strategy    string
	tcp, udp    selectableHop
	rows        []*route
	byNode      map[*chain.Node]*route
	probeDial   Dialer
	healthMu    sync.Mutex
	probeCancel context.CancelFunc
	probeDone   chan struct{}
	closed      bool
}

func New(service, protocol, strategy string, primary, udp hop.Hop) *Routes {
	r := &Routes{Hop: primary, service: service, strategy: normalizeStrategy(strategy), byNode: make(map[*chain.Node]*route)}
	if protocol != "udp" {
		r.tcp, _ = primary.(selectableHop)
		r.add(r.tcp, "tcp")
	}
	if protocol != "tcp" {
		r.udp, _ = udp.(selectableHop)
		r.add(r.udp, "udp")
	}
	return r
}

func normalizeStrategy(strategy string) string {
	switch strategy {
	case "random", "rand":
		return "rand"
	case "fifo", "ha":
		return "fifo"
	case "hash":
		return "hash"
	default:
		return "round"
	}
}

func (r *Routes) add(h selectableHop, protocol string) {
	if h == nil {
		return
	}
	for index, node := range h.Nodes() {
		// Panel forwarders use host:port. Only keep addresses that fit in a
		// bounded control message. Routing still works for every parsed node.
		host, port, err := net.SplitHostPort(node.Addr)
		if err != nil || host == "" || port == "" || len(node.Addr) > 262 {
			continue
		}
		entry := &route{node: node, protocol: protocol, position: index + 1}
		r.rows = append(r.rows, entry)
		r.byNode[node] = entry
	}
}

func (r *Routes) Len() int {
	if r == nil {
		return 0
	}
	return len(r.rows)
}

func (r *Routes) Row(index int) Row {
	entry := r.rows[index]
	return Row{
		Service: r.service, Protocol: entry.protocol, Position: entry.position,
		Address: entry.node.Addr, Strategy: r.strategy, Upload: entry.upload.Load(),
		Download: entry.download.Load(), Active: entry.active.Load(), LastDial: entry.lastDial.Load(),
		Health: entry.health.snapshot(time.Now()),
	}
}

type Dialer func(context.Context, *chain.Node) (net.Conn, error)

var ErrNoTarget = errors.New("target not available")

// Dial may try another destination only before returning an outbound connection.
// Once returned, the caller writes any protocol headers and relays the stream once.
func Dial(ctx context.Context, h hop.Hop, network string, dial Dialer, opts ...hop.SelectOption) (*chain.Node, net.Conn, *route, error) {
	r, _ := h.(*Routes)
	var hp selectableHop
	if r != nil {
		if strings.HasPrefix(network, "udp") {
			hp = r.udp
		} else {
			hp = r.tcp
		}
	}
	if hp == nil {
		target := &chain.Node{}
		if h != nil {
			target = h.Select(ctx, opts...)
		}
		if target == nil {
			return nil, nil, nil, ErrNoTarget
		}
		conn, err := dial(ctx, target)
		mark(target, err)
		return target, conn, nil, err
	}

	limit := 1
	if strings.HasPrefix(network, "tcp") && len(hp.Nodes()) > 1 {
		limit = min(len(hp.Nodes()), maxAttempts)
		var cancel context.CancelFunc
		ctx, cancel = context.WithTimeout(ctx, dialBudget)
		defer cancel()
	}
	var excluded map[string]struct{}
	if limit > 1 {
		excluded = make(map[string]struct{}, limit)
	}
	var lastTarget *chain.Node
	lastErr := ErrNoTarget
	for attempt := 0; attempt < limit && ctx.Err() == nil; attempt++ {
		target := r.selectTarget(ctx, hp, excluded, opts...)
		if target == nil {
			break
		}

		attemptCtx := ctx
		var cancel context.CancelFunc
		if limit > 1 {
			attemptCtx, cancel = context.WithTimeout(ctx, attemptBudget)
		}
		conn, err := dial(attemptCtx, target)
		if cancel != nil {
			cancel()
		}
		if err == nil {
			observe(target, r.byNode[target], nil)
			return target, conn, r.byNode[target], nil
		}
		if ctx.Err() == nil {
			observe(target, r.byNode[target], err)
		}
		lastTarget, lastErr = target, err
		if excluded != nil {
			excluded[target.Addr] = struct{}{}
		}
	}
	return lastTarget, nil, nil, lastErr
}

func mark(target *chain.Node, err error) {
	if marker := target.Marker(); marker != nil {
		if err != nil {
			marker.Mark()
		} else {
			marker.Reset()
		}
	}
}

func observe(target *chain.Node, entry *route, err error) {
	// Active health owns eligibility. Real traffic must not introduce the
	// legacy ten-minute cooldown or clear a probe-confirmed failure.
	if entry == nil || entry.health == nil {
		mark(target, err)
	}
	if entry != nil {
		now := time.Now().UnixMilli()
		if err != nil {
			now = -now
		}
		entry.lastDial.Store(now)
	}
}

type meteredConn struct {
	net.Conn
	route *route
}

func Meter(conn net.Conn, entry *route) (net.Conn, func()) {
	if entry == nil {
		return conn, func() {}
	}
	entry.active.Add(1)
	return &meteredConn{Conn: conn, route: entry}, func() { entry.active.Add(-1) }
}

func (c *meteredConn) Read(p []byte) (int, error) {
	n, err := c.Conn.Read(p)
	c.route.download.Add(uint64(n))
	return n, err
}

func (c *meteredConn) Write(p []byte) (int, error) {
	n, err := c.Conn.Write(p)
	c.route.upload.Add(uint64(n))
	return n, err
}

package outbound

import (
	"context"
	"errors"
	"io"
	"net"
	"sync/atomic"
	"testing"
	"time"

	"github.com/go-gost/core/chain"
	"github.com/go-gost/x/config"
	selectorParser "github.com/go-gost/x/config/parsing/selector"
	xhop "github.com/go-gost/x/hop"
	xlogger "github.com/go-gost/x/logger"
)

func healthRoutes(t *testing.T, strategy string, addresses ...string) *Routes {
	t.Helper()
	nodes := make([]*chain.Node, 0, len(addresses))
	for _, address := range addresses {
		nodes = append(nodes, chain.NewNode(address, address))
	}
	h := xhop.NewHop(
		xhop.NodeOption(nodes...),
		xhop.SelectorOption(selectorParser.ParseNodeSelector(&config.SelectorConfig{
			Strategy: strategy, MaxFails: 1, FailTimeout: 10 * time.Minute,
		})),
		xhop.LoggerOption(xlogger.NewLogger(xlogger.OutputOption(io.Discard))),
	)
	t.Cleanup(func() { _ = h.(io.Closer).Close() })
	r := New("123_5_34_tcp", "tcp", strategy, h, nil)
	r.SetProbeDialer(func(ctx context.Context, node *chain.Node) (net.Conn, error) {
		return (&net.Dialer{}).DialContext(ctx, "tcp", node.Addr)
	})
	t.Cleanup(r.StopHealth)
	return r
}

func failHealth(h *targetHealth) {
	for range failureThreshold {
		h.record(false, time.Now())
	}
}

func TestTCPHealthConsecutiveFailuresAndRecovery(t *testing.T) {
	h := &targetHealth{}
	if h.snapshot(time.Now()).Eligible {
		t.Fatal("an unprobed target must not receive business traffic")
	}
	h.record(true, time.Now())
	for i := 1; i < failureThreshold; i++ {
		h.record(false, time.Now())
		if !h.snapshot(time.Now()).Eligible {
			t.Fatalf("target withdrawn before %d consecutive failures", failureThreshold)
		}
	}
	h.record(false, time.Now())
	if h.snapshot(time.Now()).Eligible {
		t.Fatal("target was not withdrawn after threshold failures")
	}
	h.record(true, time.Now())
	if h.snapshot(time.Now()).Eligible {
		t.Fatal("one successful probe must not recover a withdrawn target")
	}
	h.record(false, time.Now())
	h.record(true, time.Now())
	if h.snapshot(time.Now()).Eligible {
		t.Fatal("recovery successes must be consecutive")
	}
	h.record(true, time.Now())
	if !h.snapshot(time.Now()).Eligible {
		t.Fatal("two consecutive successful probes should recover target")
	}
}

func TestInitiallyUnavailableTCPHealthRequiresTwoRecoverySuccesses(t *testing.T) {
	h := &targetHealth{}
	failHealth(h)
	h.record(true, time.Now())
	if h.snapshot(time.Now()).Eligible {
		t.Fatal("an initially failed target recovered after only one success")
	}
	h.record(true, time.Now())
	if !h.snapshot(time.Now()).Eligible {
		t.Fatal("initially failed target did not recover after two successes")
	}
}

func TestStaleTCPHealthDoesNotReadmitOnFailedProbe(t *testing.T) {
	h := &targetHealth{}
	h.record(true, time.Now().Add(-4*probeInterval))
	if h.snapshot(time.Now()).Eligible {
		t.Fatal("expired probe results must fail closed")
	}
	h.record(false, time.Now())
	if h.snapshot(time.Now()).Eligible {
		t.Fatal("a failed probe readmitted the stale target")
	}
}

func TestAllStrategiesStrictlyExcludeUnavailableTargets(t *testing.T) {
	for _, strategy := range []string{"fifo", "round", "rand", "hash"} {
		t.Run(strategy, func(t *testing.T) {
			r := healthRoutes(t, strategy, "127.0.0.1:10001", "127.0.0.1:10002")
			for _, entry := range r.rows {
				entry.health.record(true, time.Now())
			}
			failHealth(r.rows[0].health)
			for range 100 {
				selected := r.Select(context.Background())
				if selected == nil || selected.Addr != r.rows[1].node.Addr {
					t.Fatalf("%s selected unavailable primary: %+v", strategy, selected)
				}
			}
			calls := 0
			_, _, _, err := Dial(context.Background(), r, "tcp", func(_ context.Context, node *chain.Node) (net.Conn, error) {
				calls++
				if node.Addr == r.rows[0].node.Addr {
					t.Fatal("failed healthy peer retried an already withdrawn target")
				}
				return nil, errors.New("business dial refused")
			})
			if err == nil || calls != 1 {
				t.Fatalf("expected exactly one failed dial to eligible peer, got %d calls, %v", calls, err)
			}
			failHealth(r.rows[1].health)
			if selected := r.Select(context.Background()); selected != nil {
				t.Fatalf("all targets unavailable but selected %+v", selected)
			}
			_, _, _, err = Dial(context.Background(), r, "tcp", func(context.Context, *chain.Node) (net.Conn, error) {
				t.Fatal("all targets failed but dialed a business target")
				return nil, nil
			})
			if !errors.Is(err, ErrNoTarget) {
				t.Fatalf("all failed must report ErrNoTarget, got %v", err)
			}
		})
	}
}

func TestTCPProbesWithdrawAndRecoverWithoutBusinessTraffic(t *testing.T) {
	listener, err := net.Listen("tcp4", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { listener.Close() })
	address := listener.Addr().String()
	go func() {
		for {
			conn, err := listener.Accept()
			if err != nil {
				return
			}
			conn.Close()
		}
	}()
	r := healthRoutes(t, "fifo", address, "127.0.0.1:0")
	r.probeOne(context.Background(), r.rows[0])
	if !r.rows[0].health.snapshot(time.Now()).Eligible {
		t.Fatal("real TCP listener was not detected")
	}
	listener.Close()
	for range failureThreshold {
		r.probeOne(context.Background(), r.rows[0])
	}
	if r.rows[0].health.snapshot(time.Now()).Eligible {
		t.Fatal("closed listener was not withdrawn by background probes")
	}
	reopened, err := net.Listen("tcp4", address)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { reopened.Close() })
	r.probeOne(context.Background(), r.rows[0])
	if r.rows[0].health.snapshot(time.Now()).Eligible {
		t.Fatal("listener recovered before two successful probes")
	}
	r.probeOne(context.Background(), r.rows[0])
	if !r.rows[0].health.snapshot(time.Now()).Eligible {
		t.Fatal("reopened listener was not recovered without business traffic")
	}
	if r.rows[0].lastDial.Load() != 0 || r.rows[0].upload.Load() != 0 || r.rows[0].download.Load() != 0 {
		t.Fatal("TCP probes contaminated actual forwarding statistics")
	}
}

func TestHealthyTargetDoesNotWaitForUnresponsivePeers(t *testing.T) {
	r := healthRoutes(t, "fifo", "127.0.0.1:10001", "127.0.0.1:10002", "127.0.0.1:10003",
		"127.0.0.1:10004", "127.0.0.1:10005")
	healthy := r.rows[4]
	r.probeDial = func(ctx context.Context, node *chain.Node) (net.Conn, error) {
		if node == healthy.node {
			conn, peer := net.Pipe()
			peer.Close()
			return conn, nil
		}
		<-ctx.Done()
		return nil, ctx.Err()
	}
	r.StartHealth(context.Background())

	deadline := time.NewTimer(time.Second)
	defer deadline.Stop()
	poll := time.NewTicker(time.Millisecond)
	defer poll.Stop()
	for {
		if chosen := r.Select(context.Background()); chosen == healthy.node {
			return
		}
		select {
		case <-poll.C:
		case <-deadline.C:
			t.Fatal("reachable target was held back by unresponsive peers")
		}
	}
}

func TestStopTCPProbesCancelsDialsAndCannotRestart(t *testing.T) {
	r := healthRoutes(t, "fifo", "127.0.0.1:10001", "127.0.0.1:10002")
	started := make(chan struct{}, 2)
	var calls atomic.Int64
	r.probeDial = func(ctx context.Context, _ *chain.Node) (net.Conn, error) {
		calls.Add(1)
		started <- struct{}{}
		<-ctx.Done()
		return nil, ctx.Err()
	}
	r.StartHealth(context.Background())
	for range 2 {
		select {
		case <-started:
		case <-time.After(time.Second):
			t.Fatal("initial probe did not start")
		}
	}
	done := make(chan struct{})
	go func() { r.StopHealth(); close(done) }()
	select {
	case <-done:
	case <-time.After(time.Second):
		t.Fatal("stopping service did not cancel its probes")
	}
	r.StartHealth(context.Background())
	if calls.Load() != 2 {
		t.Fatal("stopped service launched more probes")
	}
	for _, entry := range r.rows {
		if entry.health.snapshot(time.Now()).Failures != 0 {
			t.Fatal("service shutdown was counted as an endpoint failure")
		}
	}
}

package socket

import (
	"encoding/json"
	"fmt"
	"io"
	"net"
	"os"
	"testing"
	"time"

	"github.com/go-gost/relay"
	"github.com/go-gost/x/config"
	_ "github.com/go-gost/x/handler/relay"
	"github.com/go-gost/x/registry"
	"github.com/gorilla/websocket"
)

func requestOutboundPage(t *testing.T, ws *websocket.Conn, offset int) outboundPage {
	t.Helper()
	const requestID = "outbound-page"
	if err := ws.WriteJSON(CommandMessage{Type: "GetOutboundRoutes", RequestId: requestID, Data: map[string]int{"offset": offset}}); err != nil {
		t.Fatal(err)
	}
	ws.SetReadDeadline(time.Now().Add(5 * time.Second))
	var response struct {
		Type      string       `json:"type"`
		Success   bool         `json:"success"`
		RequestID string       `json:"requestId"`
		Data      outboundPage `json:"data"`
	}
	if err := ws.ReadJSON(&response); err != nil {
		t.Fatal(err)
	}
	if response.Type != "GetOutboundRoutesResponse" || response.RequestID != requestID ||
		!response.Success || response.Data.Version != 1 || response.Data.Routes == nil {
		t.Fatalf("unexpected outbound response: %+v", response)
	}
	return response.Data
}

func listenOutboundTCP(t *testing.T) *net.TCPListener {
	t.Helper()
	listener, err := net.ListenTCP("tcp4", &net.TCPAddr{IP: net.IPv4(127, 0, 0, 1)})
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { listener.Close() })
	listener.SetDeadline(time.Now().Add(12 * time.Second))
	return listener
}

func waitOutboundHealth(t *testing.T, ws *websocket.Conn, ready func(outboundPage) bool) outboundPage {
	t.Helper()
	deadline := time.Now().Add(3 * time.Second)
	for {
		page := requestOutboundPage(t, ws, 0)
		if ready(page) {
			return page
		}
		if time.Now().After(deadline) {
			t.Fatalf("initial background health check did not finish: %+v", page)
		}
		time.Sleep(20 * time.Millisecond)
	}
}

func readInitialProbe(t *testing.T, listener *net.TCPListener) {
	t.Helper()
	conn, err := listener.Accept()
	if err != nil {
		t.Fatal(err)
	}
	defer conn.Close()
	conn.SetReadDeadline(time.Now().Add(time.Second))
	var payload [1]byte
	if n, err := conn.Read(payload[:]); n != 0 || err != io.EOF {
		t.Fatalf("TCP health checks must connect and close without sending payload: %d / %v", n, err)
	}
}

func TestOutboundFailoverAndProxyPayloadCounters(t *testing.T) {
	ws := proxyCommandSocket(t)
	backup := listenOutboundTCP(t)
	primary := unusedTCPAddress(t)
	cfg := serviceTestConfig("123_5_34_tcp", "127.0.0.1:0", "tcp")
	cfg.Metadata = map[string]any{"enableStats": false}
	cfg.Handler.Metadata = map[string]any{"proxyProtocol": 2}
	cfg.Forwarder = &config.ForwarderConfig{
		Selector: &config.SelectorConfig{Strategy: "fifo", MaxFails: 1, FailTimeout: time.Minute},
		Nodes:    []*config.ForwardNodeConfig{{Name: "first", Addr: primary}, {Name: "second", Addr: backup.Addr().String()}},
	}
	sendProxyServiceCommand(t, ws, "AddService", cfg, true)

	before := waitOutboundHealth(t, ws, func(page outboundPage) bool {
		return len(page.Routes) == 2 && page.Routes[0].Health != nil && page.Routes[0].Health.Failures == 1 &&
			page.Routes[1].Health != nil && page.Routes[1].Health.Eligible
	})
	if len(before.Routes) != 2 || before.Routes[0].LastDial != 0 || before.Routes[1].LastDial != 0 {
		t.Fatalf("untried destinations must be visible: %+v", before)
	}
	readInitialProbe(t, backup)
	checkCommandProxyWire(t, backup, cfg.Name, 2)
	stamp := time.Date(2000, 1, 1, 0, 0, 0, 0, time.UTC)
	if err := os.Chtimes("gost.json", stamp, stamp); err != nil {
		t.Fatal(err)
	}
	after := requestOutboundPage(t, ws, 0)
	if len(after.Routes) != 2 || after.NextOffset != nil {
		t.Fatalf("unexpected destinations: %+v", after)
	}
	first, second := after.Routes[0], after.Routes[1]
	if first.Address != primary || first.LastDial != 0 || first.Upload != 0 || first.Download != 0 ||
		second.Address != backup.Addr().String() || second.LastDial <= 0 || second.Upload != 3 ||
		second.Download != 5 || second.Strategy != "fifo" || second.Protocol != "tcp" {
		t.Fatalf("wrong attribution or PROXY header counted: first=%+v, second=%+v", first, second)
	}
	file, err := os.Stat("gost.json")
	if err != nil {
		t.Fatal(err)
	}
	if !file.ModTime().Equal(stamp) {
		t.Fatal("reading outbound statistics rewrote the Agent configuration")
	}
}

func TestOutboundRandomAndPagination(t *testing.T) {
	ws := proxyCommandSocket(t)
	a, b := listenOutboundTCP(t), listenOutboundTCP(t)
	const exchanges = 40
	for _, target := range []*net.TCPListener{a, b} {
		go func() {
			for {
				conn, err := target.Accept()
				if err != nil {
					return
				}
				conn.SetDeadline(time.Now().Add(2 * time.Second))
				var message [1]byte
				if _, err = io.ReadFull(conn, message[:]); err == nil {
					conn.Write(message[:])
				}
				conn.Close()
			}
		}()
	}

	cfg := serviceTestConfig("125_5_34_tcp", "127.0.0.1:0", "tcp")
	cfg.Forwarder = &config.ForwarderConfig{
		Selector: &config.SelectorConfig{Strategy: "rand"},
		Nodes:    []*config.ForwardNodeConfig{{Name: "first", Addr: a.Addr().String()}, {Name: "second", Addr: b.Addr().String()}},
	}
	sendProxyServiceCommand(t, ws, "AddService", cfg, true)
	waitOutboundHealth(t, ws, func(page outboundPage) bool {
		return len(page.Routes) == 2 && page.Routes[0].Health != nil && page.Routes[0].Health.Eligible &&
			page.Routes[1].Health != nil && page.Routes[1].Health.Eligible
	})
	serviceAddr := registry.ServiceRegistry().Get(cfg.Name).Addr().String()
	for i := 0; i < exchanges; i++ {
		conn, err := net.DialTimeout("tcp", serviceAddr, time.Second)
		if err != nil {
			t.Fatal(err)
		}
		conn.SetDeadline(time.Now().Add(time.Second))
		var echoed [1]byte
		_, writeErr := conn.Write([]byte{byte(i)})
		_, readErr := io.ReadFull(conn, echoed[:])
		conn.Close()
		if writeErr != nil || readErr != nil || echoed[0] != byte(i) {
			t.Fatalf("exchange %d failed: %v / %v", i, writeErr, readErr)
		}
	}

	// Additional untried routes exercise bounded pagination without producing traffic.
	extra := serviceTestConfig("126_5_34_tcp", "127.0.0.1:0", "tcp")
	extra.Forwarder = &config.ForwarderConfig{}
	for i := 1; i <= 12; i++ {
		extra.Forwarder.Nodes = append(extra.Forwarder.Nodes, &config.ForwardNodeConfig{
			Name: fmt.Sprintf("route_%d", i), Addr: fmt.Sprintf("127.0.0.1:%d", 5000+i),
		})
	}
	sendProxyServiceCommand(t, ws, "AddService", extra, true)
	page := requestOutboundPage(t, ws, 0)
	if len(page.Routes) != outboundPageSize || page.NextOffset == nil || *page.NextOffset != outboundPageSize {
		t.Fatalf("expected a bounded first page: %+v", page)
	}
	first, second := page.Routes[0], page.Routes[1]
	if first.Strategy != "rand" || second.Strategy != "rand" || first.Upload == 0 || second.Upload == 0 ||
		first.Upload+second.Upload != exchanges || first.Download+second.Download != exchanges {
		t.Fatalf("random traffic did not reach both routes or counters disagreed: first=%+v second=%+v", first, second)
	}
	last := requestOutboundPage(t, ws, *page.NextOffset)
	if len(last.Routes) != 2 || last.NextOffset != nil || last.Routes[0].Position != 11 || last.Routes[1].Position != 12 {
		t.Fatalf("missing or duplicated routes across pages: %+v", last)
	}
}

func TestOutboundRelayTCPFailoverAndUDPIsolation(t *testing.T) {
	ws := proxyCommandSocket(t)
	tcpBackup := listenOutboundTCP(t)
	udp, err := net.ListenPacket("udp4", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer udp.Close()
	udp.SetDeadline(time.Now().Add(5 * time.Second))
	cfg := serviceTestConfig("127_5_34_tls", "127.0.0.1:0", "tcp")
	cfg.Handler.Type = "relay"
	cfg.Handler.Metadata = map[string]any{"nodelay": true}
	cfg.Forwarder = &config.ForwarderConfig{
		Selector: &config.SelectorConfig{Strategy: "fifo", MaxFails: 1, FailTimeout: time.Minute},
		Nodes:    []*config.ForwardNodeConfig{{Name: "udp-primary", Addr: udp.LocalAddr().String()}, {Name: "tcp-backup", Addr: tcpBackup.Addr().String()}},
	}
	sendProxyServiceCommand(t, ws, "AddService", cfg, true)
	waitOutboundHealth(t, ws, func(page outboundPage) bool {
		return len(page.Routes) == 4 && page.Routes[0].Health != nil && page.Routes[0].Health.Failures == 1 &&
			page.Routes[1].Health != nil && page.Routes[1].Health.Eligible
	})
	readInitialProbe(t, tcpBackup)
	addr := registry.ServiceRegistry().Get(cfg.Name).Addr().String()
	openRelay := func(cmd relay.CmdType) net.Conn {
		t.Helper()
		client, err := net.DialTimeout("tcp", addr, time.Second)
		if err != nil {
			t.Fatal(err)
		}
		t.Cleanup(func() { client.Close() })
		client.SetDeadline(time.Now().Add(4 * time.Second))
		req := relay.Request{Version: relay.Version1, Cmd: cmd}
		if _, err := req.WriteTo(client); err != nil {
			t.Fatal(err)
		}
		var resp relay.Response
		if _, err := resp.ReadFrom(client); err != nil || resp.Status != relay.StatusOK {
			t.Fatalf("relay handshake failed: %+v / %v", resp, err)
		}
		return client
	}

	client := openRelay(relay.CmdConnect)
	backend, err := tcpBackup.Accept()
	if err != nil {
		t.Fatal(err)
	}
	defer backend.Close()
	backend.SetDeadline(time.Now().Add(3 * time.Second))
	var payload [3]byte
	client.Write([]byte("TCP"))
	if _, err := io.ReadFull(backend, payload[:]); err != nil || string(payload[:]) != "TCP" {
		t.Fatalf("backup did not receive the relay stream: %q / %v", payload, err)
	}

	packetClient := openRelay(relay.CmdConnect | relay.FUDP)
	packetClient.Write([]byte{0, 2, 'U', 'P'})
	var packet [4]byte
	n, peer, err := udp.ReadFrom(packet[:])
	if err != nil || string(packet[:n]) != "UP" {
		t.Fatalf("UDP inherited the failed TCP marker: %q / %v", packet[:n], err)
	}
	if _, err := udp.WriteTo([]byte("DN"), peer); err != nil {
		t.Fatal(err)
	}
	if _, err := io.ReadFull(packetClient, packet[:]); err != nil || string(packet[2:]) != "DN" {
		t.Fatalf("UDP response failed: %q / %v", packet, err)
	}

	page := requestOutboundPage(t, ws, 0)
	if len(page.Routes) != 4 {
		t.Fatalf("expected separate per-protocol counters: %+v", page)
	}
	tcpPrimary, tcpSecond, udpPrimary, udpSecond := page.Routes[0], page.Routes[1], page.Routes[2], page.Routes[3]
	if tcpPrimary.LastDial != 0 || tcpSecond.Upload != 3 || udpPrimary.Protocol != "udp" || udpPrimary.Health != nil ||
		udpPrimary.Upload != 2 || udpPrimary.Download != 2 || udpSecond.LastDial != 0 {
		details, _ := json.Marshal(page)
		t.Fatalf("unexpected relay accounting: %s", details)
	}
}

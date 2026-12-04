package main

import (
	"fmt"
	"net"
	"os"
	"path/filepath"
	"testing"
	"time"

	"github.com/go-gost/x/config"
	"github.com/go-gost/x/config/parsing/parser"
	"github.com/go-gost/x/registry"
)

func TestSavedPausedServiceStaysDormantOnStart(t *testing.T) {
	previous := config.Global()
	t.Cleanup(func() { config.Set(previous) })
	blocked, err := net.ListenTCP("tcp4", &net.TCPAddr{IP: net.IPv4(127, 0, 0, 1)})
	if err != nil {
		t.Fatal(err)
	}
	defer blocked.Close()
	probeTarget, err := net.ListenTCP("tcp4", &net.TCPAddr{IP: net.IPv4(127, 0, 0, 1)})
	if err != nil {
		t.Fatal(err)
	}
	defer probeTarget.Close()
	free, err := net.Listen("tcp4", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	freeAddr := free.Addr().String()
	free.Close()

	const paused = "86_3_8_tcp"
	const pausedFree = "87_3_8_tcp"
	const active = "startup-active-rule"
	parser.Init(parser.Args{CfgFile: fmt.Sprintf(`{"services":[
		{"name":%q,"addr":%q,"metadata":{"paused":true},"handler":{"type":"tcp"},"listener":{"type":"tcp"},
		 "forwarder":{"nodes":[{"name":"first","addr":%q},{"name":"second","addr":"127.0.0.1:0"}]}},
		{"name":%q,"addr":%q,"metadata":{"paused":true},"handler":{"type":"tcp"},"listener":{"type":"tcp"},
		 "forwarder":{"nodes":[{"name":"first","addr":%q},{"name":"second","addr":"127.0.0.1:0"}]}},
		{"name":%q,"addr":"127.0.0.1:0","handler":{"type":"tcp"},"listener":{"type":"tcp"}}
	]}`, paused, blocked.Addr().String(), probeTarget.Addr().String(), pausedFree, freeAddr, probeTarget.Addr().String(), active)})
	program := &program{}
	t.Cleanup(func() { _ = program.Stop() })
	if err := program.Start(); err != nil {
		t.Fatalf("a paused rule with an occupied port prevented startup: %v", err)
	}
	if !registry.ServiceRegistry().IsRegistered(paused) || config.Global().Services[0].Metadata["paused"] != true {
		t.Fatal("paused rule was lost from the control inventory")
	}
	activeService := registry.ServiceRegistry().Get(active)
	if activeService == nil {
		t.Fatal("the active rule was not loaded")
	}
	conn, err := net.DialTimeout("tcp4", activeService.Addr().String(), time.Second)
	if err != nil {
		t.Fatalf("the active rule did not listen: %v", err)
	}
	conn.Close()
	if conn, err := net.DialTimeout("tcp4", freeAddr, 200*time.Millisecond); err == nil {
		conn.Close()
		t.Fatal("a saved paused rule reopened its listener")
	}

	probeTarget.SetDeadline(time.Now().Add(200 * time.Millisecond))
	conn, err = probeTarget.Accept()
	if err == nil {
		conn.Close()
		t.Fatal("a paused rule started an outbound probe")
	}
	if timeout, ok := err.(net.Error); !ok || !timeout.Timeout() {
		t.Fatalf("waiting for unexpected probe failed: %v", err)
	}
}

func TestControlConnectionStartsAfterSavedServicesLoad(t *testing.T) {
	previous := config.Global()
	t.Cleanup(func() { config.Set(previous) })
	filename := filepath.Join(t.TempDir(), "gost.json")
	data := `{"services":[{"name":"startup-order-test","addr":"127.0.0.1:0","handler":{"type":"tcp"},"listener":{"type":"tcp"},"forwarder":{"nodes":[{"name":"target","addr":"127.0.0.1:9"}]}}]}`
	if err := os.WriteFile(filename, []byte(data), 0600); err != nil {
		t.Fatal(err)
	}
	parser.Init(parser.Args{CfgFile: filename})
	started, stopped := false, false
	program := &program{startReporter: func() func() {
		started = true
		saved := config.Global()
		if len(saved.Services) != 1 || saved.Services[0].Name != "startup-order-test" {
			t.Error("control connected before the saved inventory was loaded")
		}
		if !registry.ServiceRegistry().IsRegistered("startup-order-test") {
			t.Error("control connected before saved services were registered")
		}
		return func() { stopped = true }
	}}
	if err := program.Start(); err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { registry.ServiceRegistry().Unregister("startup-order-test") })
	if !started {
		t.Fatal("control connection was never started")
	}
	if err := program.Stop(); err != nil {
		t.Fatal(err)
	}
	if !stopped {
		t.Fatal("control connection was not stopped")
	}
}

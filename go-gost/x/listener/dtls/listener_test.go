package dtls_test

import (
	"context"
	"crypto/tls"
	"crypto/x509"
	"io"
	"testing"
	"time"

	corechain "github.com/go-gost/core/chain"
	"github.com/go-gost/core/dialer"
	"github.com/go-gost/core/listener"
	"github.com/go-gost/x/chain"
	dtlsdialer "github.com/go-gost/x/dialer/dtls"
	dtlslistener "github.com/go-gost/x/listener/dtls"
	"github.com/go-gost/x/logger"
	"github.com/go-gost/x/metadata"
	"github.com/pion/dtls/v3/pkg/crypto/selfsign"
)

func TestAuthenticatedDialerAndListenerExchangeData(t *testing.T) {
	const serverName = "relay.example.invalid"
	cert, err := selfsign.GenerateSelfSignedWithDNS(serverName)
	if err != nil {
		t.Fatal(err)
	}
	trusted := x509.NewCertPool()
	trusted.AddCert(cert.Leaf)
	log := logger.NewLogger(logger.OutputOption(io.Discard))
	ln := dtlslistener.NewListener(listener.AddrOption("127.0.0.1:0"),
		listener.TLSConfigOption(&tls.Config{Certificates: []tls.Certificate{cert}}),
		listener.LoggerOption(log))
	if err := ln.Init(metadata.NewMetadata(nil)); err != nil {
		t.Fatal(err)
	}
	defer ln.Close()

	ctx, cancel := context.WithTimeout(context.Background(), 8*time.Second)
	defer cancel()
	deadline, _ := ctx.Deadline()
	serverError := make(chan error, 1)
	go func() {
		conn, err := ln.Accept()
		if err != nil {
			serverError <- err
			return
		}
		defer conn.Close()
		_ = conn.SetDeadline(deadline)
		data := make([]byte, 4)
		if _, err = io.ReadFull(conn, data); err == nil {
			_, err = conn.Write(data)
		}
		serverError <- err
	}()

	client := dtlsdialer.NewDialer(dialer.TLSConfigOption(&tls.Config{ServerName: serverName, RootCAs: trusted}),
		dialer.LoggerOption(log))
	if err := client.Init(metadata.NewMetadata(nil)); err != nil {
		t.Fatal(err)
	}
	router := chain.NewRouter(corechain.LoggerRouterOption(log))
	conn, err := client.Dial(ctx, ln.Addr().String(), dialer.NetDialerDialOption(router))
	if err != nil {
		t.Fatal(err)
	}
	defer conn.Close()
	_ = conn.SetDeadline(deadline)
	if _, err := io.WriteString(conn, "ping"); err != nil {
		t.Fatal(err)
	}
	reply := make([]byte, 4)
	if _, err := io.ReadFull(conn, reply); err != nil {
		t.Fatal(err)
	}
	if string(reply) != "ping" {
		t.Fatalf("unexpected payload %q", reply)
	}
	if err := <-serverError; err != nil {
		t.Fatal(err)
	}
}

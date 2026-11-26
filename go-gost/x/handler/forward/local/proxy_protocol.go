package local

import (
	"context"
	"fmt"
	"net"
	"net/netip"
	"time"

	"github.com/go-gost/x/runtimeconfig"
	proxyproto "github.com/pires/go-proxyproto"
)

const proxyProtocolV2SourceOnly = 3

// writeProxyProtocol writes to the fully established destination stream, not to
// a tunnel's outer socket. A relay chain therefore carries this header as its
// first application bytes, preserving the addresses seen at the public ingress.
// No client-supplied PROXY header is consumed or trusted.
func (h *forwardHandler) writeProxyProtocol(ctx context.Context, network string, client, target net.Conn) error {
	if h.md.proxyProtocol == 0 || (network != "tcp" && network != "tcp4" && network != "tcp6") {
		return nil
	}
	src, srcOK := client.RemoteAddr().(*net.TCPAddr)
	if !srcOK || src == nil || src.IP.To16() == nil {
		return fmt.Errorf("send PROXY protocol header: ingress client address is unavailable")
	}
	version := byte(h.md.proxyProtocol)
	var dst *net.TCPAddr
	if h.md.proxyProtocol == proxyProtocolV2SourceOnly {
		version = 2
		dst = &net.TCPAddr{IP: net.IPv6zero}
		if src.IP.To4() != nil {
			dst.IP = net.IPv4zero
		}
	} else {
		var dstOK bool
		dst, dstOK = client.LocalAddr().(*net.TCPAddr)
		if !dstOK || dst == nil || dst.IP.To16() == nil || (src.IP.To4() == nil) != (dst.IP.To4() == nil) {
			return fmt.Errorf("send PROXY protocol header: ingress TCP addresses are unavailable or incompatible")
		}
		if version == 2 {
			dst = proxyV2Destination(src, dst, runtimeconfig.ProxyProtocolIngressIPv4())
		}
	}
	header := proxyproto.HeaderProxyFromAddrs(version, src, dst)
	deadline := time.Now().Add(h.md.readTimeout)
	if contextDeadline, ok := ctx.Deadline(); ok && contextDeadline.Before(deadline) {
		deadline = contextDeadline
	}
	if err := target.SetWriteDeadline(deadline); err != nil {
		return fmt.Errorf("send PROXY protocol header: set deadline: %w", err)
	}
	if _, err := header.WriteTo(target); err != nil {
		return fmt.Errorf("send PROXY protocol header: %w", err)
	}
	if err := target.SetWriteDeadline(time.Time{}); err != nil {
		return fmt.Errorf("send PROXY protocol header: clear deadline: %w", err)
	}
	return nil
}

var sharedIPv4 = netip.MustParsePrefix("100.64.0.0/10")

func proxyV2Destination(src, dst *net.TCPAddr, ingressIPv4 netip.Addr) *net.TCPAddr {
	if !ingressIPv4.Is4() {
		return dst
	}
	localIP, _ := netip.AddrFromSlice(dst.IP)
	localIP = localIP.Unmap()
	if !localIP.Is4() || (!localIP.IsPrivate() && !sharedIPv4.Contains(localIP)) {
		return dst
	}
	clientIP, _ := netip.AddrFromSlice(src.IP)
	clientIP = clientIP.Unmap()
	if !clientIP.IsGlobalUnicast() || clientIP.IsPrivate() || sharedIPv4.Contains(clientIP) {
		return dst
	}

	// For public peers reaching a cloud NAT's private listener, reconstruct the
	// ingress address only from this node's configured public IPv4. The target
	// socket may belong to another relay, and its address is unrelated.
	return &net.TCPAddr{IP: net.IP(ingressIPv4.AsSlice()), Port: dst.Port}
}

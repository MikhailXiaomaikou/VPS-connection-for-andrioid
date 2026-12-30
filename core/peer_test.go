// SPDX-License-Identifier: GPL-3.0-only
package main

import (
	"bufio"
	"context"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"strings"
	"syscall"
	"testing"
	"time"

	"github.com/metacubex/mihomo/adapter"
	"github.com/metacubex/mihomo/component/ca"
	"github.com/metacubex/mihomo/component/dialer"
	"github.com/metacubex/mihomo/component/resolver"
	C "github.com/metacubex/mihomo/constant"
	"github.com/metacubex/mihomo/log"
	"github.com/metacubex/quic-go"
	"github.com/metacubex/sing-quic/hysteria2"
	M "github.com/metacubex/sing/common/metadata"
	N "github.com/metacubex/sing/common/network"
	qtls "github.com/metacubex/tls"
)

func TestPeerScope(t *testing.T) {
	defer C.SetHomeDir(C.Path.HomeDir())
	C.SetHomeDir(t.TempDir())
	const data = `{"type":"hysteria2","server":"192.0.2.12","port":8443,"server-ipv6":"2001:db8::a","sni":"example.org","password":"test"}`
	for _, input := range []string{data, `{"type":"hysteria2","server":"2001:db8::a","port":443,"password":"test"}`} {
		cfg, err := configuration([]byte(input), 42)
		if err != nil {
			t.Fatal(err)
		}
		if !cfg.General.IPv6 || cfg.DNS.IPv6 || len(cfg.General.Tun.Inet6Address) != 0 || len(cfg.Rules) != 1 || cfg.Rules[0].Adapter() != "EXIT" {
			t.Fatal("IPv6 transport must not create IPv6 VPN routes, DNS replies or a second exit")
		}
		cfg.Proxies["EXIT"].Close()
	}
	for _, invalid := range []string{"fe80::1%wlan0", "fd00::42", "::1", "::ffff:192.0.2.1", "example.com", "2001:db8::1%scope", "192.0.2.1"} {
		if _, err := nodeOptions([]byte(strings.Replace(data, "2001:db8::a", invalid, 1))); err == nil {
			t.Fatal("accepted invalid peer")
		}
	}
	old := dialer.DefaultSocketHook
	defer func() { dialer.DefaultSocketHook = old }()
	called := false
	dialer.DefaultSocketHook = func(network, address string, _ syscall.RawConn) error {
		called = network == "udp6" && address == "[2001:db8::a]:8443"
		return syscall.ENETUNREACH
	}
	options, err := nodeOptions([]byte(data))
	if err != nil {
		t.Fatal(err)
	}
	selectPeer(options)
	if !called || options["server-ipv6"] != nil || options["server"] != "192.0.2.12" || options["sni"] != "example.org" {
		t.Fatal("missing IPv6 route must preserve the original IPv4 and TLS identity")
	}
	fresh, err := nodeOptions([]byte(data))
	if err != nil || fresh["server-ipv6"] == nil {
		t.Fatal("handover lost configured peer")
	}
}

// Exercise the real Hysteria2 client and TLS verification over loopback only.
// The HTTP fixture terminates the test request without dialing any website.
type peerHTTP struct{}

func (peerHTTP) NewConnection(_ context.Context, conn net.Conn, _ M.Metadata) error {
	conn.SetDeadline(time.Now().Add(4 * time.Second))
	req, err := http.ReadRequest(bufio.NewReader(conn))
	if err != nil {
		return err
	}
	defer req.Body.Close()
	if req.Method != "HEAD" || req.Host != "example.com" {
		return fmt.Errorf("unexpected test request")
	}
	_, err = io.WriteString(conn, "HTTP/1.1 204 No Content\r\nConnection: close\r\n\r\n")
	return err
}
func (peerHTTP) NewPacketConnection(context.Context, N.PacketConn, M.Metadata) error {
	return fmt.Errorf("unexpected UDP flow")
}

func TestHysteriaPeerSelection(t *testing.T) {
	old := resolver.DisableIPv6
	resolver.DisableIPv6 = false
	defer func() { resolver.DisableIPv6 = old }()
	origin := httptest.NewTLSServer(nil)
	defer origin.Close()
	if err := ca.AddCertificate(string(origin.Certificate().Raw)); err != nil {
		t.Fatal(err)
	}
	cert := origin.TLS.Certificates[0]
	for _, test := range []struct {
		name   string
		family int
		stall  bool
	}{
		{"prefer-ipv6", 6, false}, {"silent-ipv6", 4, false}, {"ipv6-auth-stall", 4, true},
	} {
		t.Run(test.name, func(t *testing.T) {
			v6, err := net.ListenPacket("udp6", "[::1]:0")
			if err != nil {
				t.Fatal(err)
			}
			defer v6.Close()
			port := v6.LocalAddr().(*net.UDPAddr).Port
			v4, err := net.ListenPacket("udp4", fmt.Sprintf("127.0.0.1:%d", port))
			if err != nil {
				t.Fatal(err)
			}
			defer v4.Close()
			tls := &qtls.Config{NextProtos: []string{"h3"}, Certificates: []qtls.Certificate{{Certificate: cert.Certificate, PrivateKey: cert.PrivateKey}}}
			working, silent := v6, v4
			if test.family == 4 {
				working, silent = v4, v6
			}
			if test.stall {
				listener, err := quic.Listen(v6, tls.Clone(), &quic.Config{EnableDatagrams: true})
				if err != nil {
					t.Fatal(err)
				}
				defer listener.Close()
			}
			service, err := hysteria2.NewService[int](hysteria2.ServiceOptions{
				Context: t.Context(), Logger: log.SingLogger, Handler: peerHTTP{}, TLSConfig: tls, UDPTimeout: 10 * time.Second, UdpMTU: 1197,
			})
			if err != nil {
				t.Fatal(err)
			}
			service.UpdateUsers([]int{1}, []string{"test-only"})
			if err = service.Start(working); err != nil {
				t.Fatal(err)
			}
			defer service.Close()
			node, err := adapter.ParseProxy(map[string]any{
				"type": "hysteria2", "name": "fixture", "server": "127.0.0.1", "server-ipv6": "::1", "port": port,
				"password": "test-only", "sni": "example.com", "handshake-timeout": 8,
			})
			if err != nil {
				t.Fatal(err)
			}
			defer node.Close()
			urls := []string{"http://example.com/"}
			if test.stall {
				if r := probe(t.Context(), node, urls); r.delay != -4 {
					t.Fatalf("expected stalled authentication: %s", r.line())
				}
			}
			start := time.Now()
			for range 2 {
				r := probe(t.Context(), node, urls)
				if r.address != test.family || r.delay <= 0 || r.sites[0].code != 204 || strings.Contains(r.line(), "::") {
					t.Fatalf("expected established IPv%d stream: %s", test.family, r.line())
				}
			}
			if time.Since(start) > 4*time.Second {
				t.Fatal("fallback waited too long")
			}
			if !test.stall {
				silent.SetReadDeadline(time.Now().Add(150 * time.Millisecond))
				n, _, _ := silent.ReadFrom(make([]byte, 2048))
				if (n > 0) != (test.family == 4) {
					t.Fatal("unexpected datagram on unused family")
				}
			}
		})
	}
}

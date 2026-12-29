//go:build linux && !android && with_gvisor

// SPDX-License-Identifier: GPL-3.0-only
package main

import (
	"bufio"
	"context"
	"crypto/tls"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"syscall"
	"testing"
	"time"

	"github.com/metacubex/mihomo/component/ca"
	C "github.com/metacubex/mihomo/constant"
	"github.com/metacubex/mihomo/hub/executor"
	"github.com/metacubex/mihomo/log"
	"github.com/metacubex/sing-quic/hysteria2"
	M "github.com/metacubex/sing/common/metadata"
	N "github.com/metacubex/sing/common/network"
	qtls "github.com/metacubex/tls"
)

// Hold the first incoming datagram locally to reproduce a slow mobile setup.
// The only destinations served by this test are in-process HTTP fixtures.
type delayedPacketConn struct {
	net.PacketConn
	first chan struct{}
}

func (c *delayedPacketConn) ReadFrom(p []byte) (int, net.Addr, error) {
	n, addr, err := c.PacketConn.ReadFrom(p)
	if err == nil && c.first != nil {
		close(c.first)
		c.first = nil
		time.Sleep(7047 * time.Millisecond)
	}
	return n, addr, err
}

type mobileFixture struct {
	tls *tls.Config
}

func (f mobileFixture) NewConnection(ctx context.Context, conn net.Conn, metadata M.Metadata) error {
	conn.SetDeadline(time.Now().Add(8 * time.Second))
	method := http.MethodGet
	switch metadata.Destination.String() {
	case "example.com:443":
		// More than the 1953 ms previously left by a shared 9 second timeout.
		time.Sleep(2400 * time.Millisecond)
		conn = tls.Server(conn, f.tls.Clone())
		method = http.MethodHead
	case "vpslink.test:80":
	default:
		return errors.New("unexpected destination")
	}
	req, err := http.ReadRequest(bufio.NewReader(conn))
	if err != nil {
		return err
	}
	defer req.Body.Close()
	if req.Method != method {
		return errors.New("unexpected method")
	}
	_, err = io.WriteString(conn, "HTTP/1.1 204 No Content\r\nConnection: close\r\n\r\n")
	return err
}

func (mobileFixture) NewPacketConnection(context.Context, N.PacketConn, M.Metadata) error {
	return errors.New("unexpected datagram")
}

func testHysteria2Tunnel(t *testing.T) {
	home := t.TempDir()
	t.Chdir(home)
	defer C.SetHomeDir(C.Path.HomeDir())
	C.SetHomeDir(home)
	origin := httptest.NewTLSServer(nil)
	defer origin.Close()
	cert := origin.TLS.Certificates[0]
	trust := string(origin.Certificate().Raw)
	if err := ca.AddCertificate(trust); err != nil {
		t.Fatal(err)
	}
	udp, err := net.ListenPacket("udp4", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer udp.Close()
	service, err := hysteria2.NewService[int](hysteria2.ServiceOptions{
		Context: t.Context(), Logger: log.SingLogger, Handler: mobileFixture{origin.TLS},
		TLSConfig:  &qtls.Config{Certificates: []qtls.Certificate{{Certificate: cert.Certificate, PrivateKey: cert.PrivateKey}}},
		UDPTimeout: 10 * time.Second, UdpMTU: 1197,
	})
	if err != nil {
		t.Fatal(err)
	}
	service.UpdateUsers([]int{1}, []string{"local-test"})
	first := make(chan struct{})
	if err = service.Start(&delayedPacketConn{PacketConn: udp, first: first}); err != nil {
		t.Fatal(err)
	}
	defer service.Close()

	device, peer := socketPair(t, syscall.SOCK_DGRAM)
	fd, err := syscall.Dup(int(peer.Fd()))
	if err != nil {
		t.Fatal(err)
	}
	peer.Close()
	node := fmt.Sprintf(`{"type":"hysteria2","server":"127.0.0.1","port":%d,"sni":"example.com","password":"local-test"}`,
		udp.LocalAddr().(*net.UDPAddr).Port)
	cfg, err := configuration([]byte(node), fd)
	if err != nil {
		t.Fatal(err)
	}
	cfg.TLS.CustomTrustCert = []string{trust}
	executor.ApplyConfig(cfg, true)
	defer executor.Shutdown()
	proxy := cfg.Proxies["EXIT"]
	defer proxy.Close()
	result := make(chan probeResult, 1)
	go func() {
		result <- probe(t.Context(), proxy, []string{"https://example.com/generate_204"})
	}()
	select {
	case <-first:
	case <-time.After(3 * time.Second):
		t.Fatal("no local QUIC handshake")
	}
	// A short caller timing out must neither serialize nor abort the pending
	// QUIC setup for the phone's simultaneous HTTP request and diagnosis.
	started := time.Now()
	short, cancel := context.WithTimeout(t.Context(), 100*time.Millisecond)
	defer cancel()
	_, err = proxy.DialContext(short, &C.Metadata{Host: "example.com", DstPort: 443})
	if elapsed := time.Since(started); !errors.Is(err, context.DeadlineExceeded) || elapsed > 2*time.Second {
		t.Fatalf("short caller after %s: %v", elapsed, err)
	}
	checkTunnelWithin(t, device, 16*time.Second)
	select {
	case r := <-result:
		m := r.sites[0]
		if m.stage != complete || m.nodeMS < 7000 || m.tlsMS < 2300 || r.delay < 9300 {
			t.Fatalf("unexpected mobile diagnosis: %s", r.line())
		}
		t.Logf("Hysteria2 + application traffic passed, QUIC setup %d ms, site TLS %d ms, total %d ms", m.nodeMS, m.tlsMS, r.delay)
	case <-time.After(10 * time.Second):
		t.Fatal("probe did not finish")
	}

	// Keep the same TUN after losing Wi-Fi. The next HTTP request must
	// establish a fresh QUIC connection on the replacement path.
	if err := changeNetwork(cfg, []byte(node), networkPath{2, offline}); err != nil {
		t.Fatal(err)
	}
	if err := changeNetwork(cfg, []byte(node), networkPath{3, 200}); err != nil {
		t.Fatal(err)
	}
	next := cfg.Proxies["EXIT"]
	defer next.Close()
	if proxy == next || activeNetwork.Load() != 200 {
		t.Fatal("Hysteria2 session was not replaced after a network change")
	}
	checkTunnelWithin(t, device, 8*time.Second)
}

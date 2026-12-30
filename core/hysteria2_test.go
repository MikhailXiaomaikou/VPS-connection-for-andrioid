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
	"strconv"
	"strings"
	"sync/atomic"
	"syscall"
	"testing"
	"time"

	"github.com/metacubex/mihomo/adapter"
	"github.com/metacubex/mihomo/component/ca"
	C "github.com/metacubex/mihomo/constant"
	"github.com/metacubex/mihomo/hub/executor"
	"github.com/metacubex/mihomo/log"
	"github.com/metacubex/quic-go"
	"github.com/metacubex/sing-quic/hysteria2"
	"github.com/metacubex/sing/common"
	M "github.com/metacubex/sing/common/metadata"
	N "github.com/metacubex/sing/common/network"
	qtls "github.com/metacubex/tls"
)

// Hold the first incoming datagram locally to reproduce a slow mobile setup.
// The only destinations served by this test are in-process HTTP fixtures.
type delayedPacketConn struct {
	net.PacketConn
	first     chan int
	dropData  atomic.Bool
	blockNext atomic.Bool
	blocked   string // accessed only by the server's receive loop
}

func (c *delayedPacketConn) ReadFrom(p []byte) (int, net.Addr, error) {
	for {
		n, addr, err := c.PacketConn.ReadFrom(p)
		if err == nil && n == 1200 && c.blockNext.CompareAndSwap(true, false) {
			c.blocked = addr.String()
		}
		if err == nil && addr.String() == c.blocked {
			continue
		}
		// Simulate a path with MTU 1280 (IPv4 + UDP headers take 28).
		if err == nil && n > 1252 {
			continue
		}
		if err == nil && n >= 900 && c.dropData.CompareAndSwap(true, false) {
			continue
		}
		if err == nil && c.first != nil {
			c.first <- n
			c.first = nil
			time.Sleep(7047 * time.Millisecond)
		}
		return n, addr, err
	}
}

type mobileFixture struct {
	tls     *tls.Config
	stopped chan struct{}
}

func (f mobileFixture) NewConnection(ctx context.Context, conn net.Conn, metadata M.Metadata) error {
	conn.SetDeadline(time.Now().Add(8 * time.Second))
	method := http.MethodGet
	switch metadata.Destination.String() {
	case "loss.test:80":
		if _, err := io.CopyN(io.Discard, conn, 32<<10); err != nil {
			return err
		}
		_, err := conn.Write([]byte{1})
		return err
	case "stall.test:443":
		// Accept a ClientHello but send nothing. The other site should
		// succeed without waiting for this request's ten-second timeout.
		conn.SetDeadline(time.Now().Add(13 * time.Second))
		n, err := io.Copy(io.Discard, conn)
		if n > 0 && err == nil {
			close(f.stopped)
		}
		return err
	case "127.0.0.1:443":
		time.Sleep(5287 * time.Millisecond)
		conn = tls.Server(conn, f.tls.Clone())
		method = http.MethodHead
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
	if req.Host == "127.0.0.1" {
		time.Sleep(724 * time.Millisecond)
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
	cancelled := make(chan struct{})
	service, err := hysteria2.NewService[int](hysteria2.ServiceOptions{
		Context: t.Context(), Logger: log.SingLogger, Handler: mobileFixture{origin.TLS, cancelled},
		TLSConfig:  &qtls.Config{Certificates: []qtls.Certificate{{Certificate: cert.Certificate, PrivateKey: cert.PrivateKey}}},
		UDPTimeout: 10 * time.Second, UdpMTU: 1197,
	})
	if err != nil {
		t.Fatal(err)
	}
	service.UpdateUsers([]int{1}, []string{"local-test"})
	first := make(chan int, 1)
	path := &delayedPacketConn{PacketConn: udp, first: first}
	if err = service.Start(path); err != nil {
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
	case size := <-first:
		if size != 1200 {
			t.Fatalf("initial QUIC packet was %d bytes", size)
		}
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
		if m.quic.rttMS < 1 || m.quic.sent == 0 || m.quic.received == 0 {
			t.Fatalf("missing QUIC path measurements: %s", r.line())
		}
		t.Logf("Hysteria2 + application traffic passed, QUIC setup %d ms, site TLS %d ms, total %d ms, QUIC %+v", m.nodeMS, m.tlsMS, r.delay, m.quic)
	case <-time.After(10 * time.Second):
		t.Fatal("probe did not finish")
	}

	// Simulate a reused session with one stalled TLS handshake and the
	// independent 5287 ms handshake + 724 ms response from the second site.
	started = time.Now()
	r := probe(t.Context(), proxy, []string{"https://stall.test/", "https://127.0.0.1/"})
	elapsed := time.Since(started)
	if r.sites[0].stage != stopped || r.sites[1].stage != complete ||
		r.sites[1].tlsMS < 5200 || r.delay < 6000 || elapsed >= 10*time.Second {
		t.Fatalf("slow fallback took %s: %s", elapsed, r.line())
	}
	t.Logf("Concurrent checks took %s: %s", elapsed, r.line())
	select {
	case <-cancelled:
	case <-time.After(time.Second):
		t.Fatal("still waiting for the first site after the second passed")
	}
	checkTunnelWithin(t, device, 4*time.Second)

	// Hysteria2 switches congestion controllers after authentication. Lose
	// one data packet on the shared session, then confirm delivery and stats.
	stream, err := proxy.DialContext(t.Context(), &C.Metadata{Host: "loss.test", DstPort: 80})
	if err != nil {
		t.Fatal(err)
	}
	defer stream.Close()
	observer, ok := common.Cast[quicObserver](stream)
	if !ok {
		t.Fatal("missing QUIC observer")
	}
	var sample quicSample
	finish := observeQUIC(observer, &sample)
	path.dropData.Store(true)
	stream.SetDeadline(time.Now().Add(6 * time.Second))
	if _, err := stream.Write(make([]byte, 32<<10)); err != nil {
		t.Fatal(err)
	}
	var ack [1]byte
	if _, err := io.ReadFull(stream, ack[:]); err != nil || ack[0] != 1 {
		t.Fatalf("missing delivery confirmation: %v", err)
	}
	finish()
	if path.dropData.Load() || sample.lost == 0 || sample.lost > sample.sent {
		t.Fatalf("QUIC data loss not accounted for: %+v", sample)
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
	// After handover, let all datagrams from the first new socket disappear.
	// Only the fresh IPv4 socket can complete the request.
	path.blockNext.Store(true)
	begin := time.Now()
	checkTunnelWithin(t, device, 10*time.Second)
	if path.blockNext.Load() || time.Since(begin) < 3900*time.Millisecond {
		t.Fatal("traffic did not exercise the delayed second connection")
	}
	checkTunnelWithin(t, device, 3*time.Second)
}

func TestSilentHysteriaSetup(t *testing.T) {
	udp, err := net.ListenPacket("udp4", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer udp.Close()
	node, err := adapter.ParseProxy(map[string]any{
		"type": "hysteria2", "name": "private-node", "server": "127.0.0.1",
		"port": udp.LocalAddr().(*net.UDPAddr).Port, "password": "private-test", "handshake-timeout": 8,
	})
	if err != nil {
		t.Fatal(err)
	}
	defer node.Close()
	start := time.Now()
	r := probe(t.Context(), node, []string{"https://example.com/", "https://example.org/"})
	line := r.line()
	fields := strings.Fields(line)
	if len(fields) != 19 || fields[14] != "2" || strings.Join(fields[16:], " ") != "0 0 0" ||
		r.delay != -4 || time.Since(start) > 12*time.Second || strings.Contains(line, "private") {
		t.Fatalf("expected one shared timeout and two dial attempts: %s", line)
	}
	sent, err := strconv.Atoi(fields[15])
	if err != nil || sent < 2 {
		t.Fatalf("missing sent packets: %s", line)
	}
	// Check actual UDP source sockets, not just QUIC's transmit counters.
	sources := make(map[string]bool)
	udp.SetReadDeadline(time.Now().Add(200 * time.Millisecond))
	for {
		_, addr, err := udp.ReadFrom(make([]byte, 2048))
		if err != nil {
			break
		}
		sources[addr.String()] = true
	}
	if len(sources) != 2 {
		t.Fatalf("got %d source sockets, want 2", len(sources))
	}
	t.Logf("Two sites shared a silent local node: %s", line)
}

// A QUIC server which completes TLS, but never answers HTTP/3. Silence at
// this later stage must not be reported as a missing QUIC reply.
func TestHysteriaAuthStall(t *testing.T) {
	testIncompleteSession(t, false)
}

// The first socket receives just the beginning of a genuine server flight.
// The first received bytes must not suppress the second socket attempt.
func TestHysteriaPartialHandshake(t *testing.T) {
	testIncompleteSession(t, true)
}

type partialServerFlight struct {
	net.PacketConn
	first atomic.Bool
}

func (c *partialServerFlight) WriteTo(data []byte, to net.Addr) (int, error) {
	if c.first.CompareAndSwap(false, true) {
		return c.PacketConn.WriteTo(data, to)
	}
	return len(data), nil
}

func testIncompleteSession(t *testing.T, partial bool) {
	origin := httptest.NewTLSServer(nil)
	defer origin.Close()
	if err := ca.AddCertificate(string(origin.Certificate().Raw)); err != nil {
		t.Fatal(err)
	}
	cert := origin.TLS.Certificates[0]
	udp, err := net.ListenPacket("udp4", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer udp.Close()
	if partial {
		// Force the handshake to span multiple datagrams, even with small keys.
		cert.Certificate = append(cert.Certificate, cert.Certificate[0], cert.Certificate[0])
		udp = &partialServerFlight{PacketConn: udp}
	}
	server, err := quic.Listen(udp, &qtls.Config{
		NextProtos:   []string{"h3"},
		Certificates: []qtls.Certificate{{Certificate: cert.Certificate, PrivateKey: cert.PrivateKey}},
	}, &quic.Config{EnableDatagrams: true})
	if err != nil {
		t.Fatal(err)
	}
	defer server.Close()
	node, err := adapter.ParseProxy(map[string]any{
		"type": "hysteria2", "name": "local-only", "server": "127.0.0.1", "sni": "example.com",
		"port": udp.LocalAddr().(*net.UDPAddr).Port, "password": "local-test", "handshake-timeout": 8,
	})
	if err != nil {
		t.Fatal(err)
	}
	defer node.Close()
	r := probe(t.Context(), node, []string{"https://example.com/", "https://example.org/"})
	line := r.line()
	fields := strings.Fields(line)
	if partial {
		if len(fields) != 19 || fields[14] != "2" || fields[16] == "0" || fields[17] == "0" || fields[18] != "0" {
			t.Fatalf("expected a second dial after a partial handshake: %s", line)
		}
		return
	}
	if len(fields) != 20 || fields[19] != "1" || fields[14] != "1" || fields[16] == "0" || fields[17] == "0" || fields[18] != "1" {
		t.Fatalf("expected completed QUIC and a stalled session setup: %s", line)
	}
	if nextCheck(r, 1) != time.Second || nextCheck(r, 2) != 20*time.Second || nextCheck(r, 3) != 20*time.Second {
		t.Fatal("one fast retry expected, followed by backoff")
	}
	other := r
	other.sites[1].setup = nil
	if nextCheck(other, 1) != 5*time.Second || nextCheck(probeResult{delay: 1}, 0) != 2*time.Minute {
		t.Fatal("a single timeout must not accelerate unrelated checks")
	}
	t.Logf("Local QUIC complete, no proxy authentication response: %s", line)
}

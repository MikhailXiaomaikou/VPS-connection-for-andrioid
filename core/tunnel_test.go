//go:build linux && !android && with_gvisor

// SPDX-License-Identifier: GPL-3.0-only

package main

import (
	"bufio"
	"context"
	"encoding/binary"
	"fmt"
	"io"
	"net"
	"net/http"
	"os"
	"os/exec"
	"strings"
	"syscall"
	"testing"
	"time"

	"github.com/metacubex/gvisor/pkg/tcpip"
	"github.com/metacubex/gvisor/pkg/tcpip/adapters/gonet"
	"github.com/metacubex/gvisor/pkg/tcpip/link/fdbased"
	"github.com/metacubex/gvisor/pkg/tcpip/network/ipv4"
	"github.com/metacubex/gvisor/pkg/tcpip/stack"
	C "github.com/metacubex/mihomo/constant"
	ss "github.com/metacubex/mihomo/transport/shadowsocks/core"
	"github.com/metacubex/mihomo/transport/socks5"
	tun "github.com/metacubex/sing-tun"
	"github.com/miekg/dns"
)

// The stream pair carries the control protocol. A datagram pair stands in for
// the packet-oriented TUN device without requiring root or /dev/net/tun.
func socketPair(t *testing.T, kind int) (*os.File, *os.File) {
	t.Helper()
	pair, err := syscall.Socketpair(syscall.AF_UNIX, kind|syscall.SOCK_CLOEXEC, 0)
	if err != nil {
		t.Fatal(err)
	}
	first := os.NewFile(uintptr(pair[0]), "first")
	second := os.NewFile(uintptr(pair[1]), "second")
	t.Cleanup(func() { first.Close(); second.Close() })
	return first, second
}

func controlConn(t *testing.T, fd *os.File) *net.UnixConn {
	t.Helper()
	conn, err := net.FileConn(fd)
	fd.Close()
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { conn.Close() })
	if err := conn.SetDeadline(time.Now().Add(12 * time.Second)); err != nil {
		t.Fatal(err)
	}
	return conn.(*net.UnixConn)
}

// Respond within a local mock node. Neither example.org nor vpslink.test
// is ever resolved or contacted using the host network.
func serveRequest(listener net.Listener, host, method string, cipher ss.Cipher) error {
	c, err := listener.Accept()
	if err != nil {
		return err
	}
	defer c.Close()
	c.SetDeadline(time.Now().Add(5 * time.Second))
	var addr socks5.Addr
	if cipher == nil {
		var cmd socks5.Command
		addr, cmd, _, err = socks5.ServerHandshake(c, nil)
		if err == nil && cmd != socks5.CmdConnect {
			return fmt.Errorf("unexpected SOCKS command %d", cmd)
		}
	} else {
		c = cipher.StreamConn(c)
		addr, err = socks5.ReadAddr(c, make([]byte, socks5.MaxAddrLen))
	}
	if err != nil || addr.String() != host+":80" {
		return fmt.Errorf("unexpected proxy destination %s (%v)", addr, err)
	}
	req, err := http.ReadRequest(bufio.NewReader(c))
	if err != nil {
		return err
	}
	defer req.Body.Close()
	if req.Method != method || req.Host != host || req.RequestURI != "/" {
		return fmt.Errorf("unexpected request %s %s%s", req.Method, req.Host, req.RequestURI)
	}
	_, err = io.WriteString(c, "HTTP/1.1 204 No Content\r\nConnection: close\r\n\r\n")
	return err
}

// Simulate an application on the phone. Ask the tunnel for a fake IP and
// make a real TCP request to that IP. The proxy must see the original name.
func checkTunnel(t *testing.T, device *os.File) {
	checkTunnelWithin(t, device, 4*time.Second)
}

func checkTunnelWithin(t *testing.T, device *os.File, timeout time.Duration) {
	t.Helper()
	link, err := fdbased.New(&fdbased.Options{FDs: []int{int(device.Fd())}, MTU: tunnelMTU})
	if err != nil {
		t.Fatal(err)
	}
	client, err := tun.NewGVisorStack(link)
	if err != nil {
		t.Fatal(err)
	}
	defer client.Close()
	defer link.Attach(nil)
	local := tcpip.ProtocolAddress{
		Protocol:          ipv4.ProtocolNumber,
		AddressWithPrefix: tcpip.AddrFrom4([4]byte{198, 18, 0, 1}).WithPrefix(),
	}
	if err := client.AddProtocolAddress(tun.DefaultNIC, local, stack.AddressProperties{}); err != nil {
		t.Fatal(err)
	}

	server := tcpip.FullAddress{Addr: tcpip.AddrFrom4([4]byte{198, 18, 0, 2}), Port: 53}
	udp, err := gonet.DialUDP(client, nil, &server, ipv4.ProtocolNumber)
	if err != nil {
		t.Fatal(err)
	}
	defer udp.Close()
	udp.SetDeadline(time.Now().Add(4 * time.Second))
	query := new(dns.Msg).SetQuestion("vpslink.test.", dns.TypeA)
	question, err := query.Pack()
	if err != nil {
		t.Fatal(err)
	}
	if _, err := udp.Write(question); err != nil {
		t.Fatal(err)
	}
	buf := make([]byte, 1500)
	n, err := udp.Read(buf)
	if err != nil {
		t.Fatal(err)
	}
	var reply dns.Msg
	if err := reply.Unpack(buf[:n]); err != nil || !reply.Response || reply.Id != query.Id || len(reply.Answer) != 1 {
		t.Fatalf("invalid DNS answer: %v (%v)", &reply, err)
	}
	a, ok := reply.Answer[0].(*dns.A)
	_, pool, _ := net.ParseCIDR("198.18.0.0/16")
	if !ok || a.Hdr.Name != "vpslink.test." || !pool.Contains(a.A) {
		t.Fatalf("unexpected fake-IP answer: %v", reply.Answer)
	}

	ctx, cancel := context.WithTimeout(t.Context(), timeout)
	defer cancel()
	target := tcpip.FullAddress{Addr: tcpip.AddrFromSlice(a.A.To4()), Port: 80}
	tcp, err := gonet.DialContextTCP(ctx, client, target, ipv4.ProtocolNumber)
	if err != nil {
		t.Fatal(err)
	}
	defer tcp.Close()
	tcp.SetDeadline(time.Now().Add(timeout))
	request, err := http.NewRequest("GET", "http://vpslink.test/", nil)
	if err != nil {
		t.Fatal(err)
	}
	if err := request.Write(tcp); err != nil {
		t.Fatal(err)
	}
	response, err := http.ReadResponse(bufio.NewReader(tcp), request)
	if err != nil {
		t.Fatal(err)
	}
	defer response.Body.Close()
	if response.StatusCode != 204 {
		t.Fatalf("unexpected HTTP status %s", response.Status)
	}
}

func TestTunnel(t *testing.T) {
	// Mihomo keeps global TUN state even after Shutdown. Match Android,
	// which launches a fresh core for each VPN session.
	if protocol := os.Getenv("VPSLINK_TEST_PROTOCOL"); protocol != "" {
		if protocol == "Hysteria2" {
			testHysteria2Tunnel(t)
			return
		}
		testTunnel(t, protocol == "Shadowsocks")
		return
	}
	self, err := os.Executable()
	if err != nil {
		t.Fatal(err)
	}
	for _, protocol := range []string{"SOCKS5", "Shadowsocks", "Hysteria2"} {
		t.Run(protocol, func(t *testing.T) {
			cmd := exec.CommandContext(t.Context(), self, "-test.run=^TestTunnel$", "-test.timeout=30s")
			cmd.Env = append(os.Environ(), "VPSLINK_TEST_PROTOCOL="+protocol)
			if output, err := cmd.CombinedOutput(); err != nil {
				t.Fatalf("%v: %s", err, output)
			}
		})
	}
}

func testTunnel(t *testing.T, shadowsocks bool) {
	home := t.TempDir()
	t.Chdir(home)
	defer C.SetHomeDir(C.Path.HomeDir())
	C.SetHomeDir(home)
	proxy, err := net.Listen("tcp4", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer proxy.Close()
	port := proxy.Addr().(*net.TCPAddr).Port
	var cipher ss.Cipher
	node := fmt.Sprintf(`{"name":"Test","type":"socks5","server":"127.0.0.1","port":%d}`, port)
	if shadowsocks {
		cipher, err = ss.PickCipher("aes-256-gcm", nil, "test-only")
		if err != nil {
			t.Fatal(err)
		}
		node = fmt.Sprintf(`{"name":"Test","type":"ss","server":"127.0.0.1","port":%d,"cipher":"aes-256-gcm","password":"test-only"}`, port)
	}
	requests := make(chan error, 2)
	go func() {
		for round := range 2 {
			// The primary probe fails. Only the fallback and the data request succeed.
			bad, err := proxy.Accept()
			if err != nil {
				requests <- err
				return
			}
			bad.Close()
			if err := serveRequest(proxy, "example.org", "HEAD", cipher); err != nil {
				requests <- err
				return
			}
			requests <- serveRequest(proxy, "vpslink.test", "GET", cipher)
			if round == 0 {
				// A manual recheck on the same TUN now succeeds on the first site.
				if err := serveRequest(proxy, "unavailable.test", "HEAD", cipher); err != nil {
					requests <- err
					return
				}
			}
		}
	}()

	device, fd := socketPair(t, syscall.SOCK_DGRAM)
	first, second := socketPair(t, syscall.SOCK_STREAM)
	control, child := controlConn(t, first), controlConn(t, second)
	if !sameUser(child) {
		t.Fatal("unable to authenticate local peer")
	}
	done := make(chan error, 1)
	go func() {
		defer child.Close()
		done <- run(child, nil, "http://unavailable.test/", "http://example.org/")
	}()

	if _, _, err := control.WriteMsgUnix([]byte{'T'}, syscall.UnixRights(int(fd.Fd())), nil); err != nil {
		t.Fatal(err)
	}
	fd.Close()
	if err := binary.Write(control, binary.BigEndian, uint32(len(node))); err != nil {
		t.Fatal(err)
	}
	if _, err := io.WriteString(control, node); err != nil {
		t.Fatal(err)
	}

	send := func(generation, network int64) {
		t.Helper()
		if err := binary.Write(control, binary.BigEndian, networkPath{generation, network}); err != nil {
			t.Fatal(err)
		}
	}
	send(1, 100)
	lines := bufio.NewScanner(control)
	if !lines.Scan() || lines.Text() != "READY" {
		t.Fatalf("expected READY, got %q (%v)", lines.Text(), lines.Err())
	}
	checkPath := func(generation, network int64) {
		t.Helper()
		for lines.Scan() && (strings.HasPrefix(lines.Text(), "STATS ") || strings.HasPrefix(lines.Text(), "CHECK ")) {
		}
		var gen, ms int64
		if _, err := fmt.Sscanf(lines.Text(), "PROBE %d %d", &gen, &ms); err != nil || gen != generation || ms < 1 || activeNetwork.Load() != network {
			t.Fatalf("probe failed: %q (%v)", lines.Text(), lines.Err())
		}
		fields := strings.Fields(lines.Text())
		if len(fields) != 14 || fields[3] != "4" || fields[9] != "4" || fields[10] != "204" {
			t.Fatalf("missing successful fallback in diagnostic: %s", lines.Text())
		}
		checkTunnel(t, device)
		select {
		case err := <-requests:
			if err != nil {
				t.Fatal(err)
			}
		case <-time.After(2 * time.Second):
			t.Fatal("request did not reach the proxy")
		}
	}
	checkPath(1, 100)
	send(-1, 1)
	for lines.Scan() && (strings.HasPrefix(lines.Text(), "STATS ") || strings.HasPrefix(lines.Text(), "CHECK ")) {
	}
	fields := strings.Fields(lines.Text())
	if len(fields) != 14 || fields[1] != "1" || fields[4] != "4" || fields[5] != "204" || fields[9] != "0" {
		t.Fatalf("manual recheck failed: %s", lines.Text())
	}
	// Lose Wi-Fi, ignore an outdated event, then use mobile data without replacing the TUN.
	send(2, offline)
	for activeNetwork.Load() != offline {
		if !lines.Scan() || !strings.HasPrefix(lines.Text(), "STATS ") {
			t.Fatalf("expected idle TUN, got %q", lines.Text())
		}
	}
	send(1, 100)
	send(-1, 1)
	send(3, 200)
	checkPath(3, 200)
	var up, down int64
	for lines.Scan() {
		if _, err := fmt.Sscanf(lines.Text(), "STATS %d %d", &up, &down); err != nil {
			t.Fatalf("invalid statistics: %q", lines.Text())
		}
		if up > 0 && down > 0 {
			break
		}
	}
	if up <= 0 || down <= 0 {
		t.Fatalf("expected bidirectional traffic, got %d up and %d down (%v)", up, down, lines.Err())
	}
	control.Close()
	select {
	case err := <-done:
		if err != nil {
			t.Fatal(err)
		}
	case <-time.After(3 * time.Second):
		t.Fatal("core did not stop after disconnect")
	}
}

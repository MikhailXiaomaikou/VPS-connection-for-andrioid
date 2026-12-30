// SPDX-License-Identifier: GPL-3.0-only
// The VPN service launches one isolated process per session. Its private Unix
// socket carries the TUN descriptor and one selected node, never a full profile.
package main

import (
	"encoding/binary"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net"
	"net/netip"
	"os"
	"syscall"
	"time"

	"github.com/metacubex/mihomo/component/process"
	"github.com/metacubex/mihomo/config"
	C "github.com/metacubex/mihomo/constant"
	"github.com/metacubex/mihomo/hub/executor"
	"github.com/metacubex/mihomo/listener"
	"github.com/metacubex/mihomo/log"
)

const tunnelMTU = 1280 // Also configured in TunnelService for mobile paths with lower MTU.

func main() {
	home, err := os.Getwd()
	if err != nil || len(os.Args) != 2 {
		os.Exit(1)
	}
	C.SetHomeDir(home)
	log.SetLevel(log.SILENT)
	if os.Args[1] == "--import-links" {
		if importLinks(os.Stdin, os.Stdout) != nil {
			os.Exit(1)
		}
		return
	}
	// No filesystem socket is required. A random name limits collisions, and
	// both endpoints check the kernel-provided UID before any data is sent.
	server, err := net.ListenUnix("unix", &net.UnixAddr{Name: "@" + os.Args[1], Net: "unix"})
	if err != nil {
		os.Exit(1)
	}
	fmt.Println("LISTEN")
	defer server.Close()
	server.SetDeadline(time.Now().Add(20 * time.Second))
	conn, err := server.AcceptUnix()
	if err != nil {
		os.Exit(1)
	}
	defer conn.Close()
	if sameUser(conn) {
		server.SetDeadline(time.Time{})
		run(conn, server, "https://www.gstatic.com/generate_204", "https://cp.cloudflare.com/generate_204")
	}
}

func sameUser(conn *net.UnixConn) bool {
	raw, err := conn.SyscallConn()
	if err != nil {
		return false
	}
	allowed := false
	err = raw.Control(func(fd uintptr) {
		peer, e := syscall.GetsockoptUcred(int(fd), syscall.SOL_SOCKET, syscall.SO_PEERCRED)
		allowed = e == nil && int(peer.Uid) == os.Getuid()
	})
	return err == nil && allowed
}

func receive(conn *net.UnixConn) (int, error) {
	marker := make([]byte, 1)
	buf := make([]byte, syscall.CmsgSpace(4))
	n, oob, flags, _, err := conn.ReadMsgUnix(marker, buf)
	if err != nil || n != 1 || marker[0] != 'T' || flags&syscall.MSG_CTRUNC != 0 {
		return 0, errors.New("missing TUN descriptor")
	}
	msgs, err := syscall.ParseSocketControlMessage(buf[:oob])
	if err != nil || len(msgs) != 1 {
		return 0, errors.New("invalid control message")
	}
	fds, err := syscall.ParseUnixRights(&msgs[0])
	if err != nil || len(fds) != 1 || fds[0] < 3 {
		return 0, errors.New("invalid descriptor")
	}
	return fds[0], nil
}

// Enable sing-quic's shared in-flight handshake so that one short-lived
// caller cannot cancel QUIC setup for other apps. Preserve explicit options.
func nodeOptions(data []byte) (map[string]any, error) {
	var node map[string]any
	if err := json.Unmarshal(data, &node); err != nil || node == nil {
		return nil, errors.New("invalid node")
	}
	node["name"] = "EXIT"
	if alt, ok := node["server-ipv6"]; ok {
		original, _ := node["server"].(string)
		base, _ := netip.ParseAddr(original)
		text, _ := alt.(string)
		peer, _ := netip.ParseAddr(text)
		if node["type"] != "hysteria2" || !base.Is4() || !peer.Is6() || peer.Zone() != "" ||
			!netip.MustParsePrefix("2000::/3").Contains(peer) || node["ports"] != nil || node["realm-opts"] != nil ||
			node["ip-version"] != nil || node["handshake-timeout"] != nil {
			return nil, errors.New("invalid IPv6 peer")
		}
	}
	if node["type"] == "hysteria2" {
		if _, explicit := node["handshake-timeout"]; !explicit {
			node["handshake-timeout"] = 15
		}
	}
	return node, nil
}

func configuration(data []byte, fd int) (*config.Config, error) {
	node, err := nodeOptions(data)
	if err != nil {
		return nil, err
	}
	raw := config.DefaultRawConfig()
	// Only the proxy endpoint may use IPv6. Leave application traffic,
	// fake-IP DNS and the Android VPN's IPv4-only routes unchanged.
	host, _ := node["server"].(string)
	ip, _ := netip.ParseAddr(host)
	raw.IPv6 = node["type"] == "hysteria2" && (ip.Is6() || node["server-ipv6"] != nil)
	raw.Tun.Inet6Address = nil
	raw.DNS.IPv6 = false
	selectPeer(node)
	raw.FindProcessMode = process.FindProcessOff
	raw.LogLevel = log.SILENT
	raw.Profile.StoreSelected = false
	raw.Proxy = []map[string]any{node}
	raw.Rule = []string{"MATCH,EXIT"}
	raw.DNS.Enable = true
	raw.DNS.EnhancedMode = C.DNSFakeIP
	raw.DNS.FakeIPFilter = nil
	raw.DNS.FallbackFilter.GeoIP = false
	// Resolve the proxy itself independently; send remote lookups via EXIT.
	raw.DNS.ProxyServerNameserver = []string{"https://223.5.5.5/dns-query", "https://1.1.1.1/dns-query"}
	raw.DNS.NameServer = []string{"https://1.1.1.1/dns-query#EXIT", "https://8.8.8.8/dns-query#EXIT"}
	raw.Tun.Enable = true
	raw.Tun.FileDescriptor = fd
	raw.Tun.Stack = C.TunGvisor
	raw.Tun.MTU = tunnelMTU
	raw.Tun.AutoRoute = false
	raw.Tun.AutoDetectInterface = false
	raw.Tun.DNSHijack = []string{"any:53", "tcp://any:53"}
	return config.ParseRawConfig(raw)
}

func run(conn *net.UnixConn, server *net.UnixListener, probeURLs ...string) error {
	conn.SetDeadline(time.Now().Add(12 * time.Second))
	fd, err := receive(conn)
	if err != nil {
		return err
	}
	var length uint32
	if binary.Read(conn, binary.BigEndian, &length) != nil || length == 0 || length > 2<<20 {
		return errors.New("invalid node length")
	}
	data := make([]byte, length)
	if _, err = io.ReadFull(conn, data); err != nil {
		return err
	}
	var path networkPath
	if err = binary.Read(conn, binary.BigEndian, &path); err != nil {
		return err
	}
	activeNetwork.Store(path.Handle)
	cfg, err := configuration(data, fd)
	if err != nil {
		fmt.Fprintln(conn, "CONFIG")
		return err
	}
	executor.ApplyConfig(cfg, true)
	defer executor.Shutdown()
	if !listener.GetTunConf().Enable {
		fmt.Fprintln(conn, "TUN")
		return errors.New("TUN startup failed")
	}
	conn.SetDeadline(time.Time{})
	if _, err = fmt.Fprintln(conn, "READY"); err != nil {
		return err
	}
	return monitor(conn, server, cfg, data, path, probeURLs)
}

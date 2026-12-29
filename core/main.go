// SPDX-License-Identifier: GPL-3.0-only
// The VPN service launches one isolated process per session. Its private Unix
// socket carries the TUN descriptor and one selected node, never a full profile.
package main

import (
	"context"
	"encoding/binary"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net"
	"os"
	"syscall"
	"time"

	"github.com/metacubex/mihomo/component/process"
	"github.com/metacubex/mihomo/config"
	C "github.com/metacubex/mihomo/constant"
	"github.com/metacubex/mihomo/hub/executor"
	"github.com/metacubex/mihomo/listener"
	"github.com/metacubex/mihomo/log"
	"github.com/metacubex/mihomo/tunnel/statistic"
)

const probe = "https://www.gstatic.com/generate_204"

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
	server.SetDeadline(time.Now().Add(20 * time.Second))
	conn, err := server.AcceptUnix()
	server.Close()
	if err != nil {
		os.Exit(1)
	}
	defer conn.Close()
	if sameUser(conn) {
		run(conn, probe)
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

func configuration(data []byte, fd int) (*config.Config, error) {
	var node map[string]any
	if err := json.Unmarshal(data, &node); err != nil || node == nil {
		return nil, errors.New("invalid node")
	}
	node["name"] = "EXIT"
	raw := config.DefaultRawConfig()
	raw.IPv6 = false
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
	raw.Tun.MTU = 1500
	raw.Tun.AutoRoute = false
	raw.Tun.AutoDetectInterface = false
	raw.Tun.DNSHijack = []string{"any:53", "tcp://any:53"}
	return config.ParseRawConfig(raw)
}

func run(conn *net.UnixConn, probeURL string) error {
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
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	// A closed parent releases the TUN even if Android kills the app.
	go func() { io.Copy(io.Discard, conn); cancel() }()
	tick := time.NewTicker(time.Second)
	defer tick.Stop()
	check := time.NewTimer(0)
	defer check.Stop()
	result := make(chan string, 1)
	for {
		select {
		case <-ctx.Done():
			return nil
		case <-check.C:
			go func() {
				req, stop := context.WithTimeout(ctx, 10*time.Second)
				defer stop()
				ms, e := cfg.Proxies["EXIT"].URLTest(req, probeURL, nil)
				if e != nil {
					result <- "FAIL"
				} else {
					result <- fmt.Sprintf("OK %d", ms)
				}
			}()
		case status := <-result:
			if _, err = fmt.Fprintln(conn, status); err != nil {
				return err
			}
			if status == "FAIL" {
				check.Reset(20 * time.Second)
			} else {
				check.Reset(2 * time.Minute)
			}
		case <-tick.C:
			up, down := statistic.DefaultManager.Total()
			if _, err = fmt.Fprintln(conn, "STATS", up, down); err != nil {
				return err
			}
		}
	}
}

// SPDX-License-Identifier: GPL-3.0-only
package main

import (
	"context"
	"crypto/tls"
	"crypto/x509"
	"encoding/binary"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"maps"
	"net"
	"sync/atomic"
	"syscall"
	"time"

	"github.com/metacubex/mihomo/adapter"
	"github.com/metacubex/mihomo/component/dialer"
	"github.com/metacubex/mihomo/component/iface"
	"github.com/metacubex/mihomo/component/resolver"
	"github.com/metacubex/mihomo/config"
	C "github.com/metacubex/mihomo/constant"
	"github.com/metacubex/mihomo/tunnel"
	"github.com/metacubex/mihomo/tunnel/statistic"
)

const offline int64 = -1

// Each VPN session owns its own process. The socket hook reads this atomically.
var activeNetwork atomic.Int64

// Two big-endian Java longs. A generation prevents an old probe from marking
// the new path online, including when a previous network becomes active again.
type networkPath struct {
	Generation int64
	Handle     int64
}

// UDP connect checks the kernel route without sending a packet. Use the
// exact Android Network chosen for this generation, even when both radios
// are up. Re-read the original node on handover, never persist a failed path.
func selectPeer(node map[string]any) {
	ip, _ := node["server-ipv6"].(string)
	if ip == "" || dialer.DefaultSocketHook == nil {
		return
	}
	d := net.Dialer{Control: dialer.DefaultSocketHook}
	port, _ := node["port"].(float64)
	conn, err := d.Dial("udp6", net.JoinHostPort(ip, fmt.Sprint(int(port))))
	if err != nil {
		delete(node, "server-ipv6")
		return
	}
	_ = conn.Close()
}

func changeNetwork(cfg *config.Config, data []byte, path networkPath) error {
	activeNetwork.Store(path.Handle)
	iface.FlushCache()
	// Keep the TUN file descriptor, fake-IP mappings and traffic counters.
	// Drop stale TCP/UDP connections and the proxy's multiplexed transports.
	statistic.DefaultManager.Range(func(c statistic.Tracker) bool {
		_ = c.Close()
		return true
	})
	previous := cfg.Proxies["EXIT"]
	if path.Handle != offline {
		node, err := nodeOptions(data)
		if err != nil {
			return err
		}
		selectPeer(node)
		next, err := adapter.ParseProxy(node, adapter.WithTunnelForAPI(tunnel.Tunnel))
		if err != nil {
			return err
		}
		proxies := maps.Clone(cfg.Proxies)
		proxies["EXIT"] = next
		tunnel.UpdateProxies(proxies, cfg.Providers)
		cfg.Proxies = proxies
	}
	// Stop the previous adapter's shared dial even when the network is lost.
	if path.Handle != offline || previous.Type() == C.Hysteria2 {
		_ = previous.Close()
	}
	resolver.ClearCache()
	resolver.ResetConnection()
	return nil
}

// Return only coarse failure classes. Neither the node address nor native
// error text should ever be sent to the UI. None identifies a specific cause.
func failure(err error) int {
	var dns *net.DNSError
	var cert *tls.CertificateVerificationError
	var hostname x509.HostnameError
	var issuer x509.UnknownAuthorityError
	var invalid x509.CertificateInvalidError
	var op *net.OpError
	var timeout net.Error
	switch {
	case errors.As(err, &dns), errors.Is(err, resolver.ErrIPNotFound):
		return -1
	case errors.As(err, &cert), errors.As(err, &hostname), errors.As(err, &issuer), errors.As(err, &invalid):
		return -2
	case errors.Is(err, syscall.ECONNRESET):
		return -3
	case errors.Is(err, syscall.ECONNREFUSED):
		return -7
	case errors.Is(err, syscall.ENETUNREACH), errors.Is(err, syscall.EHOSTUNREACH), errors.Is(err, syscall.ENETDOWN):
		return -8
	case errors.Is(err, resolver.ErrIPv6Disabled), errors.Is(err, resolver.ErrIPVersion):
		return -9
	case errors.Is(err, context.DeadlineExceeded), errors.As(err, &timeout) && timeout.Timeout():
		return -4
	case errors.As(err, &op) && op.Op == "dial":
		return -5
	case errors.Is(err, io.EOF), errors.Is(err, io.ErrUnexpectedEOF):
		return -6
	}
	return 0
}

// A timed-out shared offer is discarded by the adapter. Warm a fresh
// session on the selected node once, then back off on a persistently bad
// path. Avoid closing unrelated live streams or switching credentials.
func nextCheck(r probeResult, failures int) time.Duration {
	if r.delay > 0 {
		return 2 * time.Minute
	}
	if failures > 1 {
		return 20 * time.Second
	}
	if r.sharedTimeout() != nil {
		return time.Second
	}
	return 5 * time.Second
}

func monitor(conn *net.UnixConn, server *net.UnixListener, cfg *config.Config, node []byte, path networkPath, urls []string) error {
	var profile struct {
		Alternate string `json:"server-ipv6"`
	}
	if err := json.Unmarshal(node, &profile); err != nil {
		return errors.New("invalid node")
	}
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	route, stopRoute := context.WithCancel(ctx)
	defer func() { stopRoute() }()
	var updates chan *net.UnixConn
	if server != nil {
		updates = make(chan *net.UnixConn)
		go acceptUpdates(ctx, server, updates)
	}
	changes := make(chan networkPath)
	go func() {
		defer cancel()
		for {
			var next networkPath
			if binary.Read(conn, binary.BigEndian, &next) != nil {
				return // EOF also handles process death on the Android side.
			}
			select {
			case changes <- next:
			case <-ctx.Done():
				return
			}
		}
	}()

	tick := time.NewTicker(time.Second)
	defer tick.Stop()
	check := time.NewTimer(0)
	defer check.Stop()
	results := make(chan probeResult, 1)
	failures := 0
	running := false
	for {
		select {
		case <-ctx.Done():
			return nil
		case request := <-updates:
			if path.Handle == offline {
				request.Close()
				continue
			}
			go serveUpdate(route, request, updateClient(cfg.Proxies["EXIT"]))
		case next := <-changes:
			// A negative generation requests a check on the current path.
			// Coalesce taps while measuring, and drop taps for old networks.
			if next.Generation == -1 && next.Handle == path.Generation && !running && path.Handle != offline {
				check.Reset(0)
				continue
			}
			if next.Generation <= path.Generation {
				continue
			}
			stopRoute()
			route, stopRoute = context.WithCancel(ctx)
			check.Stop()
			path = next
			running = false
			failures = 0
			if err := changeNetwork(cfg, node, path); err != nil {
				return err
			}
			if path.Handle != offline {
				check.Reset(0)
			}
		case <-check.C:
			if path.Handle == offline || running {
				continue
			}
			running = true
			if _, err := fmt.Fprintln(conn, "CHECK", path.Generation); err != nil {
				return err
			}
			go func(attempt context.Context, proxy C.Proxy, gen int64) {
				r := probe(attempt, proxy, urls)
				r.generation = gen
				select {
				case results <- r:
				case <-attempt.Done():
				}
			}(route, cfg.Proxies["EXIT"], path.Generation)
		case r := <-results:
			if r.generation != path.Generation {
				continue
			}
			running = false
			if profile.Alternate != "" && r.sites[0].family == 0 && r.sites[1].family == 0 {
				r.address = 46 // Neither stream established the active address family.
			}
			if _, err := io.WriteString(conn, r.line()); err != nil {
				return err
			}
			if r.delay > 0 {
				failures = 0
			} else {
				failures++
			}
			check.Reset(nextCheck(r, failures))
		case <-tick.C:
			up, down := statistic.DefaultManager.Total()
			if _, err := fmt.Fprintln(conn, "STATS", up, down); err != nil {
				return err
			}
		}
	}
}

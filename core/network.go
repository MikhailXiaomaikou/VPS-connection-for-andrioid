// SPDX-License-Identifier: GPL-3.0-only
package main

import (
	"context"
	"encoding/binary"
	"encoding/json"
	"fmt"
	"maps"
	"net"
	"sync/atomic"
	"time"

	"github.com/metacubex/mihomo/adapter"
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

func changeNetwork(cfg *config.Config, data []byte, path networkPath) error {
	activeNetwork.Store(path.Handle)
	iface.FlushCache()
	// Keep the TUN file descriptor, fake-IP mappings and traffic counters.
	// Drop stale TCP/UDP connections and the proxy's multiplexed transports.
	statistic.DefaultManager.Range(func(c statistic.Tracker) bool {
		_ = c.Close()
		return true
	})
	if path.Handle != offline {
		var node map[string]any
		if err := json.Unmarshal(data, &node); err != nil {
			return err
		}
		node["name"] = "EXIT"
		next, err := adapter.ParseProxy(node, adapter.WithTunnelForAPI(tunnel.Tunnel))
		if err != nil {
			return err
		}
		previous := cfg.Proxies["EXIT"]
		proxies := maps.Clone(cfg.Proxies)
		proxies["EXIT"] = next
		tunnel.UpdateProxies(proxies, cfg.Providers)
		cfg.Proxies = proxies
		_ = previous.Close()
	}
	resolver.ClearCache()
	resolver.ResetConnection()
	return nil
}

type probeResult struct {
	generation int64
	delay      uint16
}

func probe(ctx context.Context, proxy C.Proxy, urls []string) uint16 {
	for _, url := range urls {
		if ctx.Err() != nil {
			break
		}
		attempt, stop := context.WithTimeout(ctx, 5*time.Second)
		ms, err := proxy.URLTest(attempt, url, nil)
		stop()
		if err == nil && ms != 0 {
			return ms
		}
	}
	return 0
}

func monitor(conn *net.UnixConn, cfg *config.Config, node []byte, path networkPath, urls []string) error {
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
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
	var stopProbe context.CancelFunc
	failures := 0
	for {
		select {
		case <-ctx.Done():
			return nil
		case next := <-changes:
			if next.Generation <= path.Generation {
				continue
			}
			if stopProbe != nil {
				stopProbe()
			}
			check.Stop()
			path = next
			failures = 0
			if err := changeNetwork(cfg, node, path); err != nil {
				return err
			}
			if path.Handle != offline {
				check.Reset(0)
			}
		case <-check.C:
			if path.Handle == offline {
				continue
			}
			attempt, stop := context.WithCancel(ctx)
			stopProbe = stop
			go func(proxy C.Proxy, gen int64) {
				defer stop()
				r := probeResult{gen, probe(attempt, proxy, urls)}
				select {
				case results <- r:
				case <-attempt.Done():
				}
			}(cfg.Proxies["EXIT"], path.Generation)
		case r := <-results:
			if r.generation != path.Generation {
				continue
			}
			if _, err := fmt.Fprintf(conn, "PROBE %d %d\n", r.generation, r.delay); err != nil {
				return err
			}
			if r.delay != 0 {
				failures = 0
				check.Reset(2 * time.Minute)
			} else {
				failures++
				if failures == 1 {
					check.Reset(5 * time.Second)
				} else {
					check.Reset(20 * time.Second)
				}
			}
		case <-tick.C:
			up, down := statistic.DefaultManager.Total()
			if _, err := fmt.Fprintln(conn, "STATS", up, down); err != nil {
				return err
			}
		}
	}
}

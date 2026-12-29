// SPDX-License-Identifier: GPL-3.0-only
package main

import (
	"context"
	"crypto/tls"
	"fmt"
	"net"
	"net/http"
	"net/http/httptrace"
	"net/netip"
	"sync/atomic"
	"time"

	"github.com/metacubex/mihomo/component/ca"
	"github.com/metacubex/mihomo/component/resolver"
	C "github.com/metacubex/mihomo/constant"
)

// Wire codes shared with Diagnostics.java. Never serialize a native error,
// a hostname, node parameters or request/response content.
const (
	unused = iota
	nodeStage
	tlsStage
	httpStage
	complete
)

type measurement struct {
	stage, code            int
	nodeMS, tlsMS, totalMS int
}

type probeResult struct {
	generation     int64
	delay, address int
	sites          [2]measurement
}

func (r probeResult) line() string {
	s := fmt.Sprintf("PROBE %d %d %d", r.generation, r.delay, r.address)
	for _, m := range r.sites {
		s += fmt.Sprintf(" %d %d %d %d %d", m.stage, m.code, m.nodeMS, m.tlsMS, m.totalMS)
	}
	return s + "\n"
}

func elapsedMS(start time.Time) int {
	return max(1, int(time.Since(start).Milliseconds()))
}

func nodeTimeout(proxy C.Proxy, ordinary time.Duration) time.Duration {
	if proxy.Type() == C.Hysteria2 {
		return 15 * time.Second
	}
	return ordinary
}

// Measure the actual request through the selected adapter. A successful
// DialContext is not proof of authentication, especially for lazy protocols.
// No direct test to a third party or extra bare TCP connection is required.
func measure(ctx context.Context, proxy C.Proxy, address string, dialLimit time.Duration) (m measurement) {
	start := time.Now()
	defer func() { m.totalMS = elapsedMS(start) }()
	m.stage = nodeStage
	req, err := http.NewRequestWithContext(ctx, http.MethodHead, address, nil)
	if err != nil {
		return
	}
	port := "443"
	if req.URL.Scheme == "http" { // Local test servers only.
		port = "80"
	}
	var target C.Metadata
	if target.SetRemoteAddress(net.JoinHostPort(req.URL.Hostname(), port)) != nil {
		return
	}
	dial, stopDial := context.WithTimeout(ctx, nodeTimeout(proxy, dialLimit))
	stream, err := proxy.DialContext(dial, &target)
	stopDial()
	if err != nil {
		m.code = failure(err)
		return
	}
	defer stream.Close()
	m.nodeMS = elapsedMS(start)
	// Start fresh clocks on this stream. A slow node setup must not consume
	// the site's TLS or response window. Route changes still cancel all stages.
	const handshake, response = 10 * time.Second, 6 * time.Second
	web, stopWeb := context.WithTimeout(ctx, handshake+response+time.Second)
	defer stopWeb()
	// Reuse this one stream. Disable redirects and connection reuse, and
	// require the normal TLS certificate chain for the original hostname.
	transport := &http.Transport{
		DialContext: func(context.Context, string, string) (net.Conn, error) {
			return stream, nil
		},
		DisableKeepAlives:     true,
		TLSHandshakeTimeout:   handshake,
		ResponseHeaderTimeout: response,
		TLSClientConfig:       &tls.Config{RootCAs: ca.GetCertPool()},
	}
	defer transport.CloseIdleConnections()
	var connected atomic.Int64
	req = req.WithContext(httptrace.WithClientTrace(web, &httptrace.ClientTrace{
		GotConn: func(httptrace.GotConnInfo) {
			connected.Store(int64(elapsedMS(start)))
		},
	}))
	resp, err := transport.RoundTrip(req)
	m.stage = tlsStage
	if ready := int(connected.Load()); ready != 0 {
		m.stage = httpStage
		m.tlsMS = max(0, ready-m.nodeMS)
	}
	if err != nil {
		m.code = failure(err)
		return
	}
	resp.Body.Close()
	m.code = resp.StatusCode
	if m.code == http.StatusNoContent {
		m.stage = complete
	}
	return
}

func probe(ctx context.Context, proxy C.Proxy, urls []string) (r probeResult) {
	host, _, _ := net.SplitHostPort(proxy.Addr())
	if ip, err := netip.ParseAddr(host); err == nil {
		r.address = 4
		if ip.Unmap().Is6() {
			r.address = 6
		}
	}
	// Allow the backup a little longer on high-latency mobile paths.
	for i, limit := range []time.Duration{5 * time.Second, 9 * time.Second} {
		if i >= len(urls) || ctx.Err() != nil {
			break
		}
		m := measure(ctx, proxy, urls[i], limit)
		r.sites[i] = m
		if m.stage == complete {
			r.delay = m.totalMS
			return
		}
		code := min(m.code, 0)
		if i == 0 {
			r.delay = code
		} else if r.delay != code {
			r.delay = 0
		}
	}
	// For a hostname, distinguish a DNS failure from a node connection
	// failure using the core's existing node resolver. Never look up an IP.
	if r.address == 0 && host != "" && ctx.Err() == nil &&
		r.sites[0].stage == nodeStage && r.sites[1].stage == nodeStage {
		dns, cancel := context.WithTimeout(ctx, 3*time.Second)
		defer cancel()
		ips, err := resolver.LookupIPWithResolver(dns, host, resolver.ProxyServerHostResolver)
		if err != nil || len(ips) == 0 {
			r.address = -1
		} else {
			r.address = 1
		}
	}
	return
}

// SPDX-License-Identifier: GPL-3.0-only
package main

import (
	"context"
	"crypto/tls"
	"errors"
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
	"github.com/metacubex/sing/common"
)

// Wire codes shared with Diagnostics.java. Never serialize a native error,
// a hostname, node parameters or request/response content.
const (
	unused = iota
	nodeStage
	tlsStage
	httpStage
	complete
	stopped // other site succeeded, no failure inferred
)

// QUIC counters describe the shared connection, including simultaneous app
// traffic. Take both snapshots from the actual stream, never a new session.
type quicObserver interface {
	QUICStats() (time.Duration, uint64, uint64, uint64)
}

type quicSample struct {
	rttMS                int64
	sent, received, lost uint64
}

// The token is local to one pending Hysteria2 offer. It is never serialized.
// Read the counters once for the pair, not as two independent web failures.
type setupObserver interface {
	QUICSetup() (token any, attempts int, sent, received, bytes uint64, complete bool)
}

func observeQUIC(observer quicObserver, sample *quicSample) func() {
	_, tx, rx, lost := observer.QUICStats()
	return func() {
		rtt, tx2, rx2, lost2 := observer.QUICStats()
		sample.rttMS = max(1, rtt.Milliseconds())
		sample.sent = tx2 - tx
		sample.received = rx2 - rx
		// Late acknowledgments can undo previous loss declarations.
		if lost2 > lost {
			sample.lost = lost2 - lost
		}
	}
}

type measurement struct {
	stage, code, family    int
	nodeMS, tlsMS, totalMS int
	quic                   quicSample
	setup                  setupObserver
}

type probeResult struct {
	generation     int64
	delay, address int
	sites          [2]measurement
}

// Both sites must have timed out on the same offer. Neither a site failure
// nor a credential / certificate rejection should trigger a fast retry.
func (r probeResult) sharedTimeout() setupObserver {
	a, b := r.sites[0], r.sites[1]
	if r.delay != -4 || a.setup == nil || b.setup == nil {
		return nil
	}
	first, _, _, _, _, _ := a.setup.QUICSetup()
	second, attempts, _, _, _, _ := b.setup.QUICSetup()
	if first == nil || first != second || attempts < 1 || attempts > 2 {
		return nil
	}
	return b.setup
}

func (r probeResult) line() string {
	s := fmt.Sprintf("PROBE %d %d %d", r.generation, r.delay, r.address)
	for _, m := range r.sites {
		s += fmt.Sprintf(" %d %d %d %d %d", m.stage, m.code, m.nodeMS, m.tlsMS, m.totalMS)
	}
	if shared := r.sharedTimeout(); shared != nil {
		_, attempts, sent, received, bytes, complete := shared.QUICSetup()
		done := 0
		if complete {
			done = 1
		}
		s += fmt.Sprintf(" %d %d %d %d %d", attempts, sent, received, bytes, done)
		if written, ok := shared.(interface{ AuthWritten() bool }); complete && ok && written.AuthWritten() {
			s += " 1"
		}
	}
	if r.sites[0].quic.rttMS > 0 || r.sites[1].quic.rttMS > 0 {
		for _, m := range r.sites {
			q := m.quic
			s += fmt.Sprintf(" %d %d %d %d", q.rttMS, q.sent, q.received, q.lost)
		}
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
		if m.code == -4 && proxy.Type() == C.Hysteria2 {
			errors.As(err, &m.setup)
		}
		return
	}
	defer stream.Close()
	m.nodeMS = elapsedMS(start)
	if proxy.Type() == C.Hysteria2 {
		if peer, ok := common.Cast[interface{ QUICFamily() int }](stream); ok {
			m.family = peer.QUICFamily()
		}
		if observer, ok := common.Cast[quicObserver](stream); ok {
			defer observeQUIC(observer, &m.quic)()
		}
	}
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

// Give the first site a head start. When it stalls, start the other through
// the same proxy without waiting out a full TLS timeout. Always cancel the
// losing request and distinguish it from an actual timeout in the report.
func checkSites(ctx context.Context, proxy C.Proxy, urls []string, headStart time.Duration) (sites [2]measurement) {
	if len(urls) == 0 || ctx.Err() != nil {
		return
	}
	if len(urls) == 1 {
		sites[0] = measure(ctx, proxy, urls[0], 5*time.Second)
		return
	}
	ctx, cancel := context.WithCancel(ctx)
	defer cancel()
	type answer struct {
		index int
		measurement
	}
	answers := make(chan answer, 2)
	var started [2]time.Time
	start := func(i int, limit time.Duration) {
		started[i] = time.Now()
		go func() { answers <- answer{i, measure(ctx, proxy, urls[i], limit)} }()
	}
	start(0, 5*time.Second)
	timer := time.NewTimer(headStart)
	defer timer.Stop()
	select {
	case <-ctx.Done():
		return
	case result := <-answers:
		sites[0] = result.measurement
		if result.stage != complete && ctx.Err() == nil {
			sites[1] = measure(ctx, proxy, urls[1], 9*time.Second)
		}
		return
	case <-timer.C:
		start(1, 9*time.Second)
	}
	for range 2 {
		select {
		case <-ctx.Done():
			return
		case result := <-answers:
			sites[result.index] = result.measurement
			if result.stage == complete {
				other := 1 - result.index
				if sites[other].stage == unused {
					sites[other] = measurement{stage: stopped, totalMS: elapsedMS(started[other])}
				}
				return
			}
		}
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
	r.sites = checkSites(ctx, proxy, urls, 1500*time.Millisecond)
	// The configured address can be IPv4 even when IPv6 won setup.
	// Read the real peer from this stream, not a new lookup or probe.
	if r.address == 4 {
		for _, m := range r.sites {
			if m.family == 4 || m.family == 6 {
				r.address = m.family
				if m.stage == complete {
					break
				}
			}
		}
	}
	for i, m := range r.sites {
		if m.stage == unused {
			break
		}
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

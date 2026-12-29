//go:build linux && !android && with_gvisor

// SPDX-License-Identifier: GPL-3.0-only
package main

import (
	"bufio"
	"context"
	"crypto/tls"
	"errors"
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
	C "github.com/metacubex/mihomo/constant"
	"github.com/metacubex/mihomo/transport/socks5"
)

type unavailableNode struct {
	C.Proxy
	err error
}

func (p unavailableNode) Addr() string        { return "192.0.2.4:9000" }
func (p unavailableNode) Type() C.AdapterType { return C.Socks5 }
func (p unavailableNode) DialContext(context.Context, *C.Metadata) (C.Conn, error) {
	return nil, p.err
}

func TestDiagnosticEntryFailures(t *testing.T) {
	for code, err := range map[int]error{
		-3: syscall.ECONNRESET,
		-4: context.DeadlineExceeded,
		-7: syscall.ECONNREFUSED,
		-8: syscall.ENETUNREACH,
		0:  errors.New("sensitive diagnostic details"),
	} {
		proxy := unavailableNode{err: err}
		result := probe(t.Context(), proxy, []string{"https://first.test/", "https://second.test/"})
		if result.delay != code || result.address != 4 || len(strings.Fields(result.line())) != 14 {
			t.Fatalf("incorrect report %q", result.line())
		}
		for _, m := range result.sites {
			if m.stage != nodeStage || m.nodeMS != 0 || m.totalMS < 1 || m.code != code {
				t.Fatalf("wrong node stage %#v", m)
			}
		}
		if strings.Contains(result.line(), "192.0.2.4") || strings.Contains(result.line(), "sensitive") {
			t.Fatal("raw diagnostic on the control socket")
		}
	}
}

func TestDiagnosticHTTPS(t *testing.T) {
	// Serve a local certificate valid for example.com behind a mock node.
	origin := httptest.NewTLSServer(nil)
	defer origin.Close()
	if err := ca.AddCertificate(string(origin.Certificate().Raw)); err != nil {
		t.Fatal(err)
	}
	defer ca.ResetCertificate()
	for _, tc := range []struct {
		host        string
		status      string
		stage, code int
	}{
		{"example.com", "204 No Content", complete, 204},
		{"example.com", "403 Forbidden", httpStage, 403},
		{"wrong-name.invalid", "", tlsStage, -2},
	} {
		t.Run(tc.host+tc.status, func(t *testing.T) {
			node, err := net.Listen("tcp4", "127.0.0.1:0")
			if err != nil {
				t.Fatal(err)
			}
			defer node.Close()
			proxy, err := adapter.ParseProxy(map[string]any{"type": "socks5", "name": "test",
				"server": "127.0.0.1", "port": node.Addr().(*net.TCPAddr).Port})
			if err != nil {
				t.Fatal(err)
			}
			defer proxy.Close()
			go func() {
				c, err := node.Accept()
				if err != nil {
					return
				}
				defer c.Close()
				c.SetDeadline(time.Now().Add(3 * time.Second))
				host, cmd, _, err := socks5.ServerHandshake(c, nil)
				if err != nil || cmd != socks5.CmdConnect || host.String() != tc.host+":443" {
					return
				}
				secure := tls.Server(c, origin.TLS.Clone())
				req, err := http.ReadRequest(bufio.NewReader(secure))
				if err != nil {
					return
				}
				defer req.Body.Close()
				if req.Method == http.MethodHead && req.Host == tc.host {
					io.WriteString(secure, "HTTP/1.1 "+tc.status+"\r\nConnection: close\r\n\r\n")
				}
			}()
			ctx, cancel := context.WithTimeout(t.Context(), 3*time.Second)
			defer cancel()
			m := measure(ctx, proxy, "https://"+tc.host+"/generate_204", time.Second)
			if m.stage != tc.stage || m.code != tc.code {
				t.Fatalf("unexpected HTTPS result %#v", m)
			}
		})
	}
}

// The local SS port accepts the connection and reads the client's data,
// but never sends an answer. No test host is contacted outside loopback.
func TestDiagnosticAfterShadowsocksConnect(t *testing.T) {
	for _, tc := range []struct {
		address string
		stage   int
	}{
		{"https://unavailable.test/", tlsStage},
		{"http://unavailable.test/", httpStage},
	} {
		t.Run(tc.address, func(t *testing.T) {
			server, err := net.Listen("tcp4", "127.0.0.1:0")
			if err != nil {
				t.Fatal(err)
			}
			defer server.Close()
			proxy, err := adapter.ParseProxy(map[string]any{"name": "private-name", "type": "ss",
				"server": "127.0.0.1", "port": server.Addr().(*net.TCPAddr).Port,
				"cipher": "aes-256-gcm", "password": "only-for-testing"})
			if err != nil {
				t.Fatal(err)
			}
			defer proxy.Close()
			received := make(chan int64, 1)
			go func() {
				c, err := server.Accept()
				if err != nil {
					return
				}
				defer c.Close()
				c.SetDeadline(time.Now().Add(3 * time.Second))
				n, _ := io.Copy(io.Discard, c)
				received <- n
			}()
			ctx, cancel := context.WithTimeout(t.Context(), 500*time.Millisecond)
			defer cancel()
			m := measure(ctx, proxy, tc.address, time.Second)
			if m.code != -4 || m.stage != tc.stage || m.nodeMS == 0 || m.totalMS < 400 {
				t.Fatalf("wanted timeout after node connection, got %#v", m)
			}
			select {
			case n := <-received:
				if n == 0 {
					t.Fatal("no request at the SS node")
				}
			case <-time.After(2 * time.Second):
				t.Fatal("connection not cancelled")
			}
		})
	}
}

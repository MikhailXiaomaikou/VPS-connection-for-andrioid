//go:build linux && !android && with_gvisor

// SPDX-License-Identifier: GPL-3.0-only
package main

import (
	"bufio"
	"context"
	"crypto/tls"
	"encoding/binary"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"net/url"
	"syscall"
	"testing"
	"time"

	"github.com/metacubex/mihomo/adapter"
	"github.com/metacubex/mihomo/transport/socks5"
)

func TestProbeErrors(t *testing.T) {
	for code, err := range map[int]error{
		-1: &net.DNSError{IsTimeout: true},
		-2: &tls.CertificateVerificationError{Err: errors.New("certificate")},
		-3: syscall.ECONNRESET,
		-4: context.DeadlineExceeded,
		-5: &net.OpError{Op: "dial", Err: errors.New("other")},
		-7: &net.OpError{Op: "dial", Err: syscall.ECONNREFUSED},
		-8: syscall.ENETUNREACH,
		-6: io.EOF,
		0:  errors.New("unknown"),
	} {
		if got := failure(fmt.Errorf("wrapped: %w", err)); got != code {
			t.Errorf("%T: got %d, want %d", err, got, code)
		}
	}
}

func TestGitHubURLs(t *testing.T) {
	const release = "https://github.com/" + repository + "/releases/download/v1.4.27/VPSLink-arm64-v8a.apk"
	const tag = "https://raw.githubusercontent.com/" + repository + "/refs/tags/v1.4/dist/VPSLink-x86_64.apk"
	const alternate = "https://api.github.com/repos/" + repository + "/contents/dist/VPSLink-arm64-v8a.apk?ref=v1.4"
	for _, address := range []string{rawFeed, apiFeed, release, tag, alternate} {
		u, err := url.Parse(address)
		if err != nil || !githubURL(u) || updateLimit(address) == 0 {
			t.Errorf("valid URL rejected: %q", address)
		}
	}
	for _, address := range []string{release + "?redirect", rawFeed + ".old", "https://github.com/", "https://api.github.com/user", tag + "/../other", alternate + "&next=other"} {
		if updateLimit(address) != 0 {
			t.Errorf("unexpected update path %q", address)
		}
	}
	client := updateClient(nil)
	for _, address := range []string{"http://github.com", "https://evil.github.com/", "https://x@github.com", "https://github.com:8080/", "https://127.0.0.1/"} {
		u, _ := url.Parse(address)
		if client.CheckRedirect(&http.Request{URL: u}, nil) == nil {
			t.Errorf("unexpected redirect %q", address)
		}
	}
}

// The mock node terminates TLS locally. It must receive the original GitHub
// hostname, without a DNS lookup or a direct request to the public internet.
func TestUpdateViaNode(t *testing.T) {
	const reply = "5 1.4 tag\n"
	origin := httptest.NewTLSServer(nil)
	defer origin.Close()
	node, err := net.Listen("tcp4", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer node.Close()
	done := make(chan error, 1)
	go func() {
		c, err := node.Accept()
		if err != nil {
			done <- err
			return
		}
		defer c.Close()
		c.SetDeadline(time.Now().Add(5 * time.Second))
		host, cmd, _, err := socks5.ServerHandshake(c, nil)
		if err != nil || cmd != socks5.CmdConnect || host.String() != "api.github.com:443" {
			done <- fmt.Errorf("wrong destination %v %v", host, err)
			return
		}
		// Terminate TLS on the accepted stream. A second TCP relay can
		// reset during shutdown after the client has the complete reply.
		secure := tls.Server(c, origin.TLS.Clone())
		req, err := http.ReadRequest(bufio.NewReader(secure))
		if err != nil {
			done <- err
			return
		}
		defer req.Body.Close()
		if req.Method != http.MethodGet || "https://"+req.Host+req.URL.RequestURI() != apiFeed ||
			req.Header.Get("Accept") != "application/vnd.github.raw+json" {
			done <- fmt.Errorf("unexpected URL or representation: %v", req.URL)
			return
		}
		_, err = fmt.Fprintf(secure, "HTTP/1.1 200 OK\r\nContent-Length: %d\r\nConnection: close\r\n\r\n%s", len(reply), reply)
		done <- err
	}()
	proxy, err := adapter.ParseProxy(map[string]any{"name": "test", "type": "socks5", "server": "127.0.0.1", "port": node.Addr().(*net.TCPAddr).Port})
	if err != nil {
		t.Fatal(err)
	}
	defer proxy.Close()
	client := updateClient(proxy)
	// Trust only the test server's certificate in this test.
	tlsConfig := origin.Client().Transport.(*http.Transport).TLSClientConfig.Clone()
	tlsConfig.ServerName = "example.com"
	client.Transport.(*http.Transport).TLSClientConfig = tlsConfig
	a, b := socketPair(t, syscall.SOCK_STREAM)
	phone, core := controlConn(t, a), controlConn(t, b)
	go serveUpdate(t.Context(), core, client)
	if err := binary.Write(phone, binary.BigEndian, uint16(len(apiFeed))); err != nil {
		t.Fatal(err)
	}
	if _, err := io.WriteString(phone, apiFeed); err != nil {
		t.Fatal(err)
	}
	body, err := io.ReadAll(phone)
	if err != nil || string(body) != "\x01"+reply {
		t.Fatalf("expected verified response over private socket, got %q: %v", body, err)
	}
	if err := <-done; err != nil {
		t.Fatal(err)
	}
}

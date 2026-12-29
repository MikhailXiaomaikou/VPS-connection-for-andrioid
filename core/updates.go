// SPDX-License-Identifier: GPL-3.0-only
package main

import (
	"context"
	"encoding/binary"
	"errors"
	"io"
	"net"
	"net/http"
	"net/url"
	"regexp"
	"time"

	C "github.com/metacubex/mihomo/constant"
)

const repository = "MikhailXiaomaikou/VPS-connection-for-andrioid"
const rawFeed = "https://raw.githubusercontent.com/" + repository + "/main/updates.txt"
const apiFeed = "https://api.github.com/repos/" + repository + "/contents/updates.txt?ref=main"
const versionPattern = "v[0-9]{1,6}(\\.[0-9]{1,6}){1,2}"
const apkPattern = "/VPSLink-(arm64-v8a|x86_64)\\.apk$"

var releaseAPK = regexp.MustCompile("^https://github\\.com/" + repository + "/releases/download/" + versionPattern + apkPattern)
var taggedAPK = regexp.MustCompile("^https://raw\\.githubusercontent\\.com/" + repository + "/refs/tags/" + versionPattern + "/dist" + apkPattern)
var apiAPK = regexp.MustCompile("^https://api\\.github\\.com/repos/" + repository + "/contents/dist/VPSLink-(arm64-v8a|x86_64)\\.apk\\?ref=" + versionPattern + "$")

func updateLimit(address string) int64 {
	switch {
	case address == rawFeed || address == apiFeed:
		return 1024
	case taggedAPK.MatchString(address) || releaseAPK.MatchString(address) || apiAPK.MatchString(address):
		return 100 * 1024 * 1024
	}
	return 0
}

func githubURL(u *url.URL) bool {
	if u.Scheme != "https" || u.User != nil || (u.Port() != "" && u.Port() != "443") {
		return false
	}
	switch u.Hostname() {
	case "github.com", "api.github.com", "raw.githubusercontent.com",
		"release-assets.githubusercontent.com", "objects.githubusercontent.com":
		return true
	}
	return false
}

// Reuse the random, UID-checked control socket after VPN startup. No TCP
// listener, no general-purpose proxy, and no second copy of node credentials.
func acceptUpdates(ctx context.Context, server *net.UnixListener, updates chan<- *net.UnixConn) {
	for {
		c, err := server.AcceptUnix()
		if err != nil {
			return
		}
		if !sameUser(c) {
			c.Close()
			continue
		}
		select {
		case updates <- c:
		case <-ctx.Done():
			c.Close()
			return
		}
	}
}

func updateClient(proxy C.Proxy) *http.Client {
	return &http.Client{
		Timeout: 5 * time.Minute,
		CheckRedirect: func(req *http.Request, via []*http.Request) error {
			if len(via) > 3 || !githubURL(req.URL) {
				return errors.New("invalid redirect")
			}
			return nil
		},
		Transport: &http.Transport{
			DisableCompression:    true,
			DisableKeepAlives:     true,
			TLSHandshakeTimeout:   10 * time.Second,
			ResponseHeaderTimeout: 15 * time.Second,
			DialContext: func(ctx context.Context, network, address string) (net.Conn, error) {
				// Pass the original hostname through the existing node. Local
				// DNS for GitHub may be unavailable on the mobile network.
				var target C.Metadata
				if err := target.SetRemoteAddress(address); err != nil {
					return nil, err
				}
				attempt, cancel := context.WithTimeout(ctx, nodeTimeout(proxy, 10*time.Second))
				defer cancel()
				return proxy.DialContext(attempt, &target)
			},
		},
	}
}

func serveUpdate(ctx context.Context, c *net.UnixConn, client *http.Client) {
	defer c.Close()
	c.SetDeadline(time.Now().Add(5 * time.Second))
	var n uint16
	if binary.Read(c, binary.BigEndian, &n) != nil || n == 0 || n > 512 {
		return
	}
	buf := make([]byte, n)
	if _, err := io.ReadFull(c, buf); err != nil {
		return
	}
	address := string(buf)
	limit := updateLimit(address)
	if limit == 0 {
		return
	}
	c.SetDeadline(time.Now().Add(5 * time.Minute))
	defer client.CloseIdleConnections()
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, address, nil)
	if err != nil {
		return
	}
	req.Header.Set("User-Agent", "VPSLink-Android")
	if req.URL.Hostname() == "api.github.com" {
		req.Header.Set("Accept", "application/vnd.github.raw+json")
	}
	resp, err := client.Do(req)
	if err != nil {
		return
	}
	defer resp.Body.Close()
	if resp.StatusCode != http.StatusOK || resp.ContentLength > limit {
		return
	}
	// Only mark a successful HTTP response after TLS and status validation.
	// Java verifies the length, digest, version, package and signing identity.
	if _, err = c.Write([]byte{1}); err == nil {
		_, _ = io.Copy(c, io.LimitReader(resp.Body, limit+1))
	}
}

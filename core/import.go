// SPDX-License-Identifier: GPL-3.0-only
package main

import (
	"bytes"
	"encoding/json"
	"errors"
	"io"
	"strings"

	"github.com/metacubex/mihomo/common/convert"
)

const maxImport = 2 << 20

var invalidLinks = errors.New("invalid node links")

// Convert only share links. This mode never starts the VPN or fetches URLs.
// The caller rechecks all resulting nodes with the same policy as YAML imports.
func importLinks(r io.Reader, w io.Writer) error {
	raw, err := io.ReadAll(io.LimitReader(r, maxImport+1))
	if err != nil || len(raw) > maxImport {
		return invalidLinks
	}
	if !bytes.Contains(raw, []byte("://")) {
		raw, err = convert.TryDecodeBase64(strings.NewReplacer("\n", "", "\r", "").Replace(string(raw)))
		if err != nil {
			return invalidLinks
		}
	}

	var links bytes.Buffer
	count := 0
	for len(raw) > 0 {
		var line []byte
		line, raw, _ = bytes.Cut(raw, []byte("\n"))
		line = bytes.TrimSpace(line)
		scheme, _, ok := bytes.Cut(line, []byte("://"))
		if !ok || len(scheme) > 12 {
			continue
		}
		switch strings.ToLower(string(scheme)) {
		case "vless", "vmess", "trojan", "ss", "ssr", "hysteria", "hysteria2", "hy2", "tuic", "anytls":
		default:
			continue
		}
		count++
		if count > 1000 || len(line) > 65536 {
			return invalidLinks
		}
		links.Write(line)
		links.WriteByte('\n')
	}
	if count == 0 {
		return invalidLinks
	}
	nodes, err := convert.ConvertsV2Ray(links.Bytes())
	if err != nil {
		return invalidLinks
	}
	for _, node := range nodes {
		if node["name"] == "" {
			node["name"] = node["server"]
		}
	}
	result, err := json.Marshal(map[string]any{"proxies": nodes})
	if err != nil || len(result) > maxImport {
		return invalidLinks
	}
	_, err = w.Write(result)
	return err
}

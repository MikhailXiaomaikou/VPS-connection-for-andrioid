// SPDX-License-Identifier: GPL-3.0-only
package main

import (
	"testing"

	C "github.com/metacubex/mihomo/constant"
)

func TestNodeConfiguration(t *testing.T) {
	defer C.SetHomeDir(C.Path.HomeDir())
	C.SetHomeDir(t.TempDir())
	cases := map[string]string{
		"hysteria2": `"password":"only-a-test","sni":"example.org"`,
		"ss":        `"cipher":"aes-128-gcm","password":"only-a-test"`,
		"trojan":    `"password":"only-a-test","sni":"example.org"`,
		"vless":     `"uuid":"16dc0011-0000-4000-8000-000000000000","network":"ws","tls":true,"ws-opts":{"path":"/ws"}`,
		"vmess":     `"uuid":"16dc0011-0000-4000-8000-000000000000","alterId":0,"cipher":"auto","tls":true`,
	}
	for typ, opts := range cases {
		t.Run(typ, func(t *testing.T) {
			data := `{"name":"DIRECT","server":"example.org","port":443,"type":"` + typ + `",` + opts + `}`
			cfg, err := configuration([]byte(data), 42)
			if err != nil {
				t.Fatal(err)
			}
			if cfg.Proxies["EXIT"] == nil || len(cfg.Rules) != 1 || cfg.Rules[0].Adapter() != "EXIT" {
				t.Fatal("expected one rule routing to the selected node")
			}
			if !cfg.General.Tun.Enable || cfg.General.Tun.FileDescriptor != 42 || cfg.General.Tun.AutoRoute || cfg.General.Tun.AutoDetectInterface || cfg.General.AllowLan || cfg.General.IPv6 || cfg.General.MixedPort != 0 || cfg.Controller.ExternalController != "" {
				t.Fatal("unexpected routing or listener configuration")
			}
		})
	}
}

func TestHandshakeSetup(t *testing.T) {
	for data, expected := range map[string]any{
		`{"type":"hysteria2"}`:                       15,
		`{"type":"hysteria2","handshake-timeout":4}`: float64(4),
		`{"type":"hysteria2","handshake-timeout":0}`: float64(0),
		`{"type":"ss"}`:                              nil,
	} {
		node, err := nodeOptions([]byte(data))
		if err != nil || node["name"] != "EXIT" || node["handshake-timeout"] != expected {
			t.Fatalf("unexpected setup for %s", data)
		}
	}
}

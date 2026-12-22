//go:build android && cgo

package main

import "testing"

func TestReadProfileRejectsInboundAndProviders(t *testing.T) {
	_, code := readProfile("/data/user/0/com.aharou.agent/no_backup/mihomo", []byte(`
proxies:
  - name: node
    type: http
    server: example.com
    port: 443
proxy-providers:
  remote:
    url: https://example.com/list
`))
	if code != "UNSUPPORTED_CONFIG" {
		t.Fatalf("unexpected code: %s", code)
	}
}

func TestReadProfileRejectsUnsupportedRuleWithoutNetwork(t *testing.T) {
	_, code := readProfile("/data/user/0/com.aharou.agent/no_backup/mihomo", []byte(`
proxies:
  - name: node
    type: http
    server: example.com
    port: 443
rules:
  - RULE-SET,remote,node
`))
	if code != "RULE_INVALID" {
		t.Fatalf("unexpected code: %s", code)
	}
}

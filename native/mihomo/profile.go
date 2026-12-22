package main

import (
	"path/filepath"
	"strings"

	"github.com/metacubex/mihomo/common/yaml"
	"github.com/metacubex/mihomo/config"
	"github.com/metacubex/mihomo/log"
	"github.com/metacubex/mihomo/rules"
	RC "github.com/metacubex/mihomo/rules/common"
	"github.com/metacubex/mihomo/tunnel"
)

func readProfile(home string, data []byte) (*config.RawConfig, string) {
	if !filepath.IsAbs(home) || len(data) == 0 {
		return nil, "INPUT_INVALID"
	}
	var input struct {
		Mode          tunnel.TunnelMode          `yaml:"mode"`
		Nodes         []map[string]any          `yaml:"proxies"`
		Groups        []map[string]any          `yaml:"proxy-groups"`
		Rules         []string                  `yaml:"rules"`
		ProxyProvider map[string]map[string]any `yaml:"proxy-providers"`
		RuleProvider  map[string]map[string]any `yaml:"rule-providers"`
		Listeners     []map[string]any          `yaml:"listeners"`
		NTP           struct { Enable bool `yaml:"enable"` } `yaml:"ntp"`
		DNS           struct {
			IPv6    *bool    `yaml:"ipv6"`
			Default []string `yaml:"default-nameserver"`
			Main    []string `yaml:"nameserver"`
			Proxy   []string `yaml:"proxy-server-nameserver"`
		} `yaml:"dns"`
	}
	input.Mode = tunnel.Rule
	if yaml.Unmarshal(data, &input) != nil || len(input.Nodes) == 0 {
		return nil, "YAML_INVALID"
	}
	if len(input.ProxyProvider) != 0 || len(input.RuleProvider) != 0 || len(input.Listeners) != 0 || input.NTP.Enable {
		return nil, "UNSUPPORTED_CONFIG"
	}
	names := map[string]bool{"GLOBAL": true, "DIRECT": true, "REJECT": true, "REJECT-DROP": true, "PASS": true, "PASS-RULE": true, "COMPATIBLE": true}
	cleanNodes := make([]map[string]any, 0, len(input.Nodes))
	for _, node := range input.Nodes {
		name, _ := node["name"].(string)
		server, _ := node["server"].(string)
		port, _ := node["port"].(int)
		if name == "" || names[name] || server == "" || port < 1 || port > 65535 {
			return nil, "NODE_INVALID"
		}
		switch node["type"] {
		case "anytls", "ss", "trojan", "http", "socks5", "vmess", "vless", "hysteria2":
		default:
			return nil, "NODE_INVALID"
		}
		clean := map[string]any{"name": name, "type": node["type"], "server": server, "port": port}
		for _, key := range []string{"password", "username", "sni", "servername", "client-fingerprint", "fingerprint", "uuid", "cipher", "flow", "ip-version", "packet-encoding", "obfs", "obfs-password", "network", "alpn", "udp", "tls", "skip-cert-verify", "tfo", "mptcp", "xudp", "alterId", "idle-session-check-interval", "idle-session-timeout", "min-idle-session"} {
			if value, ok := node[key]; ok {
				clean[key] = value
			}
		}
		cleanNodes = append(cleanNodes, clean)
		names[name] = true
	}
	cleanGroups := make([]map[string]any, 0, len(input.Groups))
	for _, group := range input.Groups {
		name, _ := group["name"].(string)
		if name == "" || names[name] {
			return nil, "GROUP_INVALID"
		}
		switch group["type"] {
		case "select", "url-test", "fallback":
		default:
			return nil, "GROUP_INVALID"
		}
		names[name] = true
	}
	for _, group := range input.Groups {
		members, _ := group["proxies"].([]any)
		if len(members) == 0 {
			return nil, "GROUP_INVALID"
		}
		clean := map[string]any{"name": group["name"], "type": group["type"], "proxies": members}
		for _, key := range []string{"url", "interval", "timeout", "tolerance", "lazy", "expected-status"} {
			if value, ok := group[key]; ok {
				clean[key] = value
			}
		}
		for _, member := range members {
			name, _ := member.(string)
			if !names[name] {
				return nil, "GROUP_INVALID"
			}
		}
		cleanGroups = append(cleanGroups, clean)
	}
	for _, line := range input.Rules {
		kind, payload, target, params := RC.ParseRulePayload(line, true)
		if !names[target] {
			return nil, "RULE_INVALID"
		}
		switch kind {
		case "GEOIP":
			country := strings.ToLower(strings.TrimSpace(payload))
			if len(country) != 2 && country != "lan" && country != "private" {
				return nil, "RULE_INVALID"
			}
		case "MATCH", "DOMAIN", "DOMAIN-KEYWORD", "DOMAIN-SUFFIX", "DOMAIN-REGEX", "DOMAIN-WILDCARD", "IP-CIDR", "IP-CIDR6", "SRC-IP-CIDR", "DST-PORT", "SRC-PORT", "PROCESS-NAME", "PROCESS-NAME-REGEX", "NETWORK":
			if _, err := rules.ParseRule(kind, payload, target, params, nil); err != nil {
				return nil, "RULE_INVALID"
			}
		default:
			return nil, "RULE_INVALID"
		}
	}
	raw := config.DefaultRawConfig()
	raw.Mode, raw.Proxy, raw.ProxyGroup, raw.Rule = input.Mode, cleanNodes, cleanGroups, input.Rules
	raw.Profile = config.RawProfile{}
	raw.GeoXUrl = config.RawGeoXUrl{}
	raw.GeodataMode = false
	raw.LogLevel = log.SILENT
	raw.AllowLan, raw.BindAddress = false, "127.0.0.1"
	raw.Tun = config.RawTun{}
	raw.DNS.Enable, raw.DNS.IPv6 = true, input.DNS.IPv6 == nil || *input.DNS.IPv6
	raw.DNS.UseHosts, raw.DNS.UseSystemHosts = false, false
	raw.DNS.FallbackFilter = config.RawFallbackFilter{}
	if len(input.DNS.Default) > 0 {
		raw.DNS.DefaultNameserver = input.DNS.Default
	}
	if len(input.DNS.Main) > 0 {
		raw.DNS.NameServer = input.DNS.Main
	}
	raw.DNS.ProxyServerNameserver = input.DNS.Proxy
	return raw, ""
}

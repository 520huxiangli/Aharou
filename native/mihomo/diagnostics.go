//go:build android && cgo

package main

import (
	"context"
	"io"
	"net"
	"net/http"
	"strings"
	"time"

	"github.com/metacubex/mihomo/adapter/outboundgroup"
	"github.com/metacubex/mihomo/component/resolver"
	C "github.com/metacubex/mihomo/constant"
	"github.com/metacubex/mihomo/tunnel"
)

// 与延迟探测共用关闭屏障，断开时先取消，再释放内核资源。
func sampleNode(node string) int {
	core.Lock()
	if core.tun == nil {
		core.Unlock()
		return -1
	}
	proxy := tunnel.Proxies()[node]
	if proxy == nil {
		core.Unlock()
		return -1
	}
	if _, group := proxy.Adapter().(outboundgroup.ProxyGroup); group {
		core.Unlock()
		return -1
	}
	ctx, cancel := context.WithTimeout(core.ctx, 15*time.Second)
	core.delay.Add(1)
	core.Unlock()
	defer core.delay.Done()
	defer cancel()
	const size = 500000
	// 独立拨号，不临时修改 GLOBAL 或规则组。只允许固定 HTTPS 目标，不跟随重定向。
	transport := &http.Transport{
		DisableCompression: true,
		DisableKeepAlives:  true,
		DialContext: func(ctx context.Context, _, addr string) (net.Conn, error) {
			meta := &C.Metadata{NetWork: C.TCP}
			if err := meta.SetRemoteAddress(addr); err != nil {
				return nil, err
			}
			return proxy.DialContext(ctx, meta)
		},
	}
	defer transport.CloseIdleConnections()
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, "https://speed.cloudflare.com/__down?bytes=500000", nil)
	if err != nil {
		return -1
	}
	req.Header.Set("Accept-Encoding", "identity")
	start := time.Now()
	resp, err := transport.RoundTrip(req)
	if err != nil {
		return -1
	}
	defer resp.Body.Close()
	if resp.StatusCode != http.StatusOK || strings.Contains(strings.ToLower(resp.Header.Get("Content-Type")), "text/html") {
		return -1
	}
	n, err := io.Copy(io.Discard, io.LimitReader(resp.Body, size+1))
	elapsed := time.Since(start).Seconds()
	if err != nil || n != size || elapsed <= 0 || ctx.Err() != nil {
		return -1
	}
	if rate := float64(n) / elapsed; rate < 2147483647 {
		return int(rate)
	}
	return 2147483647
}

func diagnosticDNS(video bool) string {
	core.Lock()
	if core.tun == nil || resolver.DefaultResolver == nil {
		core.Unlock()
		return ""
	}
	ctx, cancel := context.WithTimeout(core.ctx, 5*time.Second)
	core.delay.Add(1)
	core.Unlock()
	defer core.delay.Done()
	defer cancel()
	host := "www.google.com"
	if video {
		host = "www.youtube.com"
	}
	ips, err := resolver.LookupIP(ctx, host)
	if err != nil {
		return ""
	}
	var out []string
	for _, ip := range ips {
		if ip.IsValid() {
			out = append(out, ip.Unmap().String())
		}
	}
	return strings.Join(out, ",")
}

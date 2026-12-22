//go:build android && cgo

package main

import (
	"context"
	"encoding/json"
	"io"
	"net/netip"
	"path/filepath"
	"sync"
	"syscall"
	"time"

	"github.com/metacubex/mihomo/adapter/outboundgroup"
	"github.com/metacubex/mihomo/component/mmdb"
	"github.com/metacubex/mihomo/component/resolver"
	"github.com/metacubex/mihomo/config"
	C "github.com/metacubex/mihomo/constant"
	"github.com/metacubex/mihomo/constant/features"
	"github.com/metacubex/mihomo/hub/executor"
	LC "github.com/metacubex/mihomo/listener/config"
	"github.com/metacubex/mihomo/listener/sing_tun"
	"github.com/metacubex/mihomo/tunnel"
	"github.com/metacubex/mihomo/tunnel/statistic"
)

var core struct {
	sync.Mutex
	ctx    context.Context
	cancel context.CancelFunc
	tun    *sing_tun.Listener
	delay  sync.WaitGroup
}

func protectSocket(conn syscall.RawConn, protect func(int) bool) error {
	ok := false
	if err := conn.Control(func(fd uintptr) { ok = protect(int(fd)) }); err != nil {
		return err
	}
	if !ok {
		return syscall.EPERM
	}
	return nil
}

func tunConfig(fd int) LC.Tun {
	return LC.Tun{
		Enable:               true,
		Stack:                C.TunGvisor,
		FileDescriptor:       fd,
		MTU:                  1500,
		Inet4Address:         []netip.Prefix{netip.MustParsePrefix("172.19.0.1/30")},
		Inet6Address:         []netip.Prefix{netip.MustParsePrefix("fdfe:dcba:9876::1/126")},
		DNSMode:              "hijack",
		DNSHijack:            []string{"any:53"},
		ProcessorsPerChannel: 1,
	}
}

func startCore(home string, data []byte, fd int) string {
	if fd < 0 || !features.WithGVisor || !features.CMFA {
		return "TUN_INVALID"
	}
	raw, code := readProfile(home, data)
	if code != "" {
		return code
	}
	core.Lock()
	defer core.Unlock()
	if core.tun != nil {
		return "ALREADY_RUNNING"
	}
	C.SetHomeDir(home)
	path := filepath.Join(home, "geoip.metadb")
	if C.Path.MMDB() != path || !mmdb.Verify(path) {
		return "GEOIP_INVALID"
	}
	cfg, err := config.ParseRawConfig(raw)
	if err != nil {
		return "CONFIG_INVALID"
	}
	core.ctx, core.cancel = context.WithCancel(context.Background())
	started := false
	defer func() {
		if !started {
			shutdownLocked()
		}
	}()
	// 内置 ReCreateTun 吞掉错误且缓存上次 fd；直接持有监听器才能区分同号 fd 重连和启动失败。
	cfg.General.Tun = LC.Tun{}
	executor.ApplyConfig(cfg, true)
	owned, err := syscall.Dup(fd)
	if err != nil {
		return "TUN_DUP_FAILED"
	}
	if owned == 0 || syscall.SetNonblock(owned, true) != nil {
		_ = syscall.Close(owned)
		return "TUN_SETUP_FAILED"
	}
	syscall.CloseOnExec(owned)
	// 固定配置、cmfa 下没有系统路由和包管理器初始化；sing-tun 接管副本，堆栈启动失败也会关闭它。
	core.tun, err = sing_tun.New(tunConfig(owned), tunnel.Tunnel)
	if err != nil || core.tun == nil || !core.tun.Config().Enable || core.tun.Config().FileDescriptor != owned {
		return "TUN_START_FAILED"
	}
	started = true
	return ""
}

func stopCore() {
	core.Lock()
	defer core.Unlock()
	if core.cancel != nil {
		shutdownLocked()
	}
}

func shutdownLocked() {
	core.cancel()
	core.cancel, core.ctx = nil, nil
	tunnel.OnSuspend()
	if l := core.tun; l != nil {
		core.tun = nil
		_ = l.Close()
	}
	core.delay.Wait()
	proxies, providers := tunnel.UpdateProxies(nil, nil)
	tunnel.UpdateRules(nil, nil, nil)
	for _, item := range providers {
		if closer, ok := item.(io.Closer); ok {
			_ = closer.Close()
		}
	}
	statistic.DefaultManager.Range(func(conn statistic.Tracker) bool {
		_ = conn.Close()
		return true
	})
	for _, proxy := range proxies {
		_ = proxy.Close()
	}
	resolver.ResetConnection()
	executor.Shutdown()
}

func selectNode(group, node string) bool {
	core.Lock()
	defer core.Unlock()
	if core.tun == nil {
		return false
	}
	proxy := tunnel.Proxies()[group]
	if proxy == nil {
		return false
	}
	choice, ok := proxy.Adapter().(outboundgroup.SelectAble)
	return ok && choice.Set(node) == nil
}

func delayNode(node string) int {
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
	ctx, cancel := context.WithTimeout(core.ctx, 10*time.Second)
	core.delay.Add(1)
	core.Unlock()
	defer core.delay.Done()
	defer cancel()
	delay, err := proxy.URLTest(ctx, C.DefaultTestURL, nil)
	if err != nil || ctx.Err() != nil {
		return -1
	}
	return int(delay)
}

func selectedNodes() string {
	core.Lock()
	defer core.Unlock()
	selected := map[string]string{}
	if core.tun != nil {
		for name, proxy := range tunnel.Proxies() {
			if group, ok := proxy.Adapter().(outboundgroup.ProxyGroup); ok {
				selected[name] = group.Now()
			}
		}
	}
	value, _ := json.Marshal(selected)
	return string(value)
}

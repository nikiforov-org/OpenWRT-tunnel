package main

import (
	"bytes"
	"context"
	"fmt"
	"os"
	"path/filepath"
	"runtime/debug"
	"strconv"
	"sync"

	"github.com/xtls/xray-core/core"
	"github.com/xtls/xray-core/features/inbound"
	"github.com/xtls/xray-core/infra/conf"
	"github.com/xtls/xray-core/infra/conf/serial"
	"github.com/xtls/xray-core/proxy"
)

// the tag of the TUN inbound in the app's configuration
const tunTag = "tun"

var (
	mu      sync.Mutex
	running *core.Instance
	crash   *os.File
)

func current() *core.Instance {
	mu.Lock()
	defer mu.Unlock()
	return running
}

// start replaces the running instance by one of config (xray's JSON configuration) whose TUN inbound reads the
// descriptor fd; dir is the app's own directory (the output of a crash of this library goes to crash.txt there).
// The TUN inbound is added last, once the rest of the instance runs: its handler reads the descriptor from the
// moment it is built. "" or the error.
func start(config []byte, fd int, dir string) (result string) {
	mu.Lock()
	defer mu.Unlock()
	defer func() {
		if r := recover(); r != nil {
			result = fmt.Sprint(r)
		}
	}()
	if crash == nil && dir != "" {
		if f, err := os.OpenFile(filepath.Join(dir, "crash.txt"), os.O_CREATE|os.O_WRONLY|os.O_APPEND, 0o600); err == nil {
			if debug.SetCrashOutput(f, debug.CrashOptions{}) == nil {
				crash = f
			} else {
				f.Close()
			}
		}
	}
	stopLocked()
	// Go's own list of root certificates on Android is /system/etc/security/cacerts; since Android 14 the
	// updatable one is the Conscrypt module's
	os.Setenv("SSL_CERT_DIR", "/apex/com.android.conscrypt/cacerts:/system/etc/security/cacerts")
	c, err := serial.DecodeJSONConfig(bytes.NewReader(config))
	if err != nil {
		return err.Error()
	}
	var tun *conf.InboundDetourConfig
	rest := make([]conf.InboundDetourConfig, 0, len(c.InboundConfigs))
	for i := range c.InboundConfigs {
		if c.InboundConfigs[i].Tag == tunTag {
			t := c.InboundConfigs[i]
			tun = &t
		} else {
			rest = append(rest, c.InboundConfigs[i])
		}
	}
	c.InboundConfigs = rest
	pb, err := c.Build()
	if err != nil {
		return err.Error()
	}
	var tunConfig *core.InboundHandlerConfig
	if tun != nil {
		if tunConfig, err = tun.Build(); err != nil {
			return err.Error()
		}
	}
	inst, err := core.New(pb)
	if err != nil {
		return err.Error()
	}
	if err := inst.Start(); err != nil {
		inst.Close()
		return err.Error()
	}
	if tunConfig != nil {
		// proxy/tun takes the descriptor of VpnService from this variable on Android
		os.Setenv("XRAY_TUN_FD", strconv.Itoa(fd))
		raw, err := core.CreateObject(inst, tunConfig)
		if err != nil {
			inst.Close()
			return err.Error()
		}
		h, ok := raw.(inbound.Handler)
		if !ok {
			closeInbound(raw)
			inst.Close()
			return "the TUN inbound is not an inbound handler"
		}
		if err := inst.GetFeature(inbound.ManagerType()).(inbound.Manager).AddHandler(context.Background(), h); err != nil {
			closeInbound(h)
			inst.Close()
			return err.Error()
		}
	}
	running = inst
	return ""
}

// closeInbound stops the proxy of an inbound handler that has a Close (the TUN inbound's gVisor stack: the
// instance's Close does not reach it)
func closeInbound(h interface{}) {
	if g, ok := h.(interface{ GetInbound() proxy.Inbound }); ok {
		if c, ok := g.GetInbound().(interface{ Close() error }); ok {
			c.Close()
		}
	}
}

func stop() {
	mu.Lock()
	defer mu.Unlock()
	stopLocked()
}

// stopLocked closes the running instance; the TUN descriptor is not read any more when it returns
func stopLocked() {
	if running == nil {
		return
	}
	if m, ok := running.GetFeature(inbound.ManagerType()).(inbound.Manager); ok {
		if h, err := m.GetHandler(context.Background(), tunTag); err == nil {
			closeInbound(h)
		}
	}
	running.Close()
	running = nil
}

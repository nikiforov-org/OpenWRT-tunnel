// Package control answers the requests of the control protocol for a running xray instance: the active link of a
// client is the override of a balancer. luci-app-xtunnel's scripts send them to the control socket of xray run
// (src/xray/control.go), the Android app XTunnel (xtunnel-android) through its JNI calls.
//   bo BALANCER [TARGET]   the override target of the balancer (none without TARGET): "ok" or "error …"
//   bi BALANCER            "override TARGET" (empty without one) and "select TAG" per target of its selector
//   test FILE [ASSETDIR]   what "xray run -test" checks (the file loaded and an instance built, not started),
//                          inside the running process: "ok" or "error …"; ASSETDIR for ext: rules
//   version                "Xray VERSION"
// and the requests registered with Register (x25519 of xray run, measure and fetch of the app).
package control

import (
	"fmt"
	"os"
	"strings"
	"sync"

	"github.com/xtls/xray-core/common/cmdarg"
	"github.com/xtls/xray-core/core"
	"github.com/xtls/xray-core/features/routing"
)

// Request is a further request: Run gets the request split into words and the running instance (nil while none
// runs) and returns the answer, one line or more, each ending with a newline.
type Request struct {
	Name  string
	Usage string
	Run   func(f []string, inst *core.Instance) string
}

var extra []Request

// Register adds a request (from an init function)
func Register(r Request) {
	extra = append(extra, r)
}

// Usage is the answer to a request that is not known (or malformed)
func Usage() string {
	u := []string{"bo BALANCER [TARGET]", "bi BALANCER", "test FILE [ASSETDIR]"}
	for _, r := range extra {
		u = append(u, r.Usage)
	}
	return fmt.Sprintln("error usage: " + strings.Join(append(u, "version"), " | "))
}

// Answer answers one request for the running instance inst
func Answer(line string, inst *core.Instance) string {
	f := strings.Fields(line)
	var router interface{}
	if inst != nil {
		router = inst.GetFeature(routing.RouterType())
	}
	bo, canOverride := router.(routing.BalancerOverrider)
	switch {
	case len(f) >= 2 && len(f) <= 3 && f[0] == "bo" && canOverride:
		target := ""
		if len(f) == 3 {
			target = f[2]
		}
		if err := bo.SetOverrideTarget(f[1], target); err != nil {
			return fmt.Sprintln("error", err)
		}
		return fmt.Sprintln("ok")
	case len(f) == 2 && f[0] == "bi" && canOverride:
		target, err := bo.GetOverrideTarget(f[1])
		if err != nil {
			return fmt.Sprintln("error", err)
		}
		out := fmt.Sprintln("override", target)
		if pt, ok := router.(routing.BalancerPrincipleTarget); ok {
			if tags, err := pt.GetPrincipleTarget(f[1]); err == nil {
				for _, t := range tags {
					out += fmt.Sprintln("select", t)
				}
			}
		}
		return out
	case len(f) >= 2 && len(f) <= 3 && f[0] == "test":
		asset := ""
		if len(f) == 3 {
			asset = f[2]
		}
		if err := testConfig(f[1], asset); err != nil {
			return fmt.Sprintln("error", err)
		}
		return fmt.Sprintln("ok")
	case len(f) == 1 && f[0] == "version":
		return fmt.Sprintln("Xray", core.Version())
	}
	if len(f) > 0 {
		for _, r := range extra {
			if r.Name == f[0] {
				return r.Run(f, inst)
			}
		}
	}
	return Usage()
}

var testLock sync.Mutex

// testConfig loads FILE and builds an instance of it without starting it, as "xray run -test" does. The log
// and reverse sections are left out of the instance: the log app replaces the process's log handler when it
// is built, the reverse portals start a cleanup task that their Close does not stop; both were checked when
// the file was loaded.
func testConfig(file, asset string) (err error) {
	testLock.Lock()
	defer testLock.Unlock()
	defer func() {
		if r := recover(); r != nil {
			err = fmt.Errorf("%v", r)
		}
	}()
	if asset != "" {
		old, had := os.LookupEnv("XRAY_LOCATION_ASSET")
		os.Setenv("XRAY_LOCATION_ASSET", asset)
		defer func() {
			if had {
				os.Setenv("XRAY_LOCATION_ASSET", old)
			} else {
				os.Unsetenv("XRAY_LOCATION_ASSET")
			}
		}()
	}
	config, err := core.LoadConfig("json", cmdarg.Arg{file})
	if err != nil {
		return err
	}
	apps := config.App[:0]
	for _, a := range config.App {
		if strings.HasSuffix(a.Type, ".log.Config") || strings.HasSuffix(a.Type, ".reverse.Config") {
			continue
		}
		apps = append(apps, a)
	}
	config.App = apps
	instance, err := core.New(config)
	if err != nil {
		return err
	}
	return instance.Close()
}

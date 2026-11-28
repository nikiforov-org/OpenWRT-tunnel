package main

// The requests of the app through one outbound of the running instance, inside the process (no local port):
//   measure TAG URL BYTES TIMEOUT [head]   a download of at most BYTES from URL within TIMEOUT seconds, the server's
//                                          certificate not checked, as the router's client measures a link with curl -k
//                                          through its tap; "head": a HEAD request (the minute check). The answer is
//                                          one line as curl's -w '%{http_code} %{size_download} %{time_total}
//                                          %{time_starttransfer} %{speed_download} %{errormsg}' prints it
//   fetch TAG URL FILE                     URL (certificate checked) into FILE, at most 32 MB: "ok BYTES" or "error …"

import (
	"context"
	"crypto/tls"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/http/httptrace"
	"net/url"
	"os"
	"strconv"
	"strings"
	"time"

	xnet "github.com/xtls/xray-core/common/net"
	"github.com/xtls/xray-core/common/session"
	"github.com/xtls/xray-core/core"
	"xtunnel.local/xtunnelcore/control"
)

const fetchMax = 32 << 20

func init() {
	control.Register(control.Request{Name: "measure", Usage: "measure TAG URL BYTES TIMEOUT [head]", Run: measure})
	control.Register(control.Request{Name: "fetch", Usage: "fetch TAG URL FILE", Run: fetch})
}

// client: HTTP through the outbound tag only, a new connection per request
func client(inst *core.Instance, tag string, timeout time.Duration, insecure bool) *http.Client {
	return &http.Client{
		Timeout: timeout,
		Transport: &http.Transport{
			DialContext: func(ctx context.Context, network, addr string) (net.Conn, error) {
				dest, err := xnet.ParseDestination("tcp:" + addr)
				if err != nil {
					return nil, err
				}
				return core.Dial(session.SetForcedOutboundTagToContext(ctx, tag), inst, dest)
			},
			TLSClientConfig:   &tls.Config{InsecureSkipVerify: insecure},
			DisableKeepAlives: true,
		},
	}
}

func measure(f []string, inst *core.Instance) string {
	if len(f) < 5 || len(f) > 6 || (len(f) == 6 && f[5] != "head") {
		return control.Usage()
	}
	max, err1 := strconv.ParseInt(f[3], 10, 64)
	secs, err2 := strconv.Atoi(f[4])
	if err1 != nil || err2 != nil || max < 0 || secs < 1 {
		return control.Usage()
	}
	line := func(code int, n int64, total, first time.Duration, msg string) string {
		speed := int64(0)
		if total > 0 {
			speed = int64(float64(n) / total.Seconds())
		}
		return fmt.Sprintf("%d %d %.6f %.6f %d %s\n", code, n, total.Seconds(), first.Seconds(), speed, strings.Join(strings.Fields(msg), " "))
	}
	if inst == nil {
		return line(0, 0, 0, 0, "xray is not running")
	}
	method := http.MethodGet
	if len(f) == 6 {
		method = http.MethodHead
	}
	start := time.Now()
	var first time.Duration
	ctx := httptrace.WithClientTrace(context.Background(), &httptrace.ClientTrace{
		GotFirstResponseByte: func() { first = time.Since(start) },
	})
	req, err := http.NewRequestWithContext(ctx, method, f[2], nil)
	if err != nil {
		return line(0, 0, 0, 0, err.Error())
	}
	resp, err := client(inst, f[1], time.Duration(secs)*time.Second, true).Do(req)
	if err != nil {
		return line(0, 0, time.Since(start), first, reason(err, secs))
	}
	defer resp.Body.Close()
	n, err := io.Copy(io.Discard, io.LimitReader(resp.Body, max))
	msg := ""
	if err != nil {
		msg = reason(err, secs)
	}
	return line(resp.StatusCode, n, time.Since(start), first, msg)
}

// the reason of a failed request without its URL; a timeout as such
func reason(err error, secs int) string {
	var ue *url.Error
	if errors.As(err, &ue) {
		err = ue.Err
	}
	if ne, ok := err.(net.Error); ok && ne.Timeout() {
		return fmt.Sprintf("no answer within %d s", secs)
	}
	if errors.Is(err, context.DeadlineExceeded) {
		return fmt.Sprintf("no answer within %d s", secs)
	}
	return err.Error()
}

func fetch(f []string, inst *core.Instance) string {
	if len(f) != 4 {
		return control.Usage()
	}
	if inst == nil {
		return fmt.Sprintln("error xray is not running")
	}
	resp, err := client(inst, f[1], 90*time.Second, false).Get(f[2])
	if err != nil {
		return fmt.Sprintln("error", err)
	}
	defer resp.Body.Close()
	if resp.StatusCode != http.StatusOK {
		return fmt.Sprintln("error HTTP", resp.StatusCode)
	}
	tmp := f[3] + ".part"
	out, err := os.OpenFile(tmp, os.O_CREATE|os.O_WRONLY|os.O_TRUNC, 0o600)
	if err != nil {
		return fmt.Sprintln("error", err)
	}
	n, err := io.Copy(out, io.LimitReader(resp.Body, fetchMax+1))
	if cerr := out.Close(); err == nil {
		err = cerr
	}
	if err == nil && n > fetchMax {
		err = fmt.Errorf("larger than %d bytes", fetchMax)
	}
	if err == nil {
		err = os.Rename(tmp, f[3])
	}
	if err != nil {
		os.Remove(tmp)
		return fmt.Sprintln("error", err)
	}
	return fmt.Sprintln("ok", n)
}

package xray

// The control socket of luci-app-xtunnel's client, in place of xray's gRPC API (not built in): xray run listens on
// the path in XTUNNEL_CONTROL (a Unix socket, root only) when it is set; "xray control" asks it. The requests are
// those of the package control (bo, bi, test, version) and
//   x25519 [PRIVATE]       an X25519 key pair as "xray x25519 [-i PRIVATE]" prints it
// so that the scripts never start a second xray process while one runs.

import (
	"bufio"
	"encoding/base64"
	"fmt"
	"net"
	"os"
	"strings"
	"time"

	"github.com/xtls/xray-core/core"
	"github.com/xtls/xray-core/main/commands/base"
	"xtunnel.local/xtunnelcore/control"
)

const controlDefault = "/tmp/xtunnel-xray/control.sock"

func controlPath() string {
	if p := os.Getenv("XTUNNEL_CONTROL"); p != "" {
		return p
	}
	return controlDefault
}

func init() {
	control.Register(control.Request{Name: "x25519", Usage: "x25519 [PRIVATE]", Run: func(f []string, inst *core.Instance) string {
		if len(f) > 2 {
			return control.Usage()
		}
		var raw []byte
		if len(f) == 2 {
			var err error
			if raw, err = base64.RawURLEncoding.DecodeString(f[1]); err != nil || len(raw) != 32 {
				return fmt.Sprintln("error Invalid length of X25519 private key.")
			}
		}
		priv, pub, _, err := genCurve25519(raw)
		if err != nil {
			return fmt.Sprintln("error", err)
		}
		return fmt.Sprintf("PrivateKey: %s\nPassword (PublicKey): %s\n", base64.RawURLEncoding.EncodeToString(priv), base64.RawURLEncoding.EncodeToString(pub))
	}})
}

// listenControl starts the control socket of a running instance (xray run, after Start)
func listenControl(server core.Server) {
	path := os.Getenv("XTUNNEL_CONTROL")
	inst, ok := server.(*core.Instance)
	if path == "" || !ok {
		return
	}
	os.Remove(path)
	l, err := net.Listen("unix", path)
	if err != nil {
		fmt.Fprintln(os.Stderr, "control socket:", err)
		return
	}
	os.Chmod(path, 0o600)
	go func() {
		for {
			c, err := l.Accept()
			if err != nil {
				return
			}
			go answerControl(c, inst)
		}
	}()
}

// one request per connection: 5 s to send it, the answer within 120 s (a test builds an instance)
func answerControl(c net.Conn, inst *core.Instance) {
	defer c.Close()
	c.SetDeadline(time.Now().Add(5 * time.Second))
	line, _ := bufio.NewReader(c).ReadString('\n')
	c.SetDeadline(time.Now().Add(120 * time.Second))
	fmt.Fprint(c, control.Answer(line, inst))
}

var cmdControl = &base.Command{
	UsageLine: "{{.Exec}} control [bo BALANCER [TARGET] | bi BALANCER | test FILE [ASSETDIR] | x25519 [PRIVATE] | version]",
	Short:     "Ask the control socket of a running Xray (luci-app-xtunnel)",
	Long: `{{.Exec}} control sends one request to the control socket of a running Xray (XTUNNEL_CONTROL, else
` + controlDefault + `) and prints the answer:
  bo BALANCER [TARGET]   sets the override target of the balancer (clears it without TARGET)
  bi BALANCER            prints "override TARGET" and "select TAG" for every target of its selector
The exit code is 1 when the answer is an error or the socket does not answer.
`,
	Run: func(cmd *base.Command, args []string) {
		if len(args) < 1 {
			base.Fatalf("usage: xray control bo BALANCER [TARGET] | bi BALANCER | test FILE [ASSETDIR] | x25519 [PRIVATE] | version")
		}
		c, err := net.DialTimeout("unix", controlPath(), 5*time.Second)
		if err != nil {
			base.Fatalf("%s", err)
		}
		defer c.Close()
		c.SetDeadline(time.Now().Add(130 * time.Second))
		fmt.Fprintln(c, strings.Join(args, " "))
		s := bufio.NewScanner(c)
		failed := true
		for s.Scan() {
			line := s.Text()
			fmt.Println(line)
			if !strings.HasPrefix(line, "error") {
				failed = false
			}
		}
		if failed {
			base.SetExitStatus(1)
			base.Exit()
		}
	},
}

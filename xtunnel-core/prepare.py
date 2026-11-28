#!/usr/bin/env python3
# prepare.py XRAY_SRC SRC OUT [--keep tun] [--app DIR]: the Go module of xtunnel-core in OUT, from the xray source
# tree XRAY_SRC (trimmed in place by trim.py) and the files of SRC (xtunnel-core/src): our main package, src/xray
# with xray's main packages as packages of it (the control socket started once the instance runs), src/control.
# Used by build.sh (the routers' executable, in its build container) and xtunnel-android/build.sh (the Android
# library). --keep tun keeps the TUN inbound (trim.py) and gives its handler a Close (xray closes no inbound proxy
# with the instance, and the gVisor stack would go on reading the descriptor); --app DIR adds the package main of
# DIR as OUT/app. Then go mod tidy, and the imports trim.py left unused are removed as go build reports them.
import os, re, shutil, subprocess, sys

XRAY, SRC, OUT = (os.path.abspath(a) for a in sys.argv[1:4])
opts = sys.argv[4:]
KEEP = [a for k, a in zip(opts, opts[1:]) if k == '--keep']
APP = next((os.path.abspath(a) for k, a in zip(opts, opts[1:]) if k == '--app'), None)
HERE = os.path.dirname(os.path.abspath(__file__))


def read(p):
	return open(p).read()


def write(p, s):
	open(p, 'w').write(s)


def copy_go(src, dst):
	os.makedirs(dst, exist_ok=True)
	for f in sorted(os.listdir(src)):
		if f.endswith('.go') and not f.startswith('._'):
			shutil.copyfile(os.path.join(src, f), os.path.join(dst, f))


# xray: only the parts of the JSON configuration that the packages write
args = [sys.executable, os.path.join(HERE, 'trim.py'), XRAY]
for k in KEEP:
	args += ['--keep', k]
subprocess.run(args, check=True)

if 'tun' in KEEP:
	p = os.path.join(XRAY, 'proxy/tun/handler.go')
	s = read(p)
	anchor = '// Network implements proxy.Inbound\n'
	if anchor not in s or 'func (t *Handler) Close() error' in s:
		raise SystemExit('prepare.py: proxy/tun/handler.go is not as expected')
	write(p, s.replace(anchor, '''// Close shuts the gVisor stack of the interface down: the descriptor is not read any more afterwards
func (t *Handler) Close() error {
	s := t.stack
	t.stack = nil
	if s == nil {
		return nil
	}
	return s.Close()
}

''' + anchor, 1))

# the module: our files and xray's main packages as packages of it
if os.path.exists(OUT):
	shutil.rmtree(OUT)
os.makedirs(os.path.join(OUT, 'xray'))
shutil.copyfile(os.path.join(SRC, 'main.go'), os.path.join(OUT, 'main.go'))
for f in ('distro.go', 'control.go'):
	shutil.copyfile(os.path.join(SRC, 'xray', f), os.path.join(OUT, 'xray', f))
copy_go(os.path.join(SRC, 'control'), os.path.join(OUT, 'control'))
if APP:
	copy_go(APP, os.path.join(OUT, 'app'))


def main_package(text):
	out = []
	for line in text.split('\n'):
		if line == 'package main':
			line = 'package xray'
		elif line == 'func main() {':
			line = 'func Main() {'
		if line.endswith('main/distro/all"'):
			continue
		out.append(line)
		# run.go: the control socket once the instance runs (src/xray/control.go)
		if line == '\tdefer server.Close()':
			out.append('\tlistenControl(server)')
	return '\n'.join(out)


for f in ('main.go', 'run.go', 'version.go'):
	write(os.path.join(OUT, 'xray', f), main_package(read(os.path.join(XRAY, 'main', f))))
if 'listenControl(server)' not in read(os.path.join(OUT, 'xray', 'run.go')):
	raise SystemExit('prepare.py: main/run.go has no "defer server.Close()"')
for f in ('x25519.go', 'curve25519.go'):
	write(os.path.join(OUT, 'xray', f), re.sub(r'(?m)^package all$', 'package xray', read(os.path.join(XRAY, 'main/commands/all', f))))
# the module path has the length of github.com/xtls/xray-core, which xray's errors cut off the name of the
# function that made them: the errors of run.go then start with "xray:" (the package of src/xray)
write(os.path.join(OUT, 'go.mod'), f'''module xtunnel.local/xtunnelcore

go 1.26

require github.com/xtls/xray-core v0.0.0

replace github.com/xtls/xray-core => {os.path.relpath(XRAY, OUT)}
''')

subprocess.run(['go', 'mod', 'tidy'], cwd=OUT, check=True)
# the imports trim.py left unused, as go build reports them
for i in range(6):
	r = subprocess.run(['go', 'build', '-tags', 'grpcnotrace', './...'], cwd=OUT, capture_output=True, text=True)
	if r.returncode == 0:
		break
	drop = {}
	for l in r.stderr.splitlines():
		m = re.match(r'^(\S+\.go):(\d+):\d+: .* imported (as \w+ )?and not used', l)
		if m:
			drop.setdefault(os.path.join(OUT, m.group(1)), set()).add(int(m.group(2)))
	if not drop:
		sys.stderr.write(r.stderr)
		sys.exit(1)
	for f, lines in drop.items():
		src = read(f).split('\n')
		write(f, '\n'.join(l for n, l in enumerate(src, 1) if n not in lines))
else:
	sys.stderr.write(r.stderr)
	sys.exit(1)

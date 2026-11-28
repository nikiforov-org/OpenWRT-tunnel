#!/bin/sh
# xtunnel-android/build.sh: the Android app XTunnel (one APK per ABI: arm64-v8a, armeabi-v7a, x86_64) into
# dist/xtunnel-android/XTunnel-VERSION-ABI.apk, built on the Mac (macOS, Intel or Apple silicon):
#   libxtunnel.so   xray from the pinned upstream source as xtunnel-core/build.sh takes it (xtunnel-core/prepare.py
#                   with the TUN inbound kept) and xtunnel-android/core, built with the NDK for each ABI
#   the app         xtunnel-android/app with Gradle; the profiles built in are the server profiles of the devices of
#                   PROFILES (config/devices/DEVICE/.env: its first profile, SERVER_PROFILE), with the links their
#                   Server pages give, so the APKs hold those servers' keys: never publish them
#   signing key     config/android/xtunnel.p12, made at the first build (its password in config/android/keystore.env);
#                   an update of the app on a phone needs the same key
# Everything of the build (the Android SDK and NDK, Gradle, Go's caches, the xray source, the work directory) is on
# the volume TOOLS (default /Volumes/XTunnelBuild), an APFS sparse image build/xtunnel-build.sparsebundle attached
# when it is not: the SSD is exFAT (no symbolic links, ._* files) and the system disk has no room for it.
# Needs Go 1.26 (go on PATH), a JDK 17 or newer (JAVA_HOME, default Homebrew's openjdk@17), python3, git, curl.
set -eu
ROOT=$(cd "$(dirname "$0")/.." && pwd)
PROFILES=${PROFILES:-"asus_rt-ax59u:except zte_mf286r:list:duckdns radxa_e20c:list:duckdns"}
LIST_DNS_DEVICE=${LIST_DNS_DEVICE:-asus_rt-ax59u}
TOOLS=${TOOLS:-/Volumes/XTunnelBuild}
XRAY=v26.3.27                                    # as xtunnel-core
CMDLINE_TOOLS=commandlinetools-mac_x86_64-16111833_latest.zip
CMDLINE_TOOLS_SHA1=112cf9618794a997ff273537d55bee02c22abffe
NDK=29.0.14206865
SDK_PACKAGES="platform-tools platforms;android-36 build-tools;36.1.0 ndk;$NDK"
GRADLE=9.9.3
GRADLE_SHA256=4f2135b741f272acc88c168a52202a0a63fceee0cd61ee753da79694cd2b1e4b
ABIS=${ABIS:-arm64-v8a armeabi-v7a x86_64}
MIN_SDK=26

die() { echo "build.sh: $*" >&2; exit 1; }

# ---- the build volume and the tools ----
if [ ! -d "$TOOLS" ]; then
	IMG="$ROOT/build/xtunnel-build.sparsebundle"
	if [ ! -d "$IMG" ]; then
		mkdir -p "$ROOT/build"
		hdiutil create -size 80g -type SPARSEBUNDLE -fs APFS -volname XTunnelBuild "$IMG" >/dev/null
		xattr -c "$IMG" 2>/dev/null || true
		rm -f "$ROOT/build/._xtunnel-build.sparsebundle"
	fi
	hdiutil attach -nobrowse "$IMG" >/dev/null
	[ -d "$TOOLS" ] || die "the image is attached, but not at $TOOLS (TOOLS=…)"
fi
export ANDROID_HOME="$TOOLS/android-sdk" ANDROID_USER_HOME="$TOOLS/android-home" GRADLE_USER_HOME="$TOOLS/gradle-home"
export GOPATH="$TOOLS/go" GOMODCACHE="$TOOLS/go/pkg/mod" GOCACHE="$TOOLS/go-cache" GOTOOLCHAIN=local GOFLAGS=-modcacherw
export JAVA_HOME="${JAVA_HOME:-/usr/local/opt/openjdk@17}"
[ -x "$JAVA_HOME/bin/java" ] || die "no JDK at JAVA_HOME=$JAVA_HOME"
go version 2>/dev/null | grep -q ' go1\.26' || die "Go 1.26 is needed (go version: $(go version 2>&1))"
mkdir -p "$TOOLS/dl" "$TOOLS/tools" "$ANDROID_USER_HOME"

SDKM="$ANDROID_HOME/cmdline-tools/latest/bin/sdkmanager"
if [ ! -x "$SDKM" ]; then
	curl -fsSL -o "$TOOLS/dl/$CMDLINE_TOOLS" "https://dl.google.com/android/repository/$CMDLINE_TOOLS"
	[ "$(shasum -a 1 "$TOOLS/dl/$CMDLINE_TOOLS" | cut -d' ' -f1)" = "$CMDLINE_TOOLS_SHA1" ] || die "$CMDLINE_TOOLS: checksum mismatch"
	rm -rf "$ANDROID_HOME/cmdline-tools" && mkdir -p "$ANDROID_HOME/cmdline-tools"
	(cd "$ANDROID_HOME/cmdline-tools" && unzip -q "$TOOLS/dl/$CMDLINE_TOOLS" && mv cmdline-tools latest)
fi
missing=""
for p in $SDK_PACKAGES; do [ -f "$ANDROID_HOME/$(echo "$p" | tr ';' '/')/package.xml" ] || missing="$missing $p"; done
if [ -n "$missing" ]; then
	yes | "$SDKM" --sdk_root="$ANDROID_HOME" --licenses >/dev/null 2>&1 || true
	"$SDKM" --sdk_root="$ANDROID_HOME" $missing >/dev/null
fi
NDKBIN="$ANDROID_HOME/ndk/$NDK/toolchains/llvm/prebuilt/darwin-x86_64/bin"
[ -d "$NDKBIN" ] || die "no NDK toolchain at $NDKBIN"

GRADLE_BIN="$TOOLS/tools/gradle-$GRADLE/bin/gradle"
if [ ! -x "$GRADLE_BIN" ]; then
	curl -fsSL -o "$TOOLS/dl/gradle-$GRADLE-bin.zip" "https://services.gradle.org/distributions/gradle-$GRADLE-bin.zip"
	[ "$(shasum -a 256 "$TOOLS/dl/gradle-$GRADLE-bin.zip" | cut -d' ' -f1)" = "$GRADLE_SHA256" ] || die "gradle-$GRADLE-bin.zip: checksum mismatch"
	(cd "$TOOLS/tools" && rm -rf "gradle-$GRADLE" && unzip -q "$TOOLS/dl/gradle-$GRADLE-bin.zip")
fi

# ---- the defaults (assets/defaults.json): the profiles built in, the list, the resolvers ----
# a profile per PROFILES entry DEVICE:MODE[:duckdns]: the first server profile of config/devices/DEVICE/.env
# (SERVER_PROFILE) with the links its Server page gives; MODE what it carries (all, list: only what is in the list,
# except: everything except the list); duckdns: the device's DuckDNS name (DDNS_DUCKDNS_HOST) as the address in
# the links instead of link_host or the site's domain. One profile works at a time: the first is on. The list (entries, sources) and the resolvers through the
# tunnel for the other names are those luci-app-xtunnel's client ships; the resolvers for the names of the list are
# those of the client of LIST_DNS_DEVICE (CLIENT_RESOLVER).
W="$TOOLS/work"
APP="$W/app"
mkdir -p "$APP"
rsync -a --delete --exclude build --exclude .gradle --exclude '._*' --exclude src/main/jniLibs --exclude src/main/assets \
	"$ROOT/xtunnel-android/app/" "$APP/"
mkdir -p "$APP/src/main/assets"
python3 -I - "$ROOT" "$APP/src/main/assets/defaults.json" "$PROFILES" "$LIST_DNS_DEVICE" <<'EOF'
import json, os, re, sys
from urllib.parse import quote
root, out, profiles, dns_device = sys.argv[1:5]


def env(device):
	path = os.path.join(root, 'config/devices', device, '.env')
	if not os.path.isfile(path):
		sys.exit(f'build.sh: no {path}')
	E = {}
	for l in open(path):
		m = re.match(r"^([A-Z0-9_]+)='([^']*)'", l)
		if m:
			E[m.group(1)] = m.group(2)
	return E


def q(s):
	return quote(s, safe='-_.~')


def profile(device, mode, address, on):
	E = env(device)
	need = ['SERVER_PROFILE', 'SERVER_UUID', 'SERVER_REALITY_PUBLIC_KEY', 'SERVER_SHORT_ID', 'SERVER_NAME', 'DDNS_BEGET_HOST']
	if address == 'duckdns':
		need.append('DDNS_DUCKDNS_HOST')
	miss = [k for k in need if not E.get(k)]
	if miss:
		sys.exit(f'build.sh: the .env of {device} has no ' + ', '.join(miss))
	# the address in the links: link_host, else the site's domain (the Dynamic DNS name it is served on)
	host = E['DDNS_DUCKDNS_HOST'] if address == 'duckdns' else (E.get('SERVER_LINK_HOST') or E['DDNS_BEGET_HOST'])
	name = E['SERVER_PROFILE']
	common = f"encryption=none&security=reality&sni={q(E['SERVER_NAME'])}&fp=chrome&pbk={q(E['SERVER_REALITY_PUBLIC_KEY'])}&sid={q(E['SERVER_SHORT_ID'])}"
	p = {'name': name, 'mode': mode, 'enabled': on}
	if E.get('SERVER_VISION_PORT'):
		p['vision'] = f"vless://{E['SERVER_UUID']}@{host}:{E.get('SERVER_VISION_LINK_PORT') or E['SERVER_VISION_PORT']}?{common}&flow=xtls-rprx-vision&type=tcp&headerType=none#{q(name)}"
	if E.get('SERVER_XHTTP_PORT'):
		p['xhttp'] = f"vless://{E['SERVER_UUID']}@{host}:{E.get('SERVER_XHTTP_LINK_PORT') or E['SERVER_XHTTP_PORT']}?{common}&type=xhttp&path={q(E.get('SERVER_XHTTP_PATH') or '/')}&mode=auto&core=xray#{q(name + '-xhttp')}"
	if E.get('SERVER_HYSTERIA2_PORT') and E.get('SERVER_HYSTERIA2_PASSWORD'):
		# the certificate of the site's domain
		link = f"hysteria2://{q(E['SERVER_HYSTERIA2_PASSWORD'])}@{host}:{E.get('SERVER_HYSTERIA2_LINK_PORT') or E['SERVER_HYSTERIA2_PORT']}?sni={q(E['DDNS_BEGET_HOST'])}"
		if E.get('SERVER_HYSTERIA2_OBFS'):
			link += f"&obfs=salamander&obfs-password={q(E['SERVER_HYSTERIA2_OBFS'])}"
		p['hysteria2'] = link + f"#{q(name + '-hysteria2')}"
	print(f"profile {name} ({device}, {mode}{', on' if on else ''}): " + ', '.join(k for k in ('vision', 'xhttp', 'hysteria2') if k in p) + f" at {host}")
	return p


def uci(path):
	"""the sections of a uci file: [{'.type', '.name', option: value, list: [values]}]"""
	sections = []
	for l in open(path):
		t = re.findall(r"'[^']*'|\"[^\"]*\"|\S+", l)
		t = [x[1:-1] if x[:1] in "'\"" else x for x in t]
		if len(t) >= 2 and t[0] == 'config':
			sections.append({'.type': t[1], '.name': t[2] if len(t) > 2 else ''})
		elif len(t) == 3 and t[0] == 'option' and sections:
			sections[-1][t[1]] = t[2]
		elif len(t) == 3 and t[0] == 'list' and sections:
			sections[-1].setdefault(t[1], []).append(t[2])
	return sections


ps = []
for entry in profiles.split():
	f = entry.split(':')
	if len(f) not in (2, 3) or f[1] not in ('all', 'list', 'except') or (len(f) == 3 and f[2] != 'duckdns'):
		sys.exit(f'build.sh: PROFILES entry {entry!r}: DEVICE:MODE[:duckdns], MODE all, list or except')
	ps.append(profile(f[0], f[1], f[2] if len(f) == 3 else '', not ps))
client = uci(os.path.join(root, 'luci-app-xtunnel/root/etc/config/xtunnel-client'))
main = next(s for s in client if s['.name'] == 'main')
sources = [s['url'] for s in client if s['.type'] == 'source' and s.get('enabled', '1') == '1' and not s.get('kind')]
list_dns = env(dns_device).get('CLIENT_RESOLVER', '').split()
d = {'profiles': ps, 'list': {'entries': main.get('rule', []), 'sources': sources, 'dns': list_dns}, 'dns': main.get('resolver', [])}
json.dump(d, open(out, 'w'), indent=1)
print(f"the list: {len(d['list']['entries'])} entries, {len(sources)} sources, DNS {' '.join(list_dns)}; the rest DNS {' '.join(d['dns'])}")
EOF

# ---- the library: the module of xtunnel-core with the TUN inbound and the package of xtunnel-android/core ----
fetch() {   # fetch DIR URL REF (a tag), as xtunnel-core/build.sh does
	[ -d "$1/.git" ] && git -C "$1" rev-parse -q --verify "$3^{commit}" >/dev/null && return 0
	rm -rf "$1"; git init -q "$1"
	git -C "$1" fetch -q --depth 1 "$2" "$3" && git -C "$1" tag -f "$3" FETCH_HEAD >/dev/null
	git -C "$1" rev-parse -q --verify "$3^{commit}" >/dev/null
}
fetch "$TOOLS/src/xray" https://github.com/XTLS/Xray-core.git $XRAY
C="$W/core"
rm -rf "$C" && mkdir -p "$C"
git -C "$TOOLS/src/xray" archive --prefix=xray-src/ $XRAY | tar -x -C "$C"
python3 -I "$ROOT/xtunnel-core/prepare.py" "$C/xray-src" "$ROOT/xtunnel-core/src" "$C/module" --keep tun --app "$ROOT/xtunnel-android/core"
rm -rf "$APP/src/main/jniLibs"
for abi in $ABIS; do
	case $abi in
		arm64-v8a) a=arm64; cc=aarch64-linux-android$MIN_SDK-clang ;;
		armeabi-v7a) a=arm; cc=armv7a-linux-androideabi$MIN_SDK-clang ;;
		x86_64) a=amd64; cc=x86_64-linux-android$MIN_SDK-clang ;;
		*) die "unsupported ABI $abi" ;;
	esac
	o="$APP/src/main/jniLibs/$abi/libxtunnel.so"
	# 16 KB pages: the segments aligned for the devices that use them
	(cd "$C/module" && CGO_ENABLED=1 GOOS=android GOARCH=$a GOARM=7 CC="$NDKBIN/$cc" \
		go build -buildmode=c-shared -tags grpcnotrace -trimpath -ldflags "-s -w -buildid= -extldflags=-Wl,-z,max-page-size=16384" -o "$o" ./app)
	rm -f "${o%.so}.h"
	echo "libxtunnel.so $abi: $(stat -f %z "$o") bytes"
done

# ---- the signing key ----
KEYS="$ROOT/config/android"
if [ ! -f "$KEYS/xtunnel.p12" ]; then
	mkdir -p "$KEYS"
	pw=$(openssl rand -hex 20)
	"$JAVA_HOME/bin/keytool" -genkeypair -keystore "$KEYS/xtunnel.p12" -storetype PKCS12 -storepass "$pw" -keypass "$pw" -alias xtunnel \
		-keyalg EC -groupname secp256r1 -sigalg SHA256withECDSA -validity 36500 -dname "CN=XTunnel" >/dev/null 2>&1
	printf "# the password of xtunnel.p12, the key that signs the app XTunnel (xtunnel-android/build.sh)\nPASSWORD='%s'\n" "$pw" > "$KEYS/keystore.env"
	echo "made the signing key $KEYS/xtunnel.p12"
fi
PASSWORD=$(sed -n "s/^PASSWORD='\(.*\)'.*/\1/p" "$KEYS/keystore.env")

# ---- the APKs (a clean build: nothing stale of an earlier run) ----
rm -rf "$APP/build"
"$GRADLE_BIN" -q -p "$APP" --project-cache-dir "$W/gradle-project" assembleRelease \
	-Pxtunnel.keystore="$KEYS/xtunnel.p12" -Pxtunnel.password="$PASSWORD" -Pxtunnel.alias=xtunnel
VERSION=$(sed -n 's/.*versionName = "\(.*\)".*/\1/p' "$APP/build.gradle.kts")
OUT="$ROOT/dist/xtunnel-android"
mkdir -p "$OUT"
rm -f "$OUT"/XTunnel-*.apk "$OUT"/._*
for abi in $ABIS; do
	f=$(ls "$APP/build/outputs/apk/release/"*"-$abi-release.apk")
	cp -X "$f" "$OUT/XTunnel-$VERSION-$abi.apk"
	echo "$OUT/XTunnel-$VERSION-$abi.apk: $(stat -f %z "$OUT/XTunnel-$VERSION-$abi.apk") bytes"
done

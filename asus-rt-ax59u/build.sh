#!/bin/sh
# asus-rt-ax59u/build.sh: the packages of this directory for the ASUS RT-AX59U's image into dist/asus-rt-ax59u/,
# which utils/firmware.sh asus_rt-ax59u puts into the image. The only one is luci-app-autofines.ge (noarch), built
# by its own repository: AUTOFINES (default ../autofines.ge next to this repository), its dist/ holds the apk;
# without one there, its build.sh is run first (Docker, the SDK image of mediatek/filogic).
set -eu
REPO="$(cd "$(dirname "$0")/.." && pwd)"
SRC="${AUTOFINES:-$REPO/../autofines.ge}"
OUT="$REPO/dist/asus-rt-ax59u"
[ -x "$SRC/build.sh" ] || { echo "no $SRC/build.sh: set AUTOFINES to the autofines.ge repository" >&2; exit 1; }
apk=$(ls "$SRC"/dist/luci-app-autofines.ge-[0-9]*.apk 2>/dev/null | sort | tail -1)
if [ -z "$apk" ]; then
	"$SRC/build.sh"
	apk=$(ls "$SRC"/dist/luci-app-autofines.ge-[0-9]*.apk 2>/dev/null | sort | tail -1)
	[ -n "$apk" ] || { echo "no apk in $SRC/dist after its build" >&2; exit 1; }
fi
mkdir -p "$OUT"
rm -f "$OUT"/*.apk
cp "$apk" "$OUT/"
ls -l "$OUT"

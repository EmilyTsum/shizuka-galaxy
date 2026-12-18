#!/bin/sh
# Development deploy: puts the module ZIP from tools/build-module.sh on a
# connected rooted phone that already has the module installed, with no reboot.
#
# It replaces the whole module directory (app, helper, native, profiles,
# scripts), installs the app, records it so service.sh does not reinstall the
# module's APK at boot, and restarts the helper. It also drops a module ZIP
# that was flashed in the root manager but is still waiting for a reboot:
# KernelSU / Magisk replace the module with it at the next boot, which would
# silently bring back that older build.
#
# Do not copy single files (shizuka.apk, native/*) into the module by hand or
# update only the app with `adb install`: the next boot can undo it.
#
# Usage: tools/deploy-dev.sh [--no-build]
# The phone is chosen by adb as usual (set ANDROID_SERIAL when several are connected).
# SPDX-License-Identifier: GPL-3.0-or-later
set -eu

ROOT=$(cd "$(dirname "$0")/.." && pwd)
cd "$ROOT"

if [ "${1:-}" != "--no-build" ]; then
  tools/build-module.sh >/dev/null
fi
. tools/lib.sh
ZIP=$(module_zip)
[ -f "$ZIP" ] || { echo "no $ZIP: run tools/build-module.sh first" >&2; exit 1; }
BUILD=$(unzip -p "$ZIP" module.prop | sed -n 's/^build=//p')
echo "deploying $ZIP (build $BUILD)"

adb push "$ZIP" /data/local/tmp/shizuka-deploy.zip >/dev/null
# The script below runs as root on the phone (quoted heredoc: nothing expands here).
adb shell "su -c 'sh -s'" <<'EOF'
set -e
M=/data/adb/modules/shizuka_galaxy
U=/data/adb/modules_update/shizuka_galaxy
S=/data/adb/shizuka_galaxy
Z=/data/local/tmp/shizuka-deploy.zip
T=/data/local/tmp/shizuka-deploy
log() { echo "$(date +%s)000 deploy-dev: $1" >>"$S/helper.log"; echo "$1"; }

if [ ! -f "$M/.shizuka-galaxy" ]; then
  rm -f "$Z"
  echo "the module is not installed: flash the ZIP in the root manager once, then reboot" >&2
  exit 1
fi
if [ -d "$U" ]; then
  log "dropped a flashed module waiting for reboot (build $(sed -n 's/^build=//p' "$U/module.prop" 2>/dev/null))"
  rm -rf "$U"
fi
rm -f "$M/update"

rm -rf "$T"
mkdir -p "$T"
unzip -oq "$Z" -d "$T"
rm -rf "$T/META-INF" "$T/customize.sh" "$Z"
for f in "$T"/* "$T"/.[!.]*; do
  [ -e "$f" ] || continue
  rm -rf "$M/${f##*/}"
  cp -R "$f" "$M/"
done
rm -rf "$T"
# The same permissions customize.sh sets; keep the two in step.
chown -R 0:0 "$M"
find "$M" -type d -exec chmod 0755 {} +
find "$M" -type f -exec chmod 0644 {} +
chown 0:2000 "$M/system/bin/shizuka"
chmod 0755 "$M/system/bin/shizuka" "$M/service.sh" "$M/action.sh"
chmod 0700 "$M/native/dsplog" "$M/native/agmlock"
log "module build $(sed -n 's/^build=//p' "$M/module.prop")"

# service.sh installs the app (its APK differs from app.sha256), records it
# and starts the helper. Its run-once guard is cleared first.
pid=$(cat "$S/helper.pid" 2>/dev/null || true)
sup=$(cat /dev/.shizuka_galaxy_service/pid 2>/dev/null || true)
[ -n "$sup" ] && kill "$sup" 2>/dev/null || true
[ -n "$pid" ] && kill "$pid" 2>/dev/null || true
sleep 1
rm -rf /dev/.shizuka_galaxy_service 2>/dev/null || true
setsid sh "$M/service.sh" </dev/null >/dev/null 2>&1 &
i=0
while [ $i -lt 30 ]; do
  sleep 1
  i=$((i + 1))
  pid=$(cat "$S/helper.pid" 2>/dev/null || true)
  [ -n "$pid" ] && grep -q shizuka-helper "/proc/$pid/cmdline" 2>/dev/null && break
done
sh "$M/system/bin/shizuka" status | sed -n '1,3p'
EOF

#!/system/bin/sh
# Re-applies confirmed features before the audio HAL starts (design #6).
# Runs in init's mount namespace. The plan is written by the helper and lists
# only features the user confirmed; trials are never in it.
# SPDX-License-Identifier: GPL-3.0-or-later

MODDIR=${0%/*}
STATE=/data/adb/shizuka_galaxy
PLAN=$STATE/boot-mounts
GUARD=$STATE/boot-guard
SKIPPED=$STATE/boot-skipped

echo "$(date +%s)000 post-fs-data.sh: ns $(readlink /proc/self/ns/mnt), init $(readlink /proc/1/ns/mnt)" >>"$STATE/boot.log"
[ -f "$MODDIR/disable" ] && exit 0
# Some root managers run this after boot. By then the files are loaded and the
# helper re-applies the features itself (with the restarts they need).
# A soft reboot clears sys.boot_completed, so look at the uptime as well.
[ "$(getprop sys.boot_completed)" = "1" ] && exit 0
up=$(cut -d. -f1 /proc/uptime)
[ "${up:-0}" -gt 90 ] && exit 0
[ -s "$PLAN" ] || exit 0

# Boot guard: the helper clears it once a boot has been stable for a minute.
# Two boots in a row that never got there: leave everything stock.
n=$(cat "$GUARD" 2>/dev/null)
case "$n" in '' | *[!0-9]*) n=0 ;; esac
if [ "$n" -ge 2 ]; then
  echo "skipped after $n boots that did not become stable" >"$SKIPPED"
  exit 0
fi
echo $((n + 1)) >"$GUARD"
rm -f "$SKIPPED"

sha() { sha256sum "$1" 2>/dev/null | cut -d' ' -f1; }

# A feature is mounted only if every file of it still matches: same firmware
# file as when it was confirmed, same payload.
bad=" "
while read -r feature target stock payload digest label; do
  [ -n "$feature" ] || continue
  if [ "$(sha "$target")" != "$stock" ]; then
    echo "$feature: $target changed (firmware update?)" >>"$SKIPPED"
    bad="$bad$feature "
  elif [ "$(sha "$payload")" != "$digest" ]; then
    echo "$feature: payload $payload changed" >>"$SKIPPED"
    bad="$bad$feature "
  elif grep -q " $target " /proc/self/mountinfo; then
    echo "$feature: $target already has a mount" >>"$SKIPPED"
    bad="$bad$feature "
  fi
done <"$PLAN"

while read -r feature target stock payload digest label; do
  [ -n "$feature" ] || continue
  case "$bad" in *" $feature "*) continue ;; esac
  chcon "$label" "$payload" && mount -o bind "$payload" "$target" ||
    echo "$feature: mounting $target failed" >>"$SKIPPED"
  echo "$(date +%s)000 post-fs-data.sh: $feature $target in init: $(grep -c " $target " /proc/1/mountinfo)" >>"$STATE/boot.log"
done <"$PLAN"
exit 0

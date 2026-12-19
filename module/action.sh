#!/system/bin/sh
# Module "Action" button: open the Shizuka app.
# SPDX-License-Identifier: GPL-3.0-or-later

out=$(nsenter -t 1 -m -- am start -n dev.shizuka.galaxy/.ui.MainActivity 2>&1)
rc=$?
ok=0
if [ "$rc" -eq 0 ]; then
  case "$out" in
    *Error*|*Exception*) ;;
    *) ok=1 ;;
  esac
fi
case "$0" in
  */*) MODDIR=${0%/*} ;;
  *) MODDIR=. ;;
esac
if [ "$ok" -eq 1 ]; then
  echo "Shizuka app opened"
else
  [ -n "$out" ] && echo "$out"
  echo "Shizuka app is not installed. Run: shizuka status"
  "$MODDIR/system/bin/shizuka" status
fi

#!/system/bin/sh
# Starts the root helper after boot, after installing or updating the app.
# SPDX-License-Identifier: GPL-3.0-or-later

MODDIR=${0%/*}
STATE=/data/adb/shizuka_galaxy
PKG=dev.shizuka.galaxy
mkdir -p "$STATE"
chmod 0700 "$STATE"

until [ "$(getprop sys.boot_completed)" = "1" ]; do
  sleep 2
done

exec >>"$STATE/helper.log" 2>&1

# The app (design #4) is the same APK the helper runs from. Install it when it
# is missing or when the module brought a different APK; the installer cannot
# do this itself because Magisk may install from recovery. A failure (e.g. an
# app with another signature) is logged and the helper starts anyway.
APK="$MODDIR/shizuka.apk"
SHA=$(sha256sum "$APK" | cut -d' ' -f1)
if ! pm path "$PKG" >/dev/null 2>&1 || [ "$(cat "$STATE/app.sha256" 2>/dev/null)" != "$SHA" ]; then
  # pm passes its stdin/stdout/stderr to system_server, which refuses files
  # in /data/adb ("Failed transaction"): stream the APK and the output
  # through pipes.
  out=$(cat "$APK" | pm install -r -g -S "$(stat -c %s "$APK")" 2>&1)
  case "$out" in
    *Success*)
      echo "$SHA" >"$STATE/app.sha256"
      echo "$(date +%s)000 app installed ($(echo "$SHA" | cut -c1-16))"
      ;;
    *) echo "$(date +%s)000 app install failed: $out" ;;
  esac
fi

CLASSPATH="$APK" nohup app_process /system/bin \
  --nice-name=shizuka-helper dev.shizuka.galaxy.root.HelperMain "$MODDIR" &
echo $! >"$STATE/helper.pid"

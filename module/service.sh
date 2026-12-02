#!/system/bin/sh
# Starts the root helper after boot.
# SPDX-License-Identifier: GPL-3.0-or-later

MODDIR=${0%/*}
STATE=/data/adb/shizuka_galaxy
mkdir -p "$STATE"
chmod 0700 "$STATE"

until [ "$(getprop sys.boot_completed)" = "1" ]; do
  sleep 2
done

# The helper is the same APK as the app, run as root through app_process.
exec >>"$STATE/helper.log" 2>&1
CLASSPATH="$MODDIR/shizuka.apk" nohup app_process /system/bin \
  --nice-name=shizuka-helper dev.shizuka.galaxy.root.HelperMain "$MODDIR" &
echo $! >"$STATE/helper.pid"

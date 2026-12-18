#!/system/bin/sh
# Starts the root helper after boot, after installing or updating the app.
# It applies nothing: features that are on wait for Apply (design #6).
# SPDX-License-Identifier: GPL-3.0-or-later

MODDIR=${0%/*}
STATE=/data/adb/shizuka_galaxy
LOG=$STATE/helper.log
PKG=dev.shizuka.galaxy
APK=$MODDIR/shizuka.apk
mkdir -p "$STATE"
chmod 0700 "$STATE"
# Some root managers start this twice; /dev is cleared at every boot.
# Recover from a stale lock left behind if the previous supervisor died
# (e.g. during temporary-root hot-reload).
LOCK=/dev/.shizuka_galaxy_service
LOCK_PID=$LOCK/pid
if ! mkdir "$LOCK" 2>/dev/null; then
  old_pid=$(cat "$LOCK_PID" 2>/dev/null)
  if [ -n "$old_pid" ] && kill -0 "$old_pid" 2>/dev/null; then
    exit 0
  fi
  rm -rf "$LOCK"
  mkdir "$LOCK" 2>/dev/null || exit 0
fi
echo $$ >"$LOCK_PID"
cleanup_lock() {
  if [ "$(cat "$LOCK_PID" 2>/dev/null)" = "$$" ]; then
    rm -rf "$LOCK"
  fi
}
trap cleanup_lock EXIT

until [ "$(getprop sys.boot_completed)" = "1" ]; do
  sleep 2
done

# The helper logs to stdout for as long as it runs; keep one older log.
if [ "$(stat -c %s "$LOG" 2>/dev/null || echo 0)" -gt 1048576 ]; then
  mv -f "$LOG" "$LOG.1"
fi
rm -f "$STATE/boot.log" # older builds wrote the namespace line there
exec >>"$LOG" 2>&1
log() { echo "$(date +%s)000 service.sh: $1"; }

log "module build $(sed -n 's/^build=//p' "$MODDIR/module.prop")"
log "mount ns $(readlink /proc/self/ns/mnt), init $(readlink /proc/1/ns/mnt)"
if [ ! -f "$APK" ]; then
  log "shizuka.apk is missing from the module; reinstall the module"
  exit 1
fi

# The app (design #4) is the same APK the helper runs from. Install it when it
# is missing or when the module brought a different APK; the installer cannot
# do this itself because Magisk may install from recovery. -g grants its
# runtime permissions (notifications). A failure (e.g. an app with another
# signature) is logged and the helper starts anyway.
SHA=$(sha256sum "$APK" | cut -d' ' -f1)
if ! pm path "$PKG" >/dev/null 2>&1 || [ "$(cat "$STATE/app.sha256" 2>/dev/null)" != "$SHA" ]; then
  # pm passes its stdin/stdout/stderr to system_server, which refuses files
  # in /data/adb ("Failed transaction"): stream the APK and the output
  # through pipes.
  out=$(cat "$APK" | pm install -r -g -S "$(stat -c %s "$APK")" 2>&1)
  case "$out" in
    *Success*)
      echo "$SHA" >"$STATE/app.sha256"
      log "app installed ($(echo "$SHA" | cut -c1-16))"
      ;;
    *) log "app install failed: $out" ;;
  esac
fi

# The root manager may run this script in a mount namespace without the full
# /apex and linker config (app_process then fails to link). Run the helper in
# init's namespace, which is what it manages anyway.
# The helper exits with 75 when system_server restarts (a soft reboot, which
# some temporary-root setups do at every boot); start it again then.
(
  sup_pid=$(sh -c 'echo $PPID')
  echo "$sup_pid" >"$LOCK_PID"
  trap '[ "$(cat "$LOCK_PID" 2>/dev/null)" = "$sup_pid" ] && rm -rf "$LOCK"' EXIT
  while :; do
    CLASSPATH="$APK" nsenter -t 1 -m -- app_process /system/bin \
      --nice-name=shizuka-helper dev.shizuka.galaxy.root.HelperMain "$MODDIR" &
    echo $! >"$STATE/helper.pid"
    wait $!
    code=$?
    [ $code = 75 ] || { log "helper exited ($code)"; break; }
    log "system_server restarted; starting the helper again"
    # Let the new system_server come up before connecting to it again.
    sleep 20
    until pm path android >/dev/null 2>&1; do sleep 2; done
  done
) </dev/null &
echo $! >"$LOCK_PID"

#!/system/bin/sh
# Starts the root helper after boot, after installing or updating the app.
# It applies nothing: features that are on wait for Apply (design #6).
# SPDX-License-Identifier: GPL-3.0-or-later

case "$0" in
  */*) MODDIR=${0%/*} ;;
  *) MODDIR=. ;;
esac
STATE=/data/adb/shizuka_galaxy
LOG=$STATE/helper.log
PKG=dev.shizuka.galaxy
APK=$MODDIR/shizuka.apk
mkdir -p "$STATE"
chmod 0700 "$STATE"

# Some root managers start this twice; hold a kernel flock on $STATE/service.lock
# across the supervisor lifetime so a dead supervisor automatically releases it.
LOCK=$STATE/service.lock
exec 9>"$LOCK"
# Android mksh marks exec-opened FDs O_CLOEXEC; 9>&9 passes FD 9 to toybox flock.
flock -n 9 9>&9 || exit 0

until [ "$(getprop sys.boot_completed)" = "1" ]; do
  sleep 2
done
until nsenter -t 1 -m -- pm path android >/dev/null 2>&1; do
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
if [ -z "$SHA" ]; then
  log "failed to hash $APK; skipping app install check"
elif ! nsenter -t 1 -m -- pm path "$PKG" >/dev/null 2>&1 || [ "$(cat "$STATE/app.sha256" 2>/dev/null)" != "$SHA" ]; then
  # pm passes its stdin/stdout/stderr to system_server, which refuses files
  # in /data/adb ("Failed transaction"): stream the APK and the output
  # through pipes.
  out=$(cat "$APK" | timeout 60 nsenter -t 1 -m -- pm install -r -d -g -S "$(stat -c %s "$APK")" 2>&1)
  rc=$?
  case "$rc:$out" in
    0:*Success*)
      echo "$SHA" >"$STATE/app.sha256"
      log "app installed ($(echo "$SHA" | cut -c1-16))"
      ;;
    *) log "app install failed (rc=$rc): $out" ;;
  esac
fi

# The root manager may run this script in a mount namespace without the full
# /apex and linker config (app_process then fails to link). Run the helper in
# init's namespace, which is what it manages anyway.
# The helper exits with 75 when system_server restarts (a soft reboot, which
# some temporary-root setups do at every boot); start it again then.
# Unexpected crashes are also retried up to 3 times within a 5-minute window.
(
  hp=""
  sp=""
  trap 'if [ -n "$sp" ]; then kill "$sp" 2>/dev/null || true; fi; if [ -n "$hp" ]; then kill "$hp" 2>/dev/null || true; fi; rm -f "$STATE/helper.pid" "$STATE/service.pid"; exit 143' TERM INT
  sleep_int() {
    sleep "$1" &
    sp=$!
    wait "$sp" 2>/dev/null || true
    sp=""
  }
  crash_count=0
  window_start=0
  while :; do
    CLASSPATH="$APK" nsenter -t 1 -m -- app_process /system/bin \
      --nice-name=shizuka-helper dev.shizuka.galaxy.root.HelperMain "$MODDIR" 9>&- &
    hp=$!
    echo "$hp" >"$STATE/helper.pid.tmp" && mv -f "$STATE/helper.pid.tmp" "$STATE/helper.pid"
    wait "$hp"
    code=$?
    hp=""
    if [ "$code" = 75 ]; then
      crash_count=0
      log "system_server restarted; starting the helper again"
      # Let the new system_server come up before connecting to it again.
      sleep_int 20
      until nsenter -t 1 -m -- pm path android >/dev/null 2>&1; do sleep_int 2; done
      continue
    fi
    case "$code" in
      0|130|143)
        log "helper stopped cleanly ($code)"
        break
        ;;
    esac
    now=$(date +%s)
    if [ $((now - window_start)) -ge 300 ]; then
      window_start=$now
      crash_count=1
    else
      crash_count=$((crash_count + 1))
    fi
    if [ "$crash_count" -gt 3 ]; then
      log "helper exited ($code) too many times; giving up"
      break
    fi
    log "helper exited ($code); restarting ($crash_count/3) in 5s"
    sleep_int 5
  done
) </dev/null &
echo $! >"$STATE/service.pid.tmp" && mv -f "$STATE/service.pid.tmp" "$STATE/service.pid"

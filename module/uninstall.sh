#!/system/bin/sh
# Runs once at boot after the module was removed in the root manager.
# Puts back the system properties features set, then removes Shizuka state.
# SPDX-License-Identifier: GPL-3.0-or-later

STATE=${SHIZUKA_STATE_DIR:-/data/adb/shizuka_galaxy}
HAL_DIR=${SHIZUKA_HAL_DIR:-/data/vendor/audio/shizuka_galaxy}

# A JSON string value ("..." with an optional trailing comma) as text.
# org.json escapes / as \/; property values hold no other escapes.
json_text() {
  v=${1%,}
  v=${v#\"}
  v=${v%\"}
  printf '%s\n' "$v" | sed -e 's|\\/|/|g' -e 's|\\"|"|g' -e 's|\\\\|\\|g'
}

# Restores the properties recorded in $1: the helper's
# {"name", "existed", "before", "written"} objects, as aptx-properties.json
# (a "properties" array of them) and qlea-properties.json (one) hold them.
# Like turning the feature off in the app, a property is put back only if
# it still has the value Shizuka wrote; one Android or the user changed
# since stays as it is. Values that did not survive the reboot (non-persist
# properties) no longer match and are skipped.
restore_properties() {
  [ -f "$1" ] || return 0
  name='' existed='' before='' written=''
  sed -e 's/^[[:space:]]*//' -e 's/^\("[a-z]*"\)[[:space:]]*:[[:space:]]*/\1: /' "$1" | {
    while IFS= read -r line || [ -n "$line" ]; do
      case $line in
        '"name": '*) name=$(json_text "${line#*: }") ;;
        '"existed": '*) existed=${line#*: }; existed=${existed%,} ;;
        '"before": '*) before=$(json_text "${line#*: }") ;;
        '"written": '*) written=$(json_text "${line#*: }") ;;
        '}'*)
          if [ -n "$name" ] && [ "$(getprop "$name")" = "$written" ]; then
            if [ "$existed" = true ]; then
              setprop "$name" "$before"
            elif command -v resetprop >/dev/null 2>&1; then
              resetprop --delete "$name" 2>/dev/null || setprop "$name" ''
            else
              setprop "$name" ''
            fi
            log -t shizuka "uninstall: restored $name" 2>/dev/null
          fi
          name='' existed='' before='' written=''
          ;;
      esac
    done
  }
}

cleanup() {
  restore_properties "$STATE/aptx-properties.json"
  restore_properties "$STATE/qlea-properties.json"
  DSP_CFG=${SHIZUKA_DSP_CFG:-/data/vendor/audio_dsp/aptxble-config.cfg}
  if [ -f "$DSP_CFG" ]; then
    first_line=$(head -n 1 "$DSP_CFG" 2>/dev/null || true)
    case "$first_line" in
      '# shizuka'*) rm -f "$DSP_CFG" ;;
    esac
  fi
  rm -rf "$STATE" "$HAL_DIR"
}

# Root managers run this early in boot, before persistent properties are
# certainly loaded, so wait for boot to complete (setprop then also writes
# persist.* values back to storage). Bluetooth picks the restored values up
# at its next restart. With SHIZUKA_UNINSTALL_NOW (tests) run in the
# foreground.
if [ -n "${SHIZUKA_UNINSTALL_NOW:-}" ]; then
  cleanup
else
  # Detach from the root manager's session so it does not kill us when
  # uninstall.sh returns, and hold the script in argv because the module
  # directory (including $0) is removed right after.
  SCRIPT=$(cat "$0" 2>/dev/null || true)
  if [ -n "$SCRIPT" ]; then
    setsid sh -c 'trap "" HUP; until [ "$(getprop sys.boot_completed)" = "1" ]; do sleep 2; done; SHIZUKA_UNINSTALL_NOW=1 sh -c "$1"' _ "$SCRIPT" </dev/null >/dev/null 2>&1 &
  else
    (
      trap '' HUP
      until [ "$(getprop sys.boot_completed)" = "1" ]; do sleep 2; done
      cleanup
    ) </dev/null >/dev/null 2>&1 &
  fi
fi

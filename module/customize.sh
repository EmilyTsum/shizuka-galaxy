# Shizuka installer (KernelSU / APatch / Magisk). Sourced by the root manager.
# SPDX-License-Identifier: GPL-3.0-or-later

SKIPUNZIP=0

is_ja() {
  case "$(getprop persist.sys.locale)$(getprop ro.product.locale)" in
    ja*) return 0 ;;
  esac
  return 1
}

say() {
  if is_ja; then ui_print "$1"; else ui_print "$2"; fi
}

# The old module (ID s25_aptx_adaptive) patches the same files. Running both
# would stack two sets of mounts, so refuse until it is removed.
OLD=/data/adb/modules/s25_aptx_adaptive
if [ -d "$OLD" ] && [ ! -f "$OLD/remove" ]; then
  say "! 旧版モジュール（s25_aptx_adaptive）が入っています" \
      "! The old module (s25_aptx_adaptive) is installed"
  say "! 旧版を削除して再起動してから、もう一度インストールしてください" \
      "! Remove it, reboot, then install Shizuka again"
  abort ""
fi

# A different module already installed under our ID would be replaced
# silently. Ours always ships the .shizuka-galaxy marker. Until the reboot
# after an install, KernelSU leaves only a placeholder there (module.prop and
# the update flag); that is the install being replaced, not another module.
MODID=${MODID:-shizuka_galaxy}
CUR=/data/adb/modules/$MODID
placeholder() {
  for f in "$CUR"/* "$CUR"/.[!.]*; do
    case "${f##*/}" in module.prop | update | '*' | '.[!.]*') ;; *) return 1 ;; esac
  done
  [ -f "$CUR/update" ]
}
if [ -d "$CUR" ] && [ ! -f "$CUR/.shizuka-galaxy" ] && ! placeholder; then
  say "! 別のモジュールが同じ ID（$MODID）で入っています" \
      "! A different module is already installed with ID $MODID"
  say "! 上書きを避けるため中止しました" \
      "! Aborting so it is not overwritten"
  abort ""
fi

API=${API:-$(getprop ro.build.version.sdk)}
if [ "${API:-0}" -lt 29 ]; then
  abort "! Android 10 or newer is required"
fi

ABI=${ARCH:-$(getprop ro.product.cpu.abi)}
case "$ABI" in
  arm64*) ;;
  *)
    say "! 64-bit ARM (arm64-v8a) 端末のみ対応しています（検出: $ABI）" \
        "! 64-bit ARM (arm64-v8a) device required (found: $ABI)"
    abort ""
    ;;
esac

PLATFORM=$(getprop ro.board.platform)
say "- 端末: $(getprop ro.product.model) / $PLATFORM" \
    "- Device: $(getprop ro.product.model) / $PLATFORM"

# Feature selection, on-device patching and the first-time trial are done by
# the helper after boot, not here: the installer only lays out files.
# tools/deploy-dev.sh sets the same permissions; keep the two in step.
set_perm_recursive "$MODPATH" 0 0 0755 0644
set_perm "$MODPATH/system/bin/shizuka" 0 2000 0755
set_perm "$MODPATH/service.sh" 0 0 0755
set_perm "$MODPATH/action.sh" 0 0 0755
set_perm "$MODPATH/uninstall.sh" 0 0 0755
set_perm "$MODPATH/native/dsplog" 0 0 0700
set_perm "$MODPATH/native/agmlock" 0 0 0700

say "- インストール完了。この時点では何も変更していません" \
    "- Done. Nothing on the phone has been changed yet"
say "- 再起動すると Shizuka アプリが自動で入ります" \
    "- After a reboot the Shizuka app is installed automatically"
say "- アプリを開き、root マネージャーで Shizuka に root 権限を許可してください" \
    "- Open it and allow Shizuka root access in your root manager"
say "- 機能はアプリでオンにします。再起動のたびに「適用」が必要です" \
    "- Turn features on in the app; after each reboot, tap Apply"

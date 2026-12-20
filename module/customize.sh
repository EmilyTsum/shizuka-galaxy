# Shizuka installer (KernelSU / APatch / Magisk). Sourced by the root manager.
# SPDX-License-Identifier: GPL-3.0-or-later

SKIPUNZIP=0

# The old module (ID s25_aptx_adaptive) patches the same files. Running both
# would stack two sets of mounts, so refuse until it is removed.
OLD=/data/adb/modules/s25_aptx_adaptive
if [ -d "$OLD" ] && [ ! -f "$OLD/remove" ]; then
  ui_print "! The old module (s25_aptx_adaptive) is installed"
  ui_print "! Remove it, reboot, then install Shizuka again"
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
  ui_print "! A different module is already installed with ID $MODID"
  ui_print "! Aborting so it is not overwritten"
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
    ui_print "! 64-bit ARM (arm64-v8a) device required (found: $ABI)"
    abort ""
    ;;
esac

PLATFORM=$(getprop ro.board.platform)
ui_print "- Device: $(getprop ro.product.model) / $PLATFORM"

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

ui_print "- Done. Nothing on the phone has been changed yet"
ui_print "- After a reboot the Shizuka app is installed automatically"
ui_print "- Open it and allow Shizuka root access in your root manager"
ui_print "- Turn features on in the app; after each reboot, tap Apply"

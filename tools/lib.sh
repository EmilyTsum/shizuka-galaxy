# Shared helpers for the tools/ scripts. Source it after setting ROOT.
# SPDX-License-Identifier: GPL-3.0-or-later

NDK_VERSION=26.1.10909125

# The NDK: ANDROID_NDK_HOME, else the pinned version under ANDROID_HOME or
# local.properties' sdk.dir. Sets NDK_BIN (clang and LLVM tools) and NDK_CC.
ndk_setup() {
  if [ -z "${ANDROID_NDK_HOME:-}" ]; then
    SDK=${ANDROID_HOME:-$(sed -n 's/^sdk.dir=//p' "$ROOT/local.properties" 2>/dev/null || true)}
    ANDROID_NDK_HOME=$SDK/ndk/$NDK_VERSION
  fi
  NDK_BIN=$(echo "$ANDROID_NDK_HOME"/toolchains/llvm/prebuilt/*/bin)
  NDK_CC=$NDK_BIN/aarch64-linux-android34-clang
  [ -x "$NDK_CC" ] || { echo "NDK clang not found: $NDK_CC (set ANDROID_NDK_HOME or sdk.dir)" >&2; exit 1; }
}

# The app's versionName / versionCode, which the module ZIP also carries.
app_version() { sed -n 's/.*versionName = "\(.*\)".*/\1/p' "$ROOT/app/build.gradle.kts"; }
app_version_code() { sed -n 's/.*versionCode = \([0-9]*\).*/\1/p' "$ROOT/app/build.gradle.kts"; }

# Where tools/build-module.sh puts the ZIP.
module_zip() { echo "$ROOT/out/shizuka-galaxy-$(app_version).zip"; }

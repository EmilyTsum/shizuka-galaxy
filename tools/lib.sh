# Shared helpers for the tools/ scripts. Source it after setting ROOT.
# SPDX-License-Identifier: GPL-3.0-or-later

NDK_VERSION=26.1.10909125

die() {
  echo "$*" >&2
  exit 1
}

# The NDK: ANDROID_NDK_HOME, else the pinned version under ANDROID_HOME,
# ANDROID_SDK_ROOT, or local.properties' sdk.dir. Sets NDK_BIN and NDK_CC.
ndk_setup() {
  if [ -z "${ANDROID_NDK_HOME:-}" ]; then
    SDK=${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}
    if [ -z "$SDK" ] && [ -f "$ROOT/local.properties" ]; then
      SDK=$(sed -n 's/^sdk\.dir=//p' "$ROOT/local.properties" | tr -d '\r' | head -n 1)
    fi
    [ -n "$SDK" ] || die "Android SDK not found (set ANDROID_NDK_HOME, ANDROID_HOME, ANDROID_SDK_ROOT, or sdk.dir in local.properties)"
    ANDROID_NDK_HOME=$SDK/ndk/$NDK_VERSION
  fi
  NDK_BIN=""
  for _d in "$ANDROID_NDK_HOME"/toolchains/llvm/prebuilt/*/bin; do
    if [ -d "$_d" ]; then
      NDK_BIN=$_d
      break
    fi
  done
  [ -n "$NDK_BIN" ] || die "NDK prebuilt toolchain not found under $ANDROID_NDK_HOME"
  NDK_CC=$NDK_BIN/aarch64-linux-android34-clang
  [ -x "$NDK_CC" ] || die "NDK clang not found: $NDK_CC (install NDK $NDK_VERSION or set ANDROID_NDK_HOME)"
}

# The app's versionName / versionCode, which the module ZIP also carries.
app_version() { sed -n 's/^[[:space:]]*versionName = "\([^"]*\)".*/\1/p' "$ROOT/app/build.gradle.kts" | head -n 1; }
app_version_code() { sed -n 's/^[[:space:]]*versionCode = \([0-9][0-9]*\).*/\1/p' "$ROOT/app/build.gradle.kts" | head -n 1; }

# Short commit hash (+ -dirty when modified) and UTC timestamp, or "unknown" outside git.
module_build_id() {
  if git -C "$ROOT" rev-parse --is-inside-work-tree >/dev/null 2>&1; then
    rev=$(git -C "$ROOT" rev-parse --short HEAD 2>/dev/null || echo unknown)
    dirty=''
    git -C "$ROOT" diff --quiet HEAD 2>/dev/null || dirty='-dirty'
    echo "${rev}${dirty} $(date -u +%Y-%m-%dT%H:%MZ)"
  else
    echo "unknown $(date -u +%Y-%m-%dT%H:%MZ)"
  fi
}

# Where tools/build-module.sh puts the ZIP.
module_zip() { echo "$ROOT/out/shizuka-galaxy-$(app_version).zip"; }

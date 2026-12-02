#!/bin/sh
# Builds the aptX payloads (native/aptx) in the pinned container into build/native.
#   tools/build-aptx.sh                 build
#   tools/build-aptx.sh extract DIR     fill the profile's stock bytes from stock files in DIR
# SPDX-License-Identifier: GPL-3.0-or-later
set -eu

ROOT=$(cd "$(dirname "$0")/.." && pwd)
NDK_VERSION=26.1.10909125
PROFILE=${SHIZUKA_PROFILE:-samsung-sm-s931z-dzif}
IMAGE=shizuka-galaxy-aptx:clang18

if [ -z "${ANDROID_NDK_HOME:-}" ]; then
  SDK=${ANDROID_HOME:-$(sed -n 's/^sdk.dir=//p' "$ROOT/local.properties" 2>/dev/null || true)}
  ANDROID_NDK_HOME=$SDK/ndk/$NDK_VERSION
fi
SYSROOT=$(echo "$ANDROID_NDK_HOME"/toolchains/llvm/prebuilt/*/sysroot)
[ -d "$SYSROOT" ] || { echo "NDK sysroot not found: $SYSROOT" >&2; exit 1; }

docker image inspect "$IMAGE" >/dev/null 2>&1 || docker build -q -t "$IMAGE" "$ROOT/tools/aptx" >/dev/null

run() {
  docker run --rm -w /w -v "$ROOT:/w" -v "$SYSROOT:/ndk-sysroot:ro" "$@"
}

case "${1:-build}" in
  extract)
    STOCK=$(cd "$2" && pwd)
    run -v "$STOCK:/stock:ro" "$IMAGE" python3 tools/aptx/build.py extract "profiles/$PROFILE/aptx.json" /stock
    ;;
  build)
    mkdir -p "$ROOT/build/native"
    run "$IMAGE" python3 tools/aptx/build.py build "profiles/$PROFILE/aptx.json" build/native
    ;;
  *) echo "usage: $0 [build | extract STOCK_DIR]" >&2; exit 2 ;;
esac

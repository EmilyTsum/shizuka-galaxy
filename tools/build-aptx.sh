#!/bin/sh
# Builds the aptX payloads (native/aptx) in the pinned container into build/native.
#   tools/build-aptx.sh                 build
#   tools/build-aptx.sh extract DIR     fill the profile's stock bytes from stock files in DIR
# SPDX-License-Identifier: GPL-3.0-or-later
set -eu

ROOT=$(cd "$(dirname "$0")/.." && pwd)
PROFILE=${SHIZUKA_PROFILE:-samsung-sm-s931z-dzif}
DOCKERFILE_HASH=$( (sha256sum "$ROOT/tools/aptx/Dockerfile" 2>/dev/null || shasum -a 256 "$ROOT/tools/aptx/Dockerfile") | cut -c1-12 )
IMAGE=shizuka-galaxy-aptx:clang18-$DOCKERFILE_HASH

. "$ROOT/tools/lib.sh"
ndk_setup
SYSROOT=${NDK_BIN%/bin}/sysroot
[ -d "$SYSROOT" ] || die "NDK sysroot not found: $SYSROOT"

docker image inspect "$IMAGE" >/dev/null 2>&1 || docker build -q -t "$IMAGE" "$ROOT/tools/aptx" >/dev/null

run() {
  docker run --rm -u "$(id -u):$(id -g)" -w /w -v "$ROOT:/w" -v "$SYSROOT:/ndk-sysroot:ro" "$@"
}

case "${1:-build}" in
  extract)
    [ "$#" -eq 2 ] || { echo "usage: $0 extract STOCK_DIR" >&2; exit 2; }
    STOCK=$(cd "$2" && pwd)
    run -v "$STOCK:/stock:ro" "$IMAGE" python3 tools/aptx/build.py extract "profiles/$PROFILE/aptx.json" /stock
    ;;
  build)
    [ "$#" -le 1 ] || { echo "usage: $0 [build | extract STOCK_DIR]" >&2; exit 2; }
    mkdir -p "$ROOT/build/native"
    run "$IMAGE" python3 tools/aptx/build.py build "profiles/$PROFILE/aptx.json" build/native
    ;;
  *) echo "usage: $0 [build | extract STOCK_DIR]" >&2; exit 2 ;;
esac

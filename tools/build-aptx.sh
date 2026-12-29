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
    [ "$#" -le 1 ] || { echo "usage: $0 [build | build-all | extract STOCK_DIR]" >&2; exit 2; }
    mkdir -p "$ROOT/build/native"
    run "$IMAGE" python3 tools/aptx/build.py build "profiles/$PROFILE/aptx.json" build/native
    ;;
  build-all)
    [ "$#" -eq 1 ] || { echo "usage: $0 build-all" >&2; exit 2; }
    rm -rf "$ROOT/build/native/aptx"
    mkdir -p "$ROOT/build/native/aptx"
    run "$IMAGE" sh -eu -c '
      for f in profiles/*/aptx.json; do
        id=$(basename "$(dirname "$f")")
        mkdir -p "build/native/aptx/$id"
        python3 tools/aptx/build.py build "$f" "build/native/aptx/$id"
      done
    '
    # Keep default profile at build/native/aptx.json for legacy paths and host unit tests.
    rm -f "$ROOT/build/native/aptx.json" "$ROOT/build/native"/aptx-*.elf
    cp "$ROOT/build/native/aptx/$PROFILE/aptx.json" "$ROOT/build/native/aptx/$PROFILE"/aptx-*.elf "$ROOT/build/native/"
    ;;
  *) echo "usage: $0 [build | build-all | extract STOCK_DIR]" >&2; exit 2 ;;
esac

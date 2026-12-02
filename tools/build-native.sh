#!/bin/sh
# Builds the quality lock payload (native/qlock) into build/native/qlock.elf
# and the DSP log reader (native/dsplog) into build/native/dsplog.
# SPDX-License-Identifier: GPL-3.0-or-later
set -eu

ROOT=$(cd "$(dirname "$0")/.." && pwd)
NDK_VERSION=26.1.10909125

if [ -z "${ANDROID_NDK_HOME:-}" ]; then
  SDK=${ANDROID_HOME:-$(sed -n 's/^sdk.dir=//p' "$ROOT/local.properties" 2>/dev/null || true)}
  ANDROID_NDK_HOME=$SDK/ndk/$NDK_VERSION
fi
BIN=$(echo "$ANDROID_NDK_HOME"/toolchains/llvm/prebuilt/*/bin)
CC=$BIN/aarch64-linux-android34-clang
[ -x "$CC" ] || { echo "NDK clang not found: $CC" >&2; exit 1; }

SRC=$ROOT/native/qlock
OUT=$ROOT/build/native
mkdir -p "$OUT"

CFLAGS="-std=c11 -O2 -Wall -Wextra -Werror -ffreestanding -fno-builtin \
  -fno-stack-protector -fno-unwind-tables -fno-asynchronous-unwind-tables \
  -fvisibility=hidden -fPIC -mbranch-protection=standard -mno-outline-atomics"

for src in qlock.c control_ack.c gateways.S; do
  # shellcheck disable=SC2086
  "$CC" $CFLAGS -I"$SRC" -c "$SRC/$src" -o "$OUT/${src%.*}.o"
done

"$CC" -nostdlib -static "$OUT/qlock.o" "$OUT/control_ack.o" "$OUT/gateways.o" \
  -Wl,-T,"$SRC/qlock.ld" -Wl,--no-undefined -Wl,--build-id=none \
  -Wl,-z,max-page-size=16384 -o "$OUT/qlock.elf"

# The patcher relies on: no relocations, exactly RX + RW PT_LOAD.
READELF=$BIN/llvm-readelf
if [ -n "$("$READELF" -r "$OUT/qlock.elf" | grep -E '^ *[0-9a-f]{16} ' || true)" ]; then
  echo "payload has relocations" >&2; exit 1
fi
LOADS=$("$READELF" -lW "$OUT/qlock.elf" | grep -E '^ *LOAD ' | sed -E 's/.* (R E|RW ) +0x4000$/\1/' | tr '\n' '|')
[ "$LOADS" = "R E|RW |" ] || { echo "unexpected LOAD segments: $LOADS" >&2; exit 1; }

# The DSP log reader is an ordinary static executable run by the helper.
"$CC" -std=c11 -O2 -Wall -Wextra -Werror -static -s "$ROOT/native/dsplog/dsplog.c" -o "$OUT/dsplog"

# The live AGM level updater dlopens /vendor/lib64/libagmclient.so at runtime.
"$CC" -std=c11 -O2 -Wall -Wextra -Werror -s "$ROOT/native/agmlock/agmlock.c" -ldl -o "$OUT/agmlock"

echo "$OUT/qlock.elf"
echo "$OUT/dsplog"
echo "$OUT/agmlock"

#!/bin/sh
# Builds the NDK parts into build/native: the quality lock payload
# (native/qlock -> qlock.elf), the DSP log reader (native/dsplog -> dsplog)
# and the live AGM level updater (native/agmlock -> agmlock).
# SPDX-License-Identifier: GPL-3.0-or-later
set -eu

ROOT=$(cd "$(dirname "$0")/.." && pwd)
. "$ROOT/tools/lib.sh"
ndk_setup
BIN=$NDK_BIN
CC=$NDK_CC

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
LOADS=$("$READELF" -lW "$OUT/qlock.elf" | { grep -E '^ *LOAD ' || true; } | sed -E 's/.* (R E|RW ) +0x4000$/\1/' | tr '\n' '|')
[ "$LOADS" = "R E|RW |" ] || { echo "unexpected LOAD segments: $LOADS" >&2; exit 1; }

# The DSP log reader is an ordinary static executable run by the helper.
"$CC" -std=c11 -O2 -Wall -Wextra -Werror -static -s "$ROOT/native/dsplog/dsplog.c" -o "$OUT/dsplog"

# The live AGM level updater dlopens /vendor/lib64/libagmclient.so at runtime.
"$CC" -std=c11 -O2 -Wall -Wextra -Werror -s "$ROOT/native/agmlock/agmlock.c" -ldl -o "$OUT/agmlock"

echo "$OUT/qlock.elf"
echo "$OUT/dsplog"
echo "$OUT/agmlock"

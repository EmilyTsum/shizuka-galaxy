#!/bin/sh
# Builds the QLEA V2 assembly hooks (native/qlea/samsung-dzif/) using NDK clang/lld
# and verifies byte-for-byte parity against profiles/samsung-sm-s931z-dzif/qlea.json.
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
LD=$BIN/ld.lld
OBJCOPY=$BIN/llvm-objcopy
[ -x "$CC" ] || { echo "NDK clang not found: $CC" >&2; exit 1; }

SRC=$ROOT/native/qlea/samsung-dzif
OUT=$ROOT/build/native/qlea
mkdir -p "$OUT"

"$CC" -march=armv8.3-a -c "$SRC/btao_hook.S" -o "$OUT/btao_hook.o"
"$LD" -e hook_btao_fmt_6 -T "$SRC/btao.ld" "$OUT/btao_hook.o" -o "$OUT/btao_hook.elf"
"$OBJCOPY" -O binary "$OUT/btao_hook.elf" "$OUT/btao_hook.bin"

"$CC" -march=armv8.3-a -c "$SRC/btjni_hook.S" -o "$OUT/btjni_hook.o"
"$LD" -e hook_get_core_cfg -T "$SRC/btjni.ld" "$OUT/btjni_hook.o" -o "$OUT/btjni_hook.elf"
"$OBJCOPY" -O binary "$OUT/btjni_hook.elf" "$OUT/btjni_hook.bin"

python3 - "$ROOT/profiles/samsung-sm-s931z-dzif/qlea.json" "$OUT/btao_hook.bin" "$OUT/btjni_hook.bin" <<'EOF'
import json, sys

q = json.load(open(sys.argv[1]))
btao_built = open(sys.argv[2], "rb").read()
btjni_built = open(sys.argv[3], "rb").read()

btao_json = bytes.fromhex(q["btao"]["edits"][-1]["after"])
btjni_json = bytes.fromhex(q["jni"]["edits"][-1]["after"])

if btao_built != btao_json:
    raise SystemExit(f"btao cave mismatch: built {len(btao_built)} B vs profile {len(btao_json)} B")
if btjni_built != btjni_json:
    raise SystemExit(f"btjni cave mismatch: built {len(btjni_built)} B vs profile {len(btjni_json)} B")
print(f"OK: btao ({len(btao_built)} B) and btjni ({len(btjni_built)} B) match qlea.json byte-for-byte")
EOF

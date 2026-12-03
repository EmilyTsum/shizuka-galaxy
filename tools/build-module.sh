#!/bin/sh
# Builds the app and packs the flashable module ZIP into out/.
# SPDX-License-Identifier: GPL-3.0-or-later
set -eu

ROOT=$(cd "$(dirname "$0")/.." && pwd)
cd "$ROOT"

./gradlew --quiet :app:assembleRelease
tools/build-native.sh >/dev/null
tools/build-aptx.sh >/dev/null

APK=app/build/outputs/apk/release/app-release.apk
VERSION=$(sed -n 's/.*versionName = "\(.*\)".*/\1/p' app/build.gradle.kts)
VERSION_CODE=$(sed -n 's/.*versionCode = \([0-9]*\).*/\1/p' app/build.gradle.kts)

STAGE=build/module
rm -rf "$STAGE"
mkdir -p "$STAGE/META-INF/com/google/android" out
cp -R module/. "$STAGE/"
cp "$APK" "$STAGE/shizuka.apk"
mkdir -p "$STAGE/native"
cp build/native/qlock.elf "$STAGE/native/qlock.elf"
cp build/native/dsplog "$STAGE/native/dsplog"
cp build/native/agmlock "$STAGE/native/agmlock"
cp build/native/aptx.json build/native/aptx-*.elf "$STAGE/native/"
cp -R profiles "$STAGE/profiles"
rm -f "$STAGE/profiles/README.md"
# Which commit (and when) this ZIP came from, so `shizuka status` and the
# boot log show when an older module has replaced a newer one.
BUILD="$(git rev-parse --short HEAD 2>/dev/null || echo unknown)$(git diff --quiet HEAD 2>/dev/null || echo -dirty) $(date -u +%Y-%m-%dT%H:%MZ)"
sed -i.bak -e "s/@VERSION@/$VERSION/" -e "s/@VERSION_CODE@/$VERSION_CODE/" -e "s/@BUILD@/$BUILD/" "$STAGE/module.prop"
rm "$STAGE/module.prop.bak"
cp tools/magisk/update-binary "$STAGE/META-INF/com/google/android/update-binary"
echo "#MAGISK" >"$STAGE/META-INF/com/google/android/updater-script"

OUT="$ROOT/out/shizuka-galaxy-$VERSION.zip"
rm -f "$OUT"
(cd "$STAGE" && zip -qr -X "$OUT" .)
echo "$OUT"

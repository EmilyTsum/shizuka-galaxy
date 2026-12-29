#!/bin/sh
# Builds the app and packs the flashable module ZIP into out/.
# SPDX-License-Identifier: GPL-3.0-or-later
set -eu

ROOT=$(cd "$(dirname "$0")/.." && pwd)
cd "$ROOT"

. tools/lib.sh

rm -rf build/native/aptx build/native/aptx.json build/native/aptx-*.elf
./gradlew --quiet :app:assembleRelease
tools/build-native.sh >/dev/null
tools/build-aptx.sh build-all >/dev/null
# The LE Audio hooks ship inside profiles/*/qlea.json; check they still match
# their sources (nothing from this goes into the ZIP).
tools/build-qlea.sh >/dev/null

APK=app/build/outputs/apk/release/app-release.apk
VERSION=$(app_version)
VERSION_CODE=$(app_version_code)
[ -n "$VERSION" ] || die "could not read versionName from app/build.gradle.kts"
[ -n "$VERSION_CODE" ] || die "could not read versionCode from app/build.gradle.kts"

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
for d in build/native/aptx/*; do
  [ -d "$d" ] || continue
  id=$(basename "$d")
  mkdir -p "$STAGE/native/aptx/$id"
  cp "$d/aptx.json" "$d"/aptx-*.elf "$STAGE/native/aptx/$id/"
done
cp -R profiles "$STAGE/profiles"
rm -f "$STAGE/profiles/README.md"
# Which commit (and when) this ZIP came from, so `shizuka status` and the
# boot log show when an older module has replaced a newer one.
BUILD=$(module_build_id)
sed -i.bak -e "s|@VERSION@|$VERSION|" -e "s|@VERSION_CODE@|$VERSION_CODE|" -e "s|@BUILD@|$BUILD|" "$STAGE/module.prop"
rm "$STAGE/module.prop.bak"
cp tools/magisk/update-binary "$STAGE/META-INF/com/google/android/update-binary"
echo "#MAGISK" >"$STAGE/META-INF/com/google/android/updater-script"

OUT=$(module_zip)
rm -f "$OUT"
(cd "$STAGE" && zip -qr -X "$OUT" .)
echo "$OUT"

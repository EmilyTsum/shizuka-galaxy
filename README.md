# Shizuka

Snapdragon 版 Galaxy で aptX Adaptive / aptX Lossless を有効にし、エンコーダの品質を固定する root モジュール（`shizuka_galaxy`）と操作アプリ

開発中でリリースはまだありません。設計メモは [docs/design-decisions.md](docs/design-decisions.md) にあります。

KernelSU / APatch / Magisk 向けで、今のプロファイルは Galaxy S25（SM-S931Z / DZIF）のみ。ベンダーのバイナリは再配布せず、インストール時に端末上でパッチを当てます。

## ビルド

Android SDK（`local.properties` の `sdk.dir` か `ANDROID_HOME`）、SDK 配下の NDK `26.1.10909125`（別の場所なら `ANDROID_NDK_HOME`）、JDK 17、Docker、`zip` が必要です。

```bash
tools/build-module.sh
```

`out/shizuka-galaxy-<version>.zip` ができます。

## ライセンス

GPL-3.0-or-later（[LICENSE](LICENSE)）。アプリの UI に使っている OneUIProject は MIT / Apache-2.0 です。

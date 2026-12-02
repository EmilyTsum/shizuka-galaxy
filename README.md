# Shizuka

aptX Adaptive が無効化された Snapdragon 版 Galaxy で、aptX Adaptive / aptX Lossless を使えるようにし、
エンコーダの品質を固定する root モジュール＋操作アプリです。

> **開発中**: まだ動くリリースはありません。設計は [docs/design-decisions.md](docs/design-decisions.md) を参照。

## 構成

| ディレクトリ | 中身 |
|---|---|
| `app/` | Android アプリ（Kotlin＋OneUI）。同じ APK を root ヘルパーと CLI も `app_process` で使う |
| `module/` | KernelSU / APatch / Magisk 用モジュール（ID `shizuka_galaxy`） |
| `native/` | オーディオ HAL 側のフック（`libar-gsl.so` の acdb フックと品質固定） |
| `profiles/` | 機種ごとのパッチ定義（バイトパターン＋置換、検証済みハッシュ） |
| `tools/` | ビルドとパッケージングのスクリプト |
| `docs/` | 設計と実機検証の記録 |

ZIP にはパッチ定義だけを入れ、ベンダーのバイナリは再配布しません。パッチは端末上で当てます。

## ビルド

```bash
tools/build-module.sh
```

`out/shizuka-galaxy-<version>.zip` ができます。Android SDK の場所は `local.properties` の `sdk.dir` か `ANDROID_HOME` で指定します。

## ライセンス

GPL-3.0-or-later（[LICENSE](LICENSE)）。OneUI デザインライブラリ（OneUIProject）は MIT / Apache-2.0 です。

---

# Shizuka (English)

A root module and companion app for Snapdragon Galaxy phones where aptX Adaptive is disabled.
It enables aptX Adaptive / aptX Lossless and can lock the encoder quality level.

> **Work in progress**: there is no working release yet. See [docs/design-decisions.md](docs/design-decisions.md) (Japanese).

- `app/`: Android app (Kotlin + OneUI). The same APK also runs the root helper and the CLI through `app_process`.
- `module/`: KernelSU / APatch / Magisk module (ID `shizuka_galaxy`).
- `native/`: audio HAL hook (acdb hook in `libar-gsl.so` and the quality lock).
- `profiles/`: per-device patch definitions (byte patterns + replacements, verified hashes).
- `tools/`: build and packaging scripts.

The ZIP carries patch definitions only. Vendor binaries are never redistributed; patches are applied on the device.

License: GPL-3.0-or-later.

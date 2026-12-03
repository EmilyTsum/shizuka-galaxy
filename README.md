# Shizuka

aptX Adaptive が無効化された Snapdragon 版 Galaxy で、aptX Adaptive / aptX Lossless（A2DP）と
aptX Adaptive LE（LE Audio）を使えるようにし、エンコーダの品質を固定する root モジュール＋操作アプリです。

> **開発中**: まだ動くリリースはありません。設計は [docs/design-decisions.md](docs/design-decisions.md) を参照。

## 機能

機能ごとにアプリでオン／オフします。初めてオンにするときは試用として適用され、確定しなければ自動で元に戻ります。

| 機能 | 内容 |
|---|---|
| aptX Adaptive | A2DP で aptX Adaptive（最大 96 kHz / 24 bit）と aptX Lossless を使えるようにする |
| 品質固定 | A2DP の aptX Adaptive の品質レベルをイヤホン×モードごとに固定する |
| コントローラのファームウェア | 同じチップ向けの新しい Bluetooth ファームウェアに差し替える（QHS も有効になる） |
| QHS | 純正ファームウェアのまま QHS（コントローラの高速リンク）だけを有効にする |
| aptX Adaptive LE | LE Audio で aptX Adaptive（48 kHz Lossless・96 kHz）を使えるようにする。品質は「自動・QHS 5 まで」などから選ぶ |

ほかに、LE Audio / A2DP を切り替えるクイック設定タイル、再生中のステータス通知、同じ操作ができる CLI（`shizuka help`）があります。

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

### 開発中の実機への反映

モジュールを一度入れた端末には、再起動なしで次のように反映します。

```bash
tools/deploy-dev.sh
```

ZIP をビルドしてモジュールのフォルダを丸ごと置き換え、アプリを入れ、helper を再起動します。

アプリだけを `adb install` したり、`shizuka.apk` や `native/` を手でモジュールにコピーしたりしないでください。次の起動で `service.sh` がモジュール側の APK を入れ直します。また、root マネージャーで ZIP を入れて再起動を待っている間は、その ZIP が次の起動でモジュールを丸ごと置き換えます。`deploy-dev.sh` はこの再起動待ちの ZIP も消します。

`shizuka status` の `module` 行には、ビルド元のコミットと日時が出ます。再起動待ちの ZIP がある間は警告も出ます。

## ライセンス

GPL-3.0-or-later（[LICENSE](LICENSE)）。OneUI デザインライブラリ（OneUIProject）は MIT / Apache-2.0 です。

---

# Shizuka (English)

A root module and companion app for Snapdragon Galaxy phones where aptX Adaptive is disabled.
It enables aptX Adaptive / aptX Lossless over A2DP and aptX Adaptive LE over LE Audio, and can lock the encoder quality level.

Features (each turned on and off in the app; the first time runs as a trial that is undone unless you keep it):
aptX Adaptive, quality lock (A2DP, per earbuds and mode), controller firmware (newer Bluetooth firmware for the same chip, with QHS),
QHS alone, and aptX Adaptive LE (48 kHz Lossless and 96 kHz over LE Audio, with a quality setting).
Also a quick settings tile to switch between LE Audio and A2DP, a playback status notification, and a CLI (`shizuka help`).

> **Work in progress**: there is no working release yet. See [docs/design-decisions.md](docs/design-decisions.md) (Japanese).

- `app/`: Android app (Kotlin + OneUI). The same APK also runs the root helper and the CLI through `app_process`.
- `module/`: KernelSU / APatch / Magisk module (ID `shizuka_galaxy`).
- `native/`: audio HAL hook (acdb hook in `libar-gsl.so` and the quality lock).
- `profiles/`: per-device patch definitions (byte patterns + replacements, verified hashes).
- `tools/`: build and packaging scripts.

The ZIP carries patch definitions only. Vendor binaries are never redistributed; patches are applied on the device.

License: GPL-3.0-or-later.

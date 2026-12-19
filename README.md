# Shizuka

aptX Adaptive が無効化された Snapdragon 版 Galaxy で、aptX Adaptive / aptX Lossless（A2DP）と
aptX Adaptive LE（LE Audio）を使えるようにし、エンコーダの品質を固定する root モジュール＋操作アプリです。

開発中でリリースはまだありません。設計メモは [docs/design-decisions.md](docs/design-decisions.md)、他機種での対応・診断手順は [docs/adding-a-device.md](docs/adding-a-device.md) にあります。

## 対応機種

実機検証済みは Galaxy S25（`SM-S931Z`）ですが、**他の Snapdragon 版 Samsung Galaxy（S23 / S24 / S25 Ultra / Z Fold / Z Flip / Tab S 等）** でも、専用プロファイルがなければ汎用プロファイル（`samsung-qcom-generic`）へ自動フォールバックし、端末上のバイナリを動的解析してパッチを移植します（`shizuka dev probe` で事前に互換性を診断可能）。詳しくは [docs/adding-a-device.md](docs/adding-a-device.md) を参照してください。

## 機能

機能ごとにアプリでオン／オフします。初めてオンにするときは試用として適用され、確定しなければ自動で元に戻ります。

| 機能 | 内容 |
|---|---|
| aptX Adaptive | A2DP で aptX Adaptive（最大 96 kHz / 24 bit）・aptX Lossless・aptX HD を使えるようにする |
| 品質固定 | A2DP の aptX Adaptive の品質レベルをイヤホン×モードごとに固定する |
| コントローラのファームウェア | 同じチップ向けの新しい Bluetooth ファームウェアに差し替える（QHS も有効になる） |
| QHS | 純正ファームウェアのまま QHS（コントローラの高速リンク）だけを有効にする |
| aptX Adaptive LE | LE Audio で aptX Adaptive（48 kHz Lossless・96 kHz）や低遅延ゲームモード（LC3 7.5 ms、`lc3_ll`）を使えるようにする。品質（QHS 3〜6 の自動／固定）、伝送遅延（標準 ~104 ms・バランス ~74 ms・低遅延 ~29 ms・超低遅延 ~14 ms）、CIS の再確立（`shizuka qlea restart`）を Bluetooth 再起動なしで切り替えられる |

ほかに、LE Audio / A2DP を切り替えるクイック設定タイル、再生中のステータス通知、同じ操作ができる CLI（`shizuka help`）があります。

## 構成

| ディレクトリ | 中身 |
|---|---|
| `app/` | Android アプリ（Kotlin＋OneUI）。同じ APK を root ヘルパーと CLI も `app_process` で使う |
| `module/` | KernelSU / APatch / Magisk 用モジュール（ID `shizuka_galaxy`） |
| `native/` | 端末上で純正ライブラリに追加するペイロード（品質固定・aptX・aptX Adaptive LE）とヘルパー用の小さなツール |
| `profiles/` | 機種ごとのパッチ定義（バイトパターン＋置換、検証済みハッシュ） |
| `tools/` | ビルドとパッケージングのスクリプト |
| `docs/` | 設計と実機検証の記録 |

ZIP にはパッチ定義だけを入れ、ベンダーのバイナリは再配布しません。パッチは端末上で当てます。

## インストールと動作

1. root マネージャー（KernelSU / APatch / Magisk）でモジュール ZIP を入れて再起動します。インストールの時点では端末に何も変更を加えません。
2. 起動後、モジュールが Shizuka アプリを自動で入れ、root のヘルパーを起動します。
3. アプリを開き、root マネージャーで Shizuka に root 権限を許可します（KernelSU / APatch はマネージャーのスーパーユーザー画面）。通知の権限はモジュールが付けます。
4. 機能をアプリでオンにします。初回は試用で、確定しなければ数分で元に戻ります。
5. 再起動したあとは、オンの機能も「未適用」で待ちます。通知・アプリの「適用」・`shizuka apply` で適用します（起動時に自動では適用しません）。

モジュールを削除すると、次の起動の完了後に、機能が変えたシステムプロパティ（aptX の `persist.*` など）を元に戻し、状態フォルダ（`/data/adb/shizuka_galaxy`）を消します。Bluetooth は次に再起動したときに元の値を読みます。アプリは別にアンインストールしてください。

## ビルド

Android SDK（`local.properties` の `sdk.dir` か `ANDROID_HOME`）、SDK 配下の NDK `26.1.10909125`（別の場所なら `ANDROID_NDK_HOME`）、JDK 17、Docker、`zip` が必要です。

```bash
tools/build-module.sh
```

`out/shizuka-galaxy-<version>.zip` ができます（Gradle 8.10 は JDK 17 または 21 が必要で、JDK 27 では動きません）。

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
aptX Adaptive (including aptX Lossless and aptX HD), quality lock (A2DP, per earbuds and mode), controller firmware (newer Bluetooth firmware for the same chip, with QHS),
QHS alone, and aptX Adaptive LE (48 kHz Lossless and 96 kHz over LE Audio, with QHS quality profiles, 4-step transport latency — ~104 / 74 / 29 / 14 ms — manual CIS reopen via `shizuka qlea restart`, and a low-latency LC3 7.5 ms `lc3_ll` game mode).
Also a quick settings tile to switch between LE Audio and A2DP, a playback status notification, and a CLI (`shizuka help`).

> **Work in progress**: there is no working release yet. See [docs/design-decisions.md](docs/design-decisions.md) (Japanese) and [docs/adding-a-device.md](docs/adding-a-device.md) (multi-device support & `shizuka dev probe`).

Verified on Galaxy S25 (`SM-S931Z`), and designed to auto-port across other Snapdragon Samsung Galaxy devices via `samsung-qcom-generic` dynamic binary/NVM analysis (`AptxPort`, `GslAnalyzer`, `BtaoQleaPatcher`, `QleaJniPatcher`, and `QualcommBtSoc`).

- `app/`: Android app (Kotlin + OneUI). The same APK also runs the root helper and the CLI through `app_process`.
- `module/`: KernelSU / APatch / Magisk module (ID `shizuka_galaxy`).
- `native/`: payloads added to stock libraries on the device (quality lock, aptX, aptX Adaptive LE) and small tools the helper runs.
- `profiles/`: per-device patch definitions (byte patterns + replacements, verified hashes).
- `tools/`: build and packaging scripts.

Install: flash the ZIP in KernelSU / APatch / Magisk and reboot (the installer changes nothing on the phone).
After boot the module installs the app and starts the root helper. Open the app and allow it root access in your root manager.
After each reboot, features that are on wait for Apply (notification, the app, or `shizuka apply`); nothing is applied automatically at boot.

The ZIP carries patch definitions only. Vendor binaries are never redistributed; patches are applied on the device.

License: GPL-3.0-or-later.

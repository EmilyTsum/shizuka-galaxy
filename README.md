# Shizuka

Snapdragon 版 Galaxy で aptX Adaptive / aptX Lossless（A2DP）および aptX Adaptive LE（LE Audio）を有効化し、エンコーダ品質を固定する root モジュール＋操作アプリです。

> 開発中のためリリースはまだありません。他機種での対応・診断手順は [docs/adding-a-device.md](docs/adding-a-device.md) を参照してください。

## 対応機種

実機検証済みは Galaxy S25（`SM-S931Z`）。専用プロファイルがない他の Snapdragon 版 Galaxy でも `samsung-qcom-generic` へ自動フォールバックし、端末上で動的解析してパッチを移植します（`shizuka dev probe` で互換性を事前確認可能。詳細は [docs/adding-a-device.md](docs/adding-a-device.md)）。

## 機能

各機能はアプリで個別にオン／オフできます（初回は試用モードで適用され、確定しなければ自動で戻ります）。

- **aptX Adaptive**: A2DP で aptX Adaptive（最大 96 kHz / 24 bit）・aptX Lossless・aptX HD を有効化
- **品質固定**: A2DP の aptX Adaptive の品質レベルをイヤホン×モードごとに固定
- **コントローラのファームウェア**: 同一チップ向けの新しい Bluetooth ファームウェアに差し替え（QHS も有効化）
- **QHS**: 純正ファームウェアのまま QHS（高速リンク）のみ有効化
- **aptX Adaptive LE**: LE Audio で aptX Adaptive（48 kHz Lossless・96 kHz）および低遅延ゲームモード（LC3 7.5 ms、`lc3_ll`）を有効化。品質（QHS 3〜6 の自動／固定）、4 段階の伝送遅延（約 104 / 74 / 29 / 14 ms）、CIS の再確立（`shizuka qlea restart`）を Bluetooth 再起動なしで切り替え可能

ほかに LE Audio / A2DP 切り替え用クイック設定タイル、再生中ステータス通知、CLI（`shizuka help`）を備えています。

## インストール

1. KernelSU / APatch / Magisk でモジュール ZIP をインストールし、再起動します。
2. 起動後にアプリが自動導入されるので、root マネージャーで Shizuka に root 権限を許可します。
3. アプリから必要な機能をオンにします（初回は試用となり、確定しなければ自動で元に戻ります）。
4. 再起動後は自動適用されません。通知・アプリの「適用」・`shizuka apply` のいずれかで適用してください。

ZIP にはパッチ定義のみを含み、端末上で純正ファイルにパッチを当てます。アンインストール後の再起動時に変更したシステムプロパティと状態フォルダは元に戻ります（アプリは別途アンインストール）。

## ビルド

Android SDK・NDK `26.1.10909125`・JDK 17 または 21・Docker・`zip` が必要です。

```bash
tools/build-module.sh
```

`out/shizuka-galaxy-<version>.zip` が生成されます。

## 免責事項

- root 権限でシステムを改変するため、**自己責任**で利用してください。
- Samsung / Qualcomm / Xiaomi 等とは無関係の非公式プロジェクトです。
- ベンダーのバイナリやファームウェアは再配布しません。

## ライセンス

GPL-3.0-or-later（[LICENSE](LICENSE)）。OneUI デザインライブラリ（OneUIProject）は MIT / Apache-2.0 です。

---

# Shizuka (English)

A root module and companion app for Snapdragon Galaxy devices that enables aptX Adaptive / Lossless (A2DP) and aptX Adaptive LE (LE Audio), with per-earbud encoder quality locking.

> **Work in progress**: no release is available yet. See [docs/adding-a-device.md](docs/adding-a-device.md) for multi-device support and `shizuka dev probe`.

## Supported Devices

Verified on Galaxy S25 (`SM-S931Z`). Other Snapdragon Samsung Galaxy devices automatically fall back to `samsung-qcom-generic` and port patches dynamically on-device (check compatibility with `shizuka dev probe`; see [docs/adding-a-device.md](docs/adding-a-device.md)).

## Features

Each feature is toggled individually in the app (first activation runs as a trial with automatic rollback):

- **aptX Adaptive**: enables aptX Adaptive (up to 96 kHz / 24-bit), aptX Lossless, and aptX HD over A2DP
- **Quality lock**: locks A2DP aptX Adaptive encoder level per earbuds and mode
- **Controller firmware**: uses newer Bluetooth firmware for the same chip (includes QHS)
- **QHS**: enables QHS alone on stock firmware
- **aptX Adaptive LE**: enables aptX Adaptive (48 kHz Lossless, 96 kHz) and low-latency game mode (LC3 7.5 ms, `lc3_ll`) over LE Audio, with QHS 3–6 profiles, 4-step transport latency (~104 / 74 / 29 / 14 ms), and CIS reopen (`shizuka qlea restart`) without restarting Bluetooth

Also includes an LE Audio / A2DP Quick Settings tile, a playback status notification, and a CLI (`shizuka help`).

## Install

1. Flash the module ZIP in KernelSU / APatch / Magisk and reboot.
2. Open the auto-installed Shizuka app and grant it root access in your root manager.
3. Turn on features in the app (first run is a trial that reverts automatically if not kept).
4. After each reboot, features wait for manual apply via the notification, the app, or `shizuka apply`.

Only patch definitions are packaged; vendor binaries are patched on the device and never redistributed. Uninstalling restores modified system properties on the next boot (uninstall the app separately).

## Build

Requires Android SDK, NDK `26.1.10909125`, JDK 17 or 21, Docker, and `zip`:

```bash
tools/build-module.sh
```

Outputs `out/shizuka-galaxy-<version>.zip`.

## Disclaimer

- This module modifies system components with root access. **Use at your own risk.**
- Unofficial project, not affiliated with Samsung, Qualcomm, or Xiaomi.
- Vendor binaries and firmware are not redistributed.

## License

GPL-3.0-or-later ([LICENSE](LICENSE)). OneUIProject design libraries are MIT / Apache-2.0.

# profiles

機種（とファームウェア）ごとのパッチ定義。モジュール ZIP の `profiles/` にそのまま入り、ヘルパーが端末上で純正ファイルにパッチを当てます。ベンダーのバイナリそのものは入れません。

`<機種 ID>/` に、機能ごとに次のファイルを置きます。`device.json` の `match` が端末のプロパティと一致したフォルダが使われます。

| ファイル | 使う機能 | 中身 |
|---|---|---|
| `device.json` | 全体 | 端末の一致条件、オーディオ HAL のサービス名、コーデック ID、エンコーダ INIT のレート値 |
| `gsl-quality-lock.json` | 品質固定 | `libar-gsl.so` のビルドごとの sha と PLT フック位置（`native/qlock`） |
| `aptx.json` | aptX Adaptive | フック位置・純正バイト・追加するペイロード（`native/aptx`）、設定するプロパティ |
| `bluetooth-apk.json` | aptX Adaptive | `Bluetooth.apk` の smali の置換（`aptx.json` から参照） |
| `qhs.json` | QHS | コントローラの NVM ファイルのバイト置換 |
| `controller-fw.json` | コントローラのファームウェア | 差し替えるファームウェアの取り込み元（端末上でユーザーが用意）と検証用 sha |
| `qlea.json` | aptX Adaptive LE | `btaudio_offload_if.so`・`libbluetooth_jni.so` の置換（`native/qlea`）と XML の 1 行修正 |

どの置換も純正の sha（またはバイトパターンの一意一致）を確かめてから当て、結果の sha が記録どおりかを確かめます。

現在の検証済み機種: `samsung-sm-s931z-dzif`（Galaxy S25 SM-S931Z、S931ZSCU1DZIF）。

これ以外の Snapdragon 版 Samsung Galaxy では自動で `samsung-qcom-generic` にフォールバックし、各機能の動的解析（`AptxPort` / `GslAnalyzer` / `BtaoQleaPatcher` / `QleaJniPatcher` / `QualcommBtSoc`）で移植を試みます。他機種の事前診断（`shizuka dev probe`）や専用プロファイルの追加手順は [docs/adding-a-device.md](../docs/adding-a-device.md) を参照してください。

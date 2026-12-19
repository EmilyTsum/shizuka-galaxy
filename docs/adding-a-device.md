# 他機種対応ガイド / Adding a Device

Shizuka は Galaxy S25（`SM-S931Z`）で検証されていますが、**他の Snapdragon 搭載 Samsung Galaxy（S23 / S24 / S25 Ultra / Z Fold / Z Flip / Tab S 等）** でも可能な限り自動で動くように設計されています。

## 1. プロファイルなしでの自動対応（汎用フォールバック）

`profiles/` に一致する `device.json` がない Snapdragon 版 Samsung Galaxy では、`DeviceProfile` が自動で `samsung-qcom-generic` にフォールバックし、各機能が端末上のバイナリを動的解析してパッチを移植します。

| 機能 | 他機種での自動移植の仕組み |
|---|---|
| **aptX Adaptive (A2DP)** | `AptxPort` が `libbluetooth_jni.so` / `libsehbluetooth_audio_session_aidl.so` を動的解析し、`Bluetooth.apk` はセマンティック smali 置換で適用（`com.android.bt` / `com.android.btservices` 自動判別） |
| **品質固定 (`quality_lock`)** | `GslAnalyzer` が `/vendor/lib64/libar-gsl.so` の PLT・命令列からフック位置を動的検出 |
| **QHS (`qhs`)** | `QualcommBtSoc` が `persist.vendor.qcom.bluetooth.soc`（`hamilton` / `hastings` / `moselle` / `ganges` / `kiwi` / `evros`）から `/vendor/firmware/` の NVM を自動探索し、`QualcommNvm` が TLV タグ（Tag 161 / 162）ベースで QHS を有効化 |
| **aptX Adaptive LE (`qlea`)** | `BtaoQleaPatcher` と `QleaJniPatcher` が動的解析でフックを移植し、`usecaseKvManager.xml` も `/vendor/etc/` 配下を自動探索 |
| **コントローラ FW (`controller_fw`)** | チップ固有のファームウェア差し替えのため、同一 SoC（例: WCN7850 / Hamilton）の機種のみ対象 |

## 2. 新しい機種での事前診断（`shizuka dev probe`）

モジュールをインストールしたあと（まだ機能を ON にする前でも）、root シェルで次を実行すると、その機種で各機能が自動対応できるかを一括で確認できます（個人情報や端末固有 ID は出力されません）。

```bash
su -c 'shizuka dev probe'
```

出力には以下が含まれます：
- モデル名・ビルド番号・`persist.vendor.qcom.bluetooth.soc`・検出されたプロファイル
- `quality_lock` (`libar-gsl.so`) の動的解析結果
- `nvm (qhs/fw)` の対象 NVM ファイルと TLV パッチ可否
- `qlea btao` (`btaudio_offload_if.so`) / `le audio cfg` / `usecase kv` の解析結果
- `bluetooth.apk` のセマンティック smali 検証結果

## 3. 専用プロファイルを追加する場合

自動フォールバックで通らない機種や、検証済みハッシュを固定したい機種は `profiles/<vendor>-<model>-<build>/` にフォルダを追加します。

1. `profiles/samsung-sm-s931z-dzif/device.json` を参考に `device.json` を作成します。
   - `match` の値には完全一致文字列のほか、前方一致ワイルドカード（例: `"SM-S93*"`）や配列（例: `["SM-S931B", "SM-S931U"]`）も使えます。
2. 差分が必要な機能だけ JSON ファイル（`gsl-quality-lock.json`, `qhs.json`, `qlea.json`, `controller-fw.json` など）を置きます。置いていないファイルはベースプロファイルから引き継がれます。
3. ベンダーのバイナリ本体（`.so`, `.apk`, `.tlv`, `.b*`）は**絶対にリポジトリに含めない**でください（パッチ定義と検証用 SHA-256 のみ）。

---

## English Summary

Shizuka automatically falls back to `samsung-qcom-generic` on any Snapdragon Samsung Galaxy without a dedicated profile:
- `AptxPort`, `GslAnalyzer`, `BtaoQleaPatcher`, `QleaJniPatcher`, and `QualcommBtSoc` / `QualcommNvm` dynamically analyze and port patches on-device.
- Run `su -c 'shizuka dev probe'` to check compatibility on a new Galaxy model before enabling features.
- To add a dedicated profile, create `profiles/<vendor>-<model>-<build>/device.json` (supporting exact strings, `SM-S93*` prefix wildcards, or JSON arrays in `match`) without committing any vendor binaries.

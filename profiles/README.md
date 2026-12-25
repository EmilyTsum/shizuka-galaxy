# profiles

Per-device (and per-firmware) patch definitions. These files are packaged under `profiles/` in the module ZIP and used by the helper to patch stock files on the device. Vendor binaries are never included.

Place each feature's JSON definition inside `<profile-id>/`. A folder is selected when `match` in `device.json` matches the device's system properties.

| File | Feature | Contents |
|---|---|---|
| `device.json` | All | Device match rules, audio HAL service name, codec IDs, encoder INIT rate codes |
| `gsl-quality-lock.json` | Quality lock | Verified `libar-gsl.so` SHA-256 digests and PLT hook offsets (`native/qlock`) |
| `aptx.json` | aptX Adaptive | Hook sites, stock bytes, payload references (`native/aptx`), and managed properties |
| `bluetooth-apk.json` | aptX Adaptive | `Bluetooth.apk` smali edits (referenced by `aptx.json`) |
| `qhs.json` | QHS | Controller NVM byte replacements |
| `controller-fw.json` | Controller firmware | User-supplied firmware source metadata and verification SHA-256 hashes |
| `qlea.json` | aptX Adaptive LE | `btaudio_offload_if.so` / `libbluetooth_jni.so` edits (`native/qlea`) and XML fix |

Every replacement verifies the stock hash (or unique byte-pattern match) before patching and checks the resulting SHA-256 digest.

Currently verified profile: `samsung-sm-s931z-dzif` (Galaxy S25 `SM-S931Z`, `S931ZSCU1DZIF`).

Galaxy S25 Ultra profile: `samsung-sm-s938b` (Galaxy S25 Ultra `SM-S938B`), probe-verified against the S25 binaries and inheriting the S25 patch JSONs via fallback (uses the default S25 module build).

Experimental profile: `samsung-sm-f971b` (Galaxy Z Fold8 `SM-F971B`, One UI 9 / ganges / AOSP Bluetooth Audio HAL; QHS NVM hashes from `F971BXXS5AZL5`; aptX Adaptive HQ/Lossless and 48 kHz/24-bit Adaptive LL device-tested; classic aptX LL disabled; quality lock temporarily disabled; QLEA needs an aptX Adaptive LE-capable headset).

Other Snapdragon Samsung Galaxy models automatically fall back to `samsung-qcom-generic` and port patches dynamically (`AptxPort`, `GslAnalyzer`, `BtaoQleaPatcher`, `QleaJniPatcher`, `QualcommBtSoc`). See [docs/adding-a-device.md](../docs/adding-a-device.md) for `shizuka dev probe` and instructions for adding a dedicated profile.

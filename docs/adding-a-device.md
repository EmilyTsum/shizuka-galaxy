# Adding a Device

Shizuka is verified on Galaxy S25 (`SM-S931Z`), and supports Galaxy S25 Ultra (`SM-S938B`) through the bundled `samsung-sm-s938b` profile. It is designed to automatically adapt to other Snapdragon-powered Samsung Galaxy devices (S23 / S24 / S25 / Z Fold / Z Flip / Tab S, etc.) whenever possible.

## 1. Automatic Fallback (No Dedicated Profile)

On Snapdragon Samsung Galaxy devices without a matching `device.json` under `profiles/`, `DeviceProfile` automatically falls back to `samsung-qcom-generic`, and each feature dynamically analyzes and ports patches to the stock binaries on-device:

| Feature | Dynamic Porting Mechanism |
|---|---|
| **aptX Adaptive (A2DP)** | `AptxPort` dynamically analyzes `libbluetooth_jni.so` / `libsehbluetooth_audio_session_aidl.so`; `Bluetooth.apk` is patched via semantic smali edits (`com.android.bt` / `com.android.btservices` auto-detected) |
| **Quality lock (`quality_lock`)** | `GslAnalyzer` dynamically locates PLT entries and instruction sites in `/vendor/lib64/libar-gsl.so` |
| **QHS (`qhs`)** | `QualcommBtSoc` discovers `/vendor/firmware/` NVMs from `persist.vendor.qcom.bluetooth.soc` (`hamilton` / `hastings` / `moselle` / `ganges` / `kiwi` / `evros`), and `QualcommNvm` patches TLV tags (161 / 162) |
| **aptX Adaptive LE (`qlea`)** | `BtaoQleaPatcher` and `QleaJniPatcher` port hooks dynamically, and `usecaseKvManager.xml` is discovered under `/vendor/etc/` |
| **Controller FW (`controller_fw`)** | Chip-specific firmware replacement; only applies to matching SoCs (e.g., WCN7850 / Hamilton) |

## 2. Pre-Flight Compatibility Check (`shizuka dev probe`)

After installing the module (even before enabling any feature), run the read-only probe as root to check whether each dynamic patcher works on your device (no personal data or device-unique IDs are printed):

```bash
su -c 'shizuka dev probe'
```

The output reports:
- Model, hardware, platform, `ro.soc.manufacturer`, `persist.vendor.qcom.bluetooth.soc`, One UI version, Bluetooth firmware version, and selected profile
- `bt audio hal`: active Bluetooth Audio AIDL HAL determined from `service list` (`seh`, `aosp`, `both`, or `unknown`), plus which session libraries exist on disk
- `mount env`: detected Zygisk daemons / saved mount namespaces and whether `com.android.bluetooth` sees all Shizuka mounts from `zygote64` (flags KernelSU "Umount modules" / Zygisk isolation)
- `quality_lock` (`libar-gsl.so`) dynamic analysis status
- `nvm (qhs/fw)` discovered NVM files and TLV patchability
- `qlea btao` (`btaudio_offload_if.so`), `le audio cfg`, and `usecase kv` analysis results
- `bluetooth.apk` semantic smali validation status
- `qlea jni` and `aptx` porting status plus stock binary SHA-256 digests (including both SEH and AOSP Bluetooth audio session libraries)

## 3. Adding a Dedicated Profile

To pin verified hashes or handle models where the generic fallback needs overrides, add a directory under `profiles/<vendor>-<model>-<build>/`:

1. Create `device.json` modeled on `profiles/samsung-sm-s931z-dzif/device.json`.
   - `match` values accept exact strings, prefix wildcards (e.g., `"SM-S93*"`), or JSON arrays (e.g., `["SM-S931B", "SM-S931U"]`).
2. Add only the feature JSON files that differ (`gsl-quality-lock.json`, `qhs.json`, `qlea.json`, `controller-fw.json`, etc.); omitted files fall back to the base profile.
3. **Never commit vendor binaries** (`.so`, `.apk`, `.tlv`, `.b*`) — only patch definitions and verification SHA-256 hashes belong in the repository.

## Notes

- **Galaxy S25 Ultra profile**: `profiles/samsung-sm-s938b/` matches `SM-S938B` (One UI 9, `sun` / Hamilton, SEH Bluetooth Audio HAL). Probe verification confirms the S25 `libbluetooth_jni.so`, `libsehbluetooth_audio_session_aidl.so`, and `libar-gsl.so` hashes plus `hmtnv20.b20` / `b39` / `b3c`; QLEA btao and semantic `Bluetooth.apk` patching are dynamic, and the remaining S25 patch JSONs are inherited via fallback to `samsung-sm-s931z-dzif`.

- **Galaxy Z Fold8 experimental profile**: `profiles/samsung-sm-f971b/` supports `SM-F971B` (One UI 9, ganges, AOSP Bluetooth Audio HAL, analyzed from `F971BXXS5AZL5`). It includes QHS NVM hashes, an AOSP aptX Adaptive payload, and dynamic QLEA patching. aptX Adaptive HQ/Lossless (including direct switching) work on-device. Adaptive LL is enabled only at 48 kHz / 24 bit (`aptx_ll_max_rate_hz: 48000`); classic aptX LL remains unavailable. Quality lock is temporarily disabled (`quality_lock_supported: false`) until its S25-derived init rate codes/hook are verified with the AOSP HAL. QLEA needs an aptX Adaptive LE-capable headset; when the QLEA feature is on, priority `lc3` keeps stock LC3 clean (no GMAP property or aptxble config), and the LE link graph reuses the preallocated DSP ring. `tools/build-module.sh` bundles all `profiles/*/aptx.json` payloads (including Fold8's AOSP payload) into a single universal module ZIP and `AptxFeature` selects the matching bundle on-device.

- **Non-Snapdragon SoCs excluded**: Exynos, MediaTek, Tensor, and Samsung-SoC devices are rejected in `DeviceProfile` even if a Qualcomm Bluetooth/Wi-Fi combo chip property is present.
- **ADSP PCM input**: For aptX Adaptive, Qualcomm's ADSP expects **24-bit PCM** across sample rates and detects 16-bit sources when the lowest 8 bits are zero.
- **Controller firmware (`controller_fw`) sources**: For WCN7850 (Hamilton, ROM 2.0), the user must supply a matching `hmtbtfw20.tlv` and `hmtnv20.b39` pair from a compatible release (never redistributed by this project) into `/data/adb/shizuka_galaxy/import/controller_fw/`.

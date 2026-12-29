# AGENTS.md

Engineering guide for coding agents working on `shizuka-galaxy` (`shizuka_galaxy` root module + companion app for Snapdragon Samsung Galaxy devices). If you want to adapt this project to your own Galaxy, please read this markdown file.

## 1. Non-Negotiable Rules

1. **Single-APK architecture**: `app/` compiles one APK (`dev.shizuka.galaxy`) that serves three roles:
   - Android UI (`OneUIProject` + Kotlin).
   - Root daemon `dev.shizuka.galaxy.root.HelperMain`, started by `module/service.sh` via `app_process`.
   - CLI `dev.shizuka.galaxy.cli.CliMain`, invoked via `/system/bin/shizuka`.
   - Because `app_process` invokes `HelperMain` and `CliMain` directly, keep `isMinifyEnabled = false` (or ensure entry points remain un-obfuscated if changed).
2. **Never commit or redistribute vendor binaries**: `.so`, `.apk`, `.tlv`, `.b*`, `.mbn`, or firmware images must never enter the repo or module ZIP. Only patch definitions, hashes, and on-device patchers belong here.
3. **Never auto-mount or auto-apply at boot**: Enabled features wait in `pending_apply` after each reboot until the user triggers Apply (notification, app button, or `shizuka apply`). Do not re-introduce `post-fs-data.sh` mounts or automatic boot-time re-application.
4. **Mount namespace discipline**:
   - `Bluetooth.apk` and `libbluetooth_jni.so` must **only** be bind-mounted in `zygote64`'s namespace — **never** in `init`'s namespace. If `init` sees a patched `Bluetooth.apk`, a soft reboot causes `system_server` to treat the shared-UID Bluetooth app as updated and reset its runtime permissions (e.g., `BLUETOOTH_CONNECT`).
   - Audio HAL (`libar-gsl.so`, `libsehbluetooth_audio_session_aidl.so`, `btaudio_offload_if.so`), firmware/NVM (`hmtbtfw20.tlv`, `hmtnv20.b*`), and `usecaseKvManager.xml` mount in `init`'s namespace.
5. **Never overwrite live binaries in place**: Do not `cp` over `shizuka.apk` or `native/*` on a rooted device while `shizuka-helper` is running, and do not update the app with `adb install` alone. Running `app_process` will `SIGBUS`/`SIGSEGV` (logged as a `system_server` crash), and `service.sh` will reinstall the module's bundled APK on reboot. Always use `tools/deploy-dev.sh`.
6. **Public-safe English repo hygiene**: Keep all docs, code comments, scripts, and commits (Conventional Commits) in English. Never commit personal Bluetooth MAC addresses, local host paths, or device-specific private notes.

## 2. Repository Map

| Path | Role |
|---|---|
| `app/src/main/java/dev/shizuka/galaxy/core/` | Pure Kotlin logic: `DeviceProfile`, `QleaSettings`, `QualityLockSettings`, `CodecSwitch`, `AcceptorRecovery`, `LinkStats`, `QleaLinkStats`, `QlockState`, `Requests`, `RootFiles` |
| `app/src/main/java/dev/shizuka/galaxy/patch/` | On-device patchers & dynamic analyzers: `AppendPatcher`, `AptxPort`, `BtaoQleaPatcher`, `ControllerFwProfile`, `DexPatcher`, `SemanticDexPatcher`, `ApkRewriter`, `GslAnalyzer`, `GslPatcher`, `QhsProfile`, `QleaJniPatcher`, `QleaProfile`, `QualcommBtFw`, `QualcommBtSoc`, `QualcommNvm`, `SignatureMap` |
| `app/src/main/java/dev/shizuka/galaxy/root/` | Privileged helper: `HelperMain`, `FeatureManager`, `AptxFeature`, `QualityLockFeature`, `ControllerFwFeature`, `QhsFeature`, `QleaFeature`, `BluetoothBridge`, `HciVendor`, `ControllerRssi`, `RadioCycle`, `StreamRestart`, `GraphGuard`, `LiveLevelUpdater`, `LinkObserver`, `Sys` |
| `app/src/main/java/dev/shizuka/galaxy/cli/` | `CliMain` (`/system/bin/shizuka`, supports `--json` and `dev probe`) |
| `app/src/main/java/dev/shizuka/galaxy/ui/` | OneUI fragments, `StatusHub`, `ConnectionTile`, notification/trial receivers |
| `module/` | KernelSU / APatch / Magisk module (`id=shizuka_galaxy`, `customize.sh`, `service.sh`, `action.sh`, `uninstall.sh`, `system/bin/shizuka`) |
| `native/qlock/` | Freestanding AArch64 payload injected into `libar-gsl.so` (no libc) |
| `native/aptx/` | AArch64 payload (`common/` + `samsung-dzif/`) appended to `libbluetooth_jni.so` and `libsehbluetooth_audio_session_aidl.so` |
| `native/qlea/samsung-dzif/` | Reproducible AArch64 hook assembly (`btao_hook.S`, `btjni_hook.S`) matching `profiles/samsung-sm-s931z-dzif/qlea.json` |
| `native/agmlock/` | Live quality-lock level updater (`1..5`) via `libagmclient.so` without stream restart |
| `native/dsplog/` | On-demand read-only DSP FARF log reader via `pidfd_getfd` + `mmap` |
| `profiles/` | Per-device patch definitions (`samsung-sm-s931z-dzif/` verified on Galaxy S25 `SM-S931Z`; `samsung-sm-s938b/` for Galaxy S25 Ultra `SM-S938B`, inheriting S25 patches via fallback; `samsung-sm-f971b/` for Galaxy Z Fold8 `SM-F971B`) |
| `tools/` | `build-module.sh`, `build-native.sh`, `build-aptx.sh` (pinned Docker clang/lld 18.1.3), `build-qlea.sh`, `deploy-dev.sh`, `lib.sh` |
| `docs/adding-a-device.md` | Multi-device support guide and `shizuka dev probe` documentation |

## 3. Build, Test, and Deploy Workflow

### Prerequisites
- Android SDK (`local.properties` `sdk.dir` or `ANDROID_HOME`)
- NDK `26.1.10909125` (or set `ANDROID_NDK_HOME`)
- JDK **17 or 21** (Gradle 8.10 does **not** run on JDK 27)
- Docker (for `tools/build-aptx.sh`, which pins Ubuntu 24.04 `clang-18`/`lld-18` `1:18.1.3-1ubuntu1` + `pyelftools==0.33` so appended payloads stay deterministic)
- `zip`

### Commands
```bash
# Run JVM unit tests (stock-binary parity tests run only when env vars are provided)
./gradlew :app:testReleaseUnitTest
# Optional parity env vars:
#   SHIZUKA_STOCK_GSL, SHIZUKA_STOCK_DIR, SHIZUKA_STOCK_NVM,
#   SHIZUKA_QLEA_STOCK_DIR, SHIZUKA_SOURCE_NVM, SHIZUKA_BOARD_NVMS

# Verify QLEA assembly hooks still match profiles/samsung-sm-s931z-dzif/qlea.json byte-for-byte
tools/build-qlea.sh

# Build full flashable module ZIP -> out/shizuka-galaxy-<version>.zip
# Optional persistent signing env vars:
#   SHIZUKA_KEYSTORE, SHIZUKA_KEYSTORE_PASSWORD, SHIZUKA_KEY_ALIAS, SHIZUKA_KEY_PASSWORD
tools/build-module.sh

# Deploy to an already-installed rooted device (stops helper, replaces module dir, installs APK, restarts helper; no reboot)
tools/deploy-dev.sh [--no-build]

# Device diagnostics
adb shell "su -c 'shizuka status'"
adb shell "su -c 'shizuka dev probe'"
adb shell "su -c 'shizuka help'"
```

When changing file permissions in `module/customize.sh`, keep `tools/deploy-dev.sh` identical (`0700` for `native/dsplog` and `native/agmlock`, `0755` `0:2000` for `system/bin/shizuka`).

`tools/deploy-dev.sh` also removes any pending flashed ZIP under `/data/adb/modules_update/shizuka_galaxy` so a reboot does not silently roll back your dev build.

## 4. Subsystems & Verified On-Device Findings

### 4.1 A2DP `aptx` (aptX Adaptive / Lossless / HD)
- **Targets**:
  - `libbluetooth_jni.so` (shared with `qlea`; `zygote64` namespace only).
  - `Bluetooth.apk` (8 smali classes via `smali`/`baksmali` 3.0.9 + `SemanticDexPatcher` fallback; includes `AdapterServiceBinder.setRemoteAlias` guard blocking `com.google.android.gms` Fast Pair alias overwrites; `zygote64` namespace only).
  - `libsehbluetooth_audio_session_aidl.so` (`init` namespace).
- **Properties**: managed and recorded in `/data/adb/shizuka_galaxy/aptx-properties.json`; restored on disable/uninstall if still set to Shizuka's value.
- **Switching rules**:
  - `CodecSwitch` serializes switches (wait until active codec reflects request or 15 s timeout, plus 5 s cooldown).
  - Mode-only changes (`HQ <-> LL` at same rate/bit depth) do not trigger `AudioPolicyManager` reopen; reopen once via `StreamRestart.restart(A2DP)` (`A2dpSuspended=true/false`, 300 ms hold) after 500 ms so DSP `init_mode` updates (`0x1197 <-> 0x2197`).
  - `AcceptorRecovery` fixes earbud-initiated (`local acceptor`) reconnects where `SBC` disappears from selectable codecs by issuing `disableOptionalCodecs` -> 800 ms -> `enableOptionalCodecs` (once per connection).
- **ADSP input**: Qualcomm's ADSP expects 24-bit PCM across sample rates for aptX Adaptive and detects 16-bit sources when the lowest 8 bits are zero.

### 4.2 A2DP `quality_lock` (`native/qlock` + `native/agmlock`)
- **Hooks**: 4 PLT hooks in `libar-gsl.so` (`acdb_ioctl`, `gsl_send_spf_cmd_wait_for_basic_rsp`, `__gpr_cmd_async_send`, `gsl_signal_set`).
- **Control file**: `/data/vendor/audio/shizuka_galaxy/quality_lock` formatted as `<level 0-5> <init_rate_code>` (`44100=2`, `48000=1`, `96000=3`).
- **Mechanism**:
  - On graph open (`ACDB_CMD_GET_SUBGRAPH_DATA` / `0xacdb0002`), when `level > 0`, strip encoder IMCL link `0x4edd <-> 0x43fb` and record the graph's GPR source port (`graph_register + graph_port_offset`, up to 4 ports).
  - Only send `SET_CFG` after `INIT` ACK from an armed port whose rate code matches the control file.
  - State record `SHZQL01` (ABI 2) in `.data` is checked by `GraphGuard` (`shizuka dev qlock-state <pid>`).
- **Live updates**: Changes between locked levels `1..5` use `native/agmlock` (queries open sessions via read-only `agm_get_buffer_timestamp`, sends `PARAM_IMCL_SIDEBAND` / `PARAM_BR_LEVEL` to `ENCODER_MIID` `0x43fb` via `agm_session_set_params`) with no stream restart. Transitions involving `0` (`0 <-> 1..5`) reopen A2DP because the IMCL link changes.
- **RSSI while locked**: Because IMCL feedback is stripped, `ControllerRssi` reads live BR/EDR raw RSSI via Qualcomm vendor HCI OCF `0x3ff` (payload `01 <handleLo> <handleHi>`). `HciVendor` shares a single vendor-command callback registration process-wide (the stack rejects a second registration).

### 4.3 `qhs` and `controller_fw` (Firmware Extraction, Merging & Tuning)
- **Mutual exclusion**: Both replace `/vendor/firmware/hmtnv20.b*`; do not mount both at once (`controller_fw` firmware/NVM already enables QHS).
- **Obtaining & importing firmware (user-supplied, never redistributed)**:
  - Source: `btfm` partition (`image/` directory) from a compatible WCN7850 (Hamilton, ROM 2.0) firmware package (primary: Xiaomi 17 `pudding` HyperOS `OS3.0.337.0` `BTFW.HAMILTON.2.0.3-00035-PATCHZ-3`; fallback: Xiaomi 14 `houji` HyperOS `OS3.0.305.0.WNCMIXM` `BTFW.HAMILTON.2.0.1-00355`).
  - Extract `btfm.bin` (FAT/VFAT image containing `image/hmtbtfw20.tlv` and `image/hmtnv20.b39`) from a fastboot/OTA image, and copy both files to `/data/adb/shizuka_galaxy/import/controller_fw/` on the phone.
  - Both files must come from the same release pair; `ControllerFwFeature` validates both SHA-256 hashes against `profiles/samsung-sm-s931z-dzif/controller-fw.json` (`firmware.source_sha256` / `nvm.source_sha256` or `alternatives[]`).
  - To add a newer Hamilton release pair: record `source_name`, `build`, `firmware_source_sha256`, `nvm_source_sha256`, and `nvm_merged_sha256` in `controller-fw.json`, and verify locally with `SHIZUKA_STOCK_NVM` / `SHIZUKA_SOURCE_NVM` / `SHIZUKA_BOARD_NVMS` unit tests.
- **NVM patching mechanics (`QualcommNvm`)**:
  - `qhs` (`enableQhs`): patches stock NVM TLV Tag 161 (`0x00a1`, byte 0 `02 -> 03` on Hamilton, `00 -> 03` on Ganges) and Tag 162 (`0x00a2`, byte 0 `00 -> 01`) across all board NVMs discovered for the SoC (`QualcommBtSoc`: `hamilton`, `hastings`, `moselle`, `ganges`, `kiwi`, `evros`).
  - `controller_fw` (`mergeBoard`): uses the source NVM as the base (so tags whose lengths changed between FW builds, e.g., 153/178/206, match the new firmware and avoid `NVM_LENGTH_ERROR`), appends stock-only board calibration tags (e.g., 6, 45, 179, 247), and for secondary board NVMs (`.b20`, `.b3c`) keeps tags that differ from the reference board (`.b39`).
  - `tuneQhsIso`: patches Tag 248 (`0x00f8`) Entry 0 (+0x20/+0x21) & Entry 1 (+0x4a/+0x4b) `max_ft`/`nominal_ft` `0x05 -> 0x07` (overridden live at runtime via HCI `0xFC0B`), Entry 1 `Max_PDU(QHS6)` at +0x2a `982 (0x03d6) -> 856 (0x0358)` (`1,712 B/ch ≈ 1,826 kbps` stereo, clearing Hamilton FW's 3-slot `1,875 µs` `eClk/sClk` drop wall), and Tag 161 (+0x6c) / Tag 162 (+0x44) QHS6 PER step-down threshold `1670 (16.7%) -> 2500 (25.0%)`.
- **Radio power cycle & verification (`RadioCycle`)**:
  - Turning Bluetooth off alone can leave the controller powered up under `BLE_ON`. Always: disable `ble_scan_always_enabled` (save previous value so crashes restore it) -> BT off -> stop BT process so the HAL closes -> BT on -> restore scan setting.
  - Verify live controller QHS capability with `adb shell "su -c 'shizuka dev hci 0x1d \"\"'"` (features bytes 5..10 change from `1c7d7fcc31` stock to `1c7d7ffc31` patched; byte 8 mask `0x30` = QHS on).

### 4.4 LE Audio `qlea` (`native/qlea`, aptX Adaptive LE & Low-Latency Game Mode)
- **Prerequisite**: Enable `controller_fw` (recommended for Hamilton 2.0.3 BLE/ISO firmware & NVM tags) or `qhs` first so QHS 3–6 ISO link rates are available.
- **Layering on shared `libbluetooth_jni.so`**: `QleaFeature.layerOrder = 10`, `AptxFeature.layerOrder = 20` (`qlea` patches apply before `aptx` appends its payload).
- **Full 5-component patch stack**:
  1. `libbluetooth_jni.so` (`zygote64` only): `native/qlea/samsung-dzif/btjni_hook.S`, ported across builds by `QleaJniPatcher` via 15 instruction windows + `.dynsym`/`.gnu_debugdata` xz MiniDebugInfo. Adds vendor codec `0xff / 0x000a / 0x0001`, 15 ms frame duration enum 2, QLEA V2 metadata on ASCS Enable, CIS status length fix, and dynamic `0x2063` CIG Test hook for `lc3_ll`.
  2. `btaudio_offload_if.so` (`init`): `native/qlea/samsung-dzif/btao_hook.S`, ported across 16 B / 24 B PLTs by `BtaoQleaPatcher`.
  3. `audio_set_configurations.json` & `audio_set_scenarios.json` (`zygote64`): `QleaProfile` inserts 48 kHz Lossless / 96 kHz HQ QLEA V2 entries, `VND_QoS_Config_R15_L120` / `R10_L74` / `R3_L8` / `R3_L15` / `R2_L6`, and `SHZ_Two-OneChan-SnkAse-Lc3_48_3_155octs` for 7.5 ms / 330.7 kbps `lc3_ll`.
  4. `usecaseKvManager.xml` (`init`): removes GKV `0xB5000000`/`0xB5000007` on `PAL_DEVICE_IN_BLUETOOTH_BLE` / `CODEC_TYPE_APTX_AD_QLEA` so ACDB wires COPv2 Depacketizer `0x40a4` to QLEA encoder `0x44bf` via IMCL.
  5. Runtime DSP & HCI control:
     - `/data/vendor/audio_dsp/aptxble-config.cfg`: `spf-aptx-adaptive3-ble-enc.so.1` parses with `strtok` without trimming whitespace — emit **strict `Key=Value` with zero spaces around `=`**. Emit `global_settings.dynamic_ft=0` (setting `1` is a no-op for lossless states and leaves `ft_hold_ms=0`, blocking `HQ4 -> HQ5`). Default `AUTO5` sets `min_qhs=4, max_qhs=5` with no `force_qhs` to start directly in `HQ4_LOSSLESS` (`BN=2`), avoiding the audible `HQ3 -> HQ4` glitch and L/R desync.
     - QHS HCI enable commands (`ocf 0x51`: `010003`, `010103`, `010203`).
     - Live 4-step transport latency via `0xFC0B` Tag 248 updates (no BT restart): `normal` (`FT=7`, ~104 ms), `balanced` (`FT=5`, ~74 ms), `low` (`FT=2`, ~29 ms), `ultra` (`FT=1`, ~14 ms). QHS 6 profiles (`auto6`, `auto56`, `lock6`) require `FT >= 5` and cap to QHS 5 (`auto5` / `lock5`) under `low`/`ultra`.
     - Game mode (`lc3_ll`): LC3 7.5 ms / 155-octet (`330.7 kbps` stereo) low-latency config; skips QLEA DSP config.
     - Live reload / CIS reopen: `LeAudioSuspended=true/false` (`StreamRestart.restart(..., LE_AUDIO)`) reloads `aptxble-config.cfg`; `shizuka qlea restart` re-establishes the CIS link cleanly.

### 4.5 Telemetry (`native/dsplog`)
- Writes `/data/vendor/audio_dsp/audioadsprpcd.farf` only during active playback while observed (`--observe` or playback notification enabled), reads the 256 KiB log ring read-only via `pidfd_getfd` + `mmap`, and always deletes the FARF file on exit (including crash watchdog child).
- Because `audioadsprpcd` can start before `/data` is mounted and does not `inotify` that directory, `LinkObserver` restarts `vendor.audioadsprpcd_audiopd` once if no ring appears.
- On `IN_DELETE` of `audioadsprpcd.farf`, Qualcomm's `libadsprpc.so` calls `adspmsgd_stop_thread()` before `ADSPMSGD_DEINIT`; if playback has already stopped, `file_watcher_thread` spins at 100% CPU indefinitely. `LinkObserver` checks thread CPU activity after `dsplog` exits and restarts `vendor.audioadsprpcd_audiopd` only when idle (deferring during active playback or calls).
- Do not launch `dsplog` while idle (no ring exists, causing repeated exit code 70).

### 4.6 Multi-Device Porting
- `DeviceProfile.detect()` matches exact strings, prefix wildcards (`"SM-S93*"`), or arrays in `profiles/*/device.json`, falling back to `samsung-qcom-generic` for Snapdragon Samsung Galaxy devices.
- Exynos, MediaTek, Tensor, and Samsung-SoC Galaxies are explicitly rejected in `DeviceProfile` even if `persist.vendor.qcom.bluetooth.soc` is set.
- Dynamic analyzers (`AptxPort`, `GslAnalyzer`, `BtaoQleaPatcher`, `QleaJniPatcher`, `SemanticDexPatcher`, `QualcommBtSoc`, `QualcommNvm`) require unique instruction-window / symbol matches and fail closed rather than guessing offsets.
- `BtAudioHal` determines the active Bluetooth Audio AIDL HAL (`seh`, `aosp`, `both`, `unknown`) from `service list` rather than checking `/vendor/lib64/` files (devices like Galaxy S25 ship both `.so` libraries on disk). `aptx.json` supports an optional `"hal_kind": "aosp" | "seh"` field; mismatched or ambiguous HALs fail closed.
- `MountEnv` detects running Zygisk daemons and saved mount namespaces (`/proc/<pid>/fd/*` -> `mnt:[...]`), and checks whether `com.android.bluetooth` sees all Shizuka mounts from `zygote64` (flagging KernelSU "Umount modules" or Zygisk isolation). `FeatureManager` propagates `ZYGOTE` bind mounts/unmounts into any detected Zygisk saved namespaces and logs `MountEnv` diagnostics if `isLive()` fails.
- Always test compatibility read-only first with `su -c 'shizuka dev probe'`.
- Remember Android APEX paths can live under either `/apex/com.android.bt/` or `/apex/com.android.btservices/`.

## 5. End-to-End Environment Bring-Up Playbook

After flashing the module ZIP, rebooting, and granting Shizuka root access (or deploying with `tools/deploy-dev.sh`):

```bash
# 1. Read-only compatibility probe (check SoC, NVM, HAL, JNI, APK patchers)
adb shell "su -c 'shizuka dev probe'"

# 2. (Optional, recommended for WCN7850) Import matching firmware/NVM pair
adb push hmtbtfw20.tlv hmtnv20.b39 /data/local/tmp/
adb shell "su -c 'mkdir -p /data/adb/shizuka_galaxy/import/controller_fw && mv /data/local/tmp/hmtbtfw20.tlv /data/local/tmp/hmtnv20.b39 /data/adb/shizuka_galaxy/import/controller_fw/ && chmod 0600 /data/adb/shizuka_galaxy/import/controller_fw/*'"

# 3. Enable controller_fw (or qhs on stock firmware), verify QHS bit (byte 8 & 0x30), confirm trial
adb shell "su -c 'shizuka feature controller_fw on'"   # or: shizuka feature qhs on
adb shell "su -c 'shizuka dev hci 0x1d \"\"'"
adb shell "su -c 'shizuka trial confirm'"

# 4. Enable A2DP aptX Adaptive and quality_lock, confirming each trial
adb shell "su -c 'shizuka feature aptx on'"
adb shell "su -c 'shizuka trial confirm'"
adb shell "su -c 'shizuka feature quality_lock on'"
adb shell "su -c 'shizuka trial confirm'"

# 5. Enable LE Audio (aptX Adaptive LE) and confirm trial
adb shell "su -c 'shizuka feature qlea on'"
adb shell "su -c 'shizuka trial confirm'"

# 6. Configure LE Audio defaults and switch Dual Mode earbuds to LE Audio
adb shell "su -c 'shizuka qlea priority 48k'"
adb shell "su -c 'shizuka qlea quality auto5'"
adb shell "su -c 'shizuka qlea latency normal'"
adb shell "su -c 'shizuka qlea transport le'"

# 7. Observe live telemetry (or reopen CIS if anchor/L-R skew occurs)
adb shell "su -c 'shizuka --json status --observe'"
adb shell "su -c 'shizuka qlea restart'"

# 8. After any future reboot (features wait in pending_apply until triggered)
adb shell "su -c 'shizuka apply'"
```

## 6. Common Pitfalls

- Do not assume `tools/build-qlea.sh` output is shipped separately — it verifies that `native/qlea/samsung-dzif/*.S` still matches `profiles/samsung-sm-s931z-dzif/qlea.json` byte-for-byte.
- Do not assume `libbluetooth_jni.so` is mounted on stock during `shizuka dev probe` — if `aptx` or `qlea` is currently applied, the probe reports it as mounted and skips porting self-checks until disabled.
- Do not hold `BroadcastReceiver` threads during feature Apply (20–30 s causes ANR); receivers only enqueue IPC requests handled asynchronously by `HelperMain`.
- Keep `app/src/main/java/dev/shizuka/galaxy/root/FeatureManager.kt` as the sole owner of mounts and service restarts; CLI and UI submit requests via `Requests`.

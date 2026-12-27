# Z Flip5 (SCG23, OneUI 9) aptX Adaptive support — design

## Problem

1. **`overlapping segments` on app open.** `AppendPatcher.validate()` calls
   `Elf64.validateLoads(raw, 0x4000)`; that rounds every PT_LOAD range to 16 KB
   before checking overlap. Z Flip5's `libbluetooth_jni.so`
   (`2d68e5b0…`, OneUI 9 `CP2A.260605.016`) is 4 KB aligned:
   `0xe63000 + 0x40000 = 0xea3000`, next segment starts at `0xea3000`. Disjoint at
   4 KB, overlapping (`[0xea0000, 0xea4000)`) when rounded to 16 KB. The device
   runs 4 KB pages (a 4 KB-aligned stock lib cannot load on a 16 KB-page kernel).
   `GslPatcher` has the same hard-coded 16 KB check and fails the same way on
   `libar-gsl.so` (`0x36000 + 0x828`, then `0x37828`), only visible when
   `quality_lock` is actually applied (probe only analyzes).

2. **Installed module is the Fold8 (AOSP HAL) build.** The module's
   `native/aptx.json` matches `profiles/samsung-sm-f971b` (`hal_kind: aosp`,
   target `/vendor/lib64/libbluetooth_audio_session_aidl.so`). The Z Flip5 probe
   reports `bt audio hal : seh`, so aptX cannot work with that profile even after
   fixing the page check.

3. **Compatibility findings on the uploaded stock files**
   - S25's `jni` target (42 signature windows) matches the Z Flip5
     `libbluetooth_jni.so` uniquely: all 25 hooks, 2 dispatch sites, 4 patches
     (`before` bytes) and 14 lib addresses resolve. The S25 SEH jni payload can
     be ported by `AptxPort`.
   - S25's SEH `hal` hooks do not match the Z Flip5
     `libsehbluetooth_audio_session_aidl.so` (`7f1f9b20…`): `validate` is
     logically identical (only 2 prologue instructions reordered);
     `report_config` code differs. The SEH AIDL layout of the Z Flip5 build:
     `SehAudioConfiguration` union tag at `+0x60`, `a2dpConfig = 1`; S25's
     payload checks `cfg + 0x68 == 1`.
   - Other verified Z Flip5 SEH offsets: `SehCodecType` 9 = `APTX_ADAPTIVE`,
     `SehCodecConfiguration::CodecSpecific` tag 4 = `aptxAdaptiveConfig`,
     offload sessions 2 and 11, session type byte at `session + 0x28`.

## Design

### 1. Page-size-aware LOAD validation

- Add `Elf64.loadPage(phdrs)`: largest PT_LOAD `p_align`, clamped to
  `0x1000..0x4000`.
- `AppendPatcher.patch()` computes `stockPage` and `validate()` calls
  `Elf64.validateLoads(raw, stockPage)`.
- `GslPatcher.validate()` does the same.
- The metadata page and appended payload segments stay 16 KB aligned.

### 2. New profile `profiles/samsung-scg23/`

- `device.json`: `ro.product.model = SCG23`, `audio_hal_service =
  vendor.audio-hal`, `codec_types` / `init_rate_codes` inherited from the
  generic/S25 values.
- `aptx.json`:
  - `jni` target copied verbatim from `profiles/samsung-sm-s931z-dzif/aptx.json`
    (template stock `7158e06a…`; ported at runtime to the Z Flip5 build).
  - `hal` target: stock `/vendor/lib64/libsehbluetooth_audio_session_aidl.so`
    (`7f1f9b20…`), hooks `validate@0xf954` and `report_config@0x1a780`,
    signatures and `before` bytes generated from this stock, empty
    dispatch/patches/lib.
  - `hal_kind: seh`; `defines: ["-DS25_HAL_CONFIG_TAG_OFFSET=0x60"]`.
  - `metadata_va 0x1ff0000`, `payload_va 0x2000000`, backend `samsung-dzif`,
    build `rate 96000 / mode 4096 / r2 3` (same as S25).
  - `apk` path `/apex/com.android.bt/app/Bluetooth@CP2A.260605.016/Bluetooth.apk`,
    edits `bluetooth-apk.json` (resolved through the S25 fallback; the semantic
    patcher covers build differences).
- `native/aptx/samsung-dzif/payload.cpp`: replace the hard-coded `0x68` in
  `s25_report_config` with `S25_HAL_CONFIG_TAG_OFFSET` (default `0x68`).

### 3. CI and tests

- `.github/workflows/build.yml`: add `samsung-scg23` to the `profile` choices.
- Unit test in `BinaryPatcherHardeningTest`: a stock with two 4 KB-aligned RW
  LOAD segments contiguous at `0xea3000` passes `AppendPatcher.patch`; a
  16 KB-aligned genuinely overlapping stock still fails.

### 4. Delivery and verification

1. Fork `EmilyTsum/shizuka-galaxy` to `PetricWu`, branch
   `zflip5-aptx-support`.
2. `workflow_dispatch` with `profile=samsung-scg23`; download the module ZIP.
3. Device: flash ZIP, reboot, run `su -c 'shizuka dev probe'`, enable aptX,
   connect an aptX Adaptive device, report results; iterate if needed.

## Risks / open items

- `report_config` UPDATE path (latency tag strip) is inferred statically; needs
  on-device confirmation.
- `apk.stock_sha256` is informational (not checked at runtime); fill from the
  device if desired.
- `tested_patched_sha256` stays `null` until device verification.

## Out of scope

- `qlea btao` (LC3 format sites) and `qhs` NVM support for `hpnv21*`.

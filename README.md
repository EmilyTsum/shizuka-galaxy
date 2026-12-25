# Shizuka

A root module and companion app for Snapdragon Galaxy devices that enables aptX Adaptive / Lossless (A2DP) and aptX Adaptive LE (LE Audio), with per-earbud encoder quality locking.

Download the latest release from [GitHub Releases](https://github.com/EmilyTsum/shizuka-galaxy/releases). See [docs/adding-a-device.md](docs/adding-a-device.md) for multi-device support, hardware notes, and `shizuka dev probe`.

## Supported Devices

Verified on Galaxy S25 (`SM-S931Z`); Galaxy S25 Ultra (`SM-S938B`) uses the `samsung-sm-s938b` profile and inherits the S25 patch set. Other Snapdragon Samsung Galaxy devices automatically fall back to `samsung-qcom-generic` and port patches dynamically on-device (check compatibility with `shizuka dev probe`; see [docs/adding-a-device.md](docs/adding-a-device.md)). Exynos and MediaTek Galaxy models are excluded even when paired with a Qualcomm wireless chip.

**Galaxy Z Fold8 (`SM-F971B`) — experimental**: the `samsung-sm-f971b` profile includes the Ganges QHS NVM overlay, dynamic QLEA patching, and an AOSP Bluetooth Audio HAL aptX Adaptive payload (`SHIZUKA_PROFILE=samsung-sm-f971b tools/build-module.sh`). aptX Adaptive HQ/Lossless and direct Lossless switching have been tested on a device, as has Adaptive LL at 48 kHz / 24-bit; classic aptX LL remains unavailable. Quality lock is temporarily disabled on Fold8 (`quality_lock_supported: false`) until its S25-derived init rate codes/hook are verified with the AOSP HAL. QLEA requires a headset with aptX Adaptive LE support (stock LC3 works with the QLEA feature on and priority `lc3`); the LE link graph reuses the preallocated DSP ring. QHS/QLEA and the dynamic JNI/QLEA port path still need more on-device verification.

## Features

Each feature is toggled individually in the app (first activation runs as a trial with automatic rollback):

- **aptX Adaptive**: enables aptX Adaptive (up to 96 kHz / 24-bit), aptX Lossless, and aptX HD over A2DP
- **Quality lock**: locks A2DP aptX Adaptive encoder level per earbuds and mode
- **Controller firmware**: uses newer Bluetooth firmware for the same chip (includes QHS)
- **QHS**: enables QHS alone on stock firmware
- **aptX Adaptive LE**: enables aptX Adaptive (48 kHz Lossless, 96 kHz) and low-latency game mode (LC3 7.5 ms, `lc3_ll`) over LE Audio, with QHS 3–6 profiles, 4-step transport latency (~104 / 74 / 29 / 14 ms), and CIS reopen (`shizuka qlea restart`) without restarting Bluetooth

Also includes an LE Audio / A2DP Quick Settings tile, a playback status notification, and a CLI (`shizuka help`).

## Install

1. Download `shizuka-galaxy-<version>.zip` from [GitHub Releases](https://github.com/EmilyTsum/shizuka-galaxy/releases), flash it in KernelSU / APatch / Magisk, and reboot.
2. Open the auto-installed Shizuka app and grant it root access in your root manager.
3. Turn on features in the app (first run is a trial that reverts automatically if not kept).
4. After each reboot, features wait for manual apply via the notification, the app, or `shizuka apply`.

Only patch definitions are packaged; vendor binaries are patched on the device and never redistributed. Uninstalling restores modified system properties on the next boot (uninstall the app separately).

For aptX Lossless and aptX Adaptive LE QHS rates, enable either `qhs` or `controller_fw` (mutually exclusive, since `controller_fw` already enables QHS). For `controller_fw`, copy your own matching WCN7850 `hmtbtfw20.tlv` and `hmtnv20.b39` pair into `/data/adb/shizuka_galaxy/import/controller_fw/` (verified by SHA-256 against `profiles/*/controller-fw.json`; see [AGENTS.md](AGENTS.md) for the full bring-up guide).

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

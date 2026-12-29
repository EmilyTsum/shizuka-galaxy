# Shizuka

A root module and companion app for Snapdragon Galaxy devices that enables aptX Adaptive / Lossless (A2DP) and aptX Adaptive LE (QLEA), with per-earbud encoder quality locking.

## Supported Devices

Verified on Galaxy S25 (`SM-S931Z`). Galaxy S25 Ultra (`SM-S938B`) uses the `samsung-sm-s938b` profile and inherits the S25 patch set. Other Snapdragon Galaxy devices fall back to `samsung-qcom-generic` and port patches dynamically on-device; check compatibility with `shizuka dev probe` (see [docs/adding-a-device.md](docs/adding-a-device.md)). Exynos and MediaTek Galaxy models are excluded even when paired with a Qualcomm wireless chip.

Galaxy Z Fold8 (`SM-F971B`, AOSP Bluetooth Audio HAL) has an experimental `samsung-sm-f971b` profile built as `shizuka-galaxy-<version>-fold8.zip`. On-device testing covers aptX Adaptive HQ/Lossless, direct Lossless switching, and Adaptive LL at 48 kHz / 24-bit; classic aptX LL is unavailable and quality lock is disabled for now. Stock LC3 works with QLEA enabled (`lc3` priority), while aptX Adaptive LE and Ganges QHS still need further on-device verification.

Galaxy Z Flip5 (`SCG23` / `SM-F731D`, Kalama / Hastings, Samsung SEH HAL) has a community-contributed `samsung-scg23` profile built as `shizuka-galaxy-<version>-scg23.zip`, covering A2DP aptX Adaptive / Lossless, quality lock, and Hastings QHS.

## Features

Each feature can be toggled individually in the app, and first activation runs as a trial with automatic rollback.

- aptX Adaptive (up to 96 kHz / 24-bit), aptX Lossless, and aptX HD over A2DP, plus opt-in automatic switch to aptX Lossless (44.1 kHz / 16-bit) on connect
- Per-earbud, per-mode A2DP aptX Adaptive encoder quality lock
- Newer Bluetooth controller firmware for the same chip (includes QHS and an on-device WCN7850 ISO pool work-stealing patch that eliminates FT>=7 L/R sync skew), or QHS alone on stock firmware
- aptX Adaptive LE (QLEA) with 48 kHz Lossless, 96 kHz, and LC3 7.5 ms low-latency game mode (`lc3_ll`), QHS 3–6 profiles, 5-step transport latency (~119 / 104 / 74 / 29 / 14 ms), and CIS reopen (`shizuka qlea restart`) without restarting Bluetooth
- LE Audio / A2DP Quick Settings tile, playback status notification, and CLI (`shizuka help`)

## Install

1. Flash `shizuka-galaxy-<version>.zip` (or `shizuka-galaxy-<version>-fold8.zip` on Fold8 / `shizuka-galaxy-<version>-scg23.zip` on Z Flip5 SCG23) in KernelSU / APatch / Magisk and reboot.
2. Open the auto-installed Shizuka app and grant root access in your root manager.
3. Enable features in the app. After each reboot, enabled features wait for manual apply via the notification, the app, or `shizuka apply`.

Only patch definitions are packaged; vendor binaries are patched on the device and never redistributed. Uninstalling restores modified system properties on the next boot (uninstall the app separately).

For aptX Lossless and QLEA QHS rates, enable either `qhs` or `controller_fw` (mutually exclusive, since `controller_fw` already enables QHS). For `controller_fw`, copy your own matching WCN7850 `hmtbtfw20.tlv` and `hmtnv20.b39` pair into `/data/adb/shizuka_galaxy/import/controller_fw/` (verified by SHA-256 against `profiles/*/controller-fw.json`; see [AGENTS.md](AGENTS.md)).

## Build

Requires Android SDK, NDK `26.1.10909125`, JDK 17 or 21, Docker, Python 3, and `zip`:

```bash
# Standard S25 / S25 Ultra (Samsung SEH HAL)
tools/build-module.sh

# Experimental Galaxy Z Fold8 (AOSP HAL)
SHIZUKA_PROFILE=samsung-sm-f971b tools/build-module.sh

# Galaxy Z Flip5 SCG23 (Samsung SEH HAL)
SHIZUKA_PROFILE=samsung-scg23 tools/build-module.sh
```

Outputs `out/shizuka-galaxy-<version>.zip`.

## Disclaimer

- This module modifies system components with root access. Use at your own risk.
- Unofficial project, not affiliated with Samsung, Qualcomm, or Xiaomi.
- Vendor binaries and firmware are not redistributed.

## License

GPL-3.0-or-later ([LICENSE](LICENSE)). OneUIProject design libraries are MIT / Apache-2.0.

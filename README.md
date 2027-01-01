# Okavango E01 CarPlay

Native wired and wireless Apple CarPlay for verified Geely Okavango E01 head
units, without an external CarPlay dongle. The production application is
**CarPlay**, package `com.okavango.carplay`; the current release line is
**1.1.0**.

> [!IMPORTANT]
> This independent, unofficial project is not affiliated with Geely or Apple.
> Wireless CarPlay is firmware- and hardware-specific. Test while parked and
> retain a working factory configuration.

## Features

- Wired and internal-Bluetooth wireless CarPlay
- Background Bluetooth preparation and automatic connection
- Automatic compatible iPhone selection and factory hotspot management
- Automatic stock factory Bluetooth restoration after Wi-Fi handoff
- Siri, microphone, calls, music and steering-wheel controls
- Factory audio integration and instrument-cluster music metadata
- Fullscreen, display zoom and frame-rate settings
- Live connection status, synchronized quick controls and diagnostics export

## Screenshots

![Home screen](docs/screenshots/e01-home.png)

| Settings overview | Connection |
| --- | --- |
| ![Settings overview](docs/screenshots/e01-settings.png) | ![Connection settings](docs/screenshots/e01-settings-connection.png) |

| Display | Audio |
| --- | --- |
| ![Display settings](docs/screenshots/e01-settings-display.png) | ![Audio settings](docs/screenshots/e01-settings-audio.png) |

The live production build also provides dedicated
![vehicle integration settings](docs/screenshots/e01-settings-vehicle.png).

## Compatibility

### Verified development hardware

- Vehicle: Geely Okavango
- Head unit: E01 / Neusoft, product device `VF12LQJ`
- Platform: MT6735
- Android: 5.1.1 / API 22
- Firmware: `SWVX11A0126H5173.00036`
- Display tested: 1920 × 720
- Architecture: armeabi-v7a

Other E01 variants and firmware revisions are not guaranteed compatible.
Community reports from other hardware remain unverified until reproduced with
matching logs and hardware details.

## Installation

1. Download the signed `Oka-E01-CarPlay-v1.1.0.apk` from the
   [v1.1.0 GitHub release](https://github.com/Jheenz/Okavango-E01-CarPlay/releases/tag/v1.1.0).
2. Copy it to the head-unit file manager and install it while parked.
3. Confirm the app opens as **CarPlay** and shows **Version 1.1.0**.
4. Upgrade in place when the package and production signing certificate match.
   This normally preserves settings and trusted-device records. Uninstalling
   first removes them.

Development builds are separate: **CarPlay Dev**, `1.1.0-dev`.

## Wireless setup

1. Pair the iPhone once in the vehicle's factory Bluetooth settings.
2. Confirm the iPhone is connected to the vehicle Bluetooth.
3. Enable **Auto Connect** in CarPlay.
4. If factory hotspot details are not detected, open
   **Settings → Connection → Hotspot setup** and save them.
5. Launch CarPlay. The app prepares factory Bluetooth/GOC, waits for a
   connected compatible iPhone, enables the hotspot and completes Wi-Fi
   handover automatically.

On the verified vehicle, wireless ADB disconnects when the factory hotspot is
activated. The on-device supervisor and journal continue independently.

## Wired setup

Connect an unlocked iPhone with a data-capable USB cable and select
**Connect via USB**. Accept Android USB permission and the iPhone's normal
Trust and CarPlay prompts. The app attempts bounded recovery when a data
session fails but the iPhone remains physically attached.

## Troubleshooting

- **Preparing Bluetooth:** allow the GOC socket and Nforetek PTY readiness
  checks to complete.
- **Connect your iPhone to GEELY_BT:** this is the normal waiting state when no
  compatible HFP/A2DP iPhone is connected.
- **Hotspot failure:** verify saved SSID/password and allow the factory `ap0`
  interface to obtain IPv4.
- **USB data-session failure while charging:** keep the cable attached while
  automatic recovery runs.
- **Black screen after app switching:** v1.1.0 requests an H.264 keyframe after
  Surface recreation; physical parked confirmation is required before this is
  marked resolved.
- **Repeated Trust prompt:** Lockdown pairing records are stored per iPhone
  identity; two-phone switching still requires physical confirmation.

Export logs from **Settings → Diagnostics → Export connection logs**.
Passwords, authentication material and long device identifiers are redacted.

## Safety and restoration

Wireless startup temporarily runs a hash-verified, stock-derived GOC candidate
under a bounded supervisor. It does not modify `/system` and does not permanently
replace the factory daemon. The restricted socket is application-group scoped.
Stock GOC is restored after Wi-Fi handoff, failure, cancellation, timeout or
application termination.

If restoration is incomplete, restart the head unit normally and verify factory
Bluetooth calls/music before retrying. Never modify `/system`, disable security
enforcement or run an unverified privileged command.

## Known limitations

- Full instrument-cluster maps and album artwork remain paused.
- Wireless compatibility is currently verified only on the stated VF12LQJ
  hardware and firmware.
- Ignition-off, standby and cold-boot recovery require parked validation.
- Wired recovery, launcher-resume and two-iPhone trust behavior require
  physical regression confirmation.
- Some factory Wi-Fi/Bluetooth state still requires the vehicle's built-in
  settings.

## Release and development notes

- [v1.1.0 release notes](docs/RELEASE-v1.1.0.md)
- [v1.0.0 published release notes](docs/RELEASE-v1.0.0.md)
- [E01 development notes](docs/OKAVANGO-DEVELOPMENT.md)
- [Local build inputs](build-inputs/README.md)

## Credits and licenses

- The receiver is based on [Coorlay by otnep](https://github.com/otnep/coorlay),
  which builds on [DiPlay](https://github.com/shihabal3amri/DiPlay) and
  [xcertplay by shilapi](https://github.com/shilapi/xcertplay).
- E01 integration and cockpit work reference
  [MarioZero99/DiPlay-Geely-E01](https://github.com/MarioZero99/DiPlay-Geely-E01).
- [GPL-3.0](LICENSE), [upstream notices](docs/upstream/THIRD_PARTY_NOTICES.md)
  and the [DiAuto AGPL-3.0 notice](docs/licenses/DiAuto-AGPL-3.0.txt) apply to
  their respective code.
- Dependency licenses remain under [docs/licenses/dependencies](docs/licenses/dependencies).
- CarPlay, iPhone and the green CarPlay artwork are Apple marks/artwork. Geely
  and Okavango are Geely marks. This project is independent of Apple, Geely and
  Neusoft.

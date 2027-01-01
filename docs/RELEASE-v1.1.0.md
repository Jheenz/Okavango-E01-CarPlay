# Okavango E01 CarPlay v1.1.0

Draft release notes. Do not publish until the signed APK passes parked validation
and the redistribution/signing authorization gate.

## What's new

- Native wireless CarPlay through the original VF12LQJ Goodocom controller.
- Automatic factory Bluetooth preparation, iPhone detection and hotspot
  management.
- Faster wireless startup and supervised stock daemon restoration.
- English-only UI and refreshed connection-status dashboard.
- Synchronized Auto Connect, Fullscreen and Display Zoom quick controls.
- Bounded wired USB recovery, per-iPhone Lockdown pairing records and
  Surface/keyframe recovery for factory-launcher transitions.

## Wireless CarPlay

The app prepares the verified stock-derived GOC candidate in the background,
waits for a genuinely connected compatible iPhone, enables the configured
factory hotspot, completes RFCOMM/iAP2/MFi, hands CarPlay to Wi-Fi and restores
stock GOC. The same production APK retains wired CarPlay and factory Bluetooth.

## Connection speed

On our tested `VF12LQJ` vehicle, targeted PTY discovery reduced GOC readiness
from approximately 78 seconds to 20–22 seconds. The measured request-to-first-
CarPlay-frame result was approximately 41 seconds. These are test-vehicle
measurements, not guarantees for other firmware or iPhones.

## Home screen and settings

The home screen now includes live Bluetooth, iPhone and hotspot status plus
quick Auto Connect, Fullscreen and Display Zoom controls. Connection screens use
Preparing Bluetooth, Connect your iPhone, Connecting and Connected states.
Development diagnostics remain available without exposing protocol details in
the normal connection flow.

## Reliability improvements

- Authoritative HFP/A2DP connected-state checks before hotspot activation.
- Strict GOC socket/state matching and duplicate-preparation prevention.
- App-owned hotspot cleanup and prior Wi-Fi-state restoration.
- Persistent bounded lifecycle logs and redaction.
- Per-iPhone wired Lockdown records.
- Surface recreation requests an H.264 keyframe.
- Transient USB data failures are distinguished from physical disconnection.

These code paths require the physical regression matrix below before they can be
described as resolved.

## Version

- Development: `1.1.0-dev`
- Release: `1.1.0`
- Android `versionCode`: `19`
- Package: `com.okavango.carplay`
- Target: VF12LQJ / Android 5.1.1 / API 22 / ARMv7

## Published v1.0.1 integrity

The GitHub v1.0.1 release points to `coolray43-release.apk`.

- Actual uploaded SHA-256:
  `eee1a1d514e01450e288be6ca8232d488ed933b027e89b03f09f3b2f57e5eafd`
- SHA-256 currently written in the release body:
  `582369a2fc964cfb5e4482dec86e721a8c7262f030986814ee2bd1ea0b29fe94`
- Uploaded APK internal version: `1.0.0`, code `17`
- v1.0.0 APK internal version: `1.0.0`, code `17`
- Both APKs have the same package and release certificate SHA-256:
  `4eb59d76c08c728ff9f53db6d58cf6a9b8686b09446600b754cd0c148692172a`

The published v1.0.1 asset was therefore not the expected version 1.0.1 package.
The asset is preserved unchanged. Direct installation of an APK with the same
signature and matching package should retain app-private settings, identity and
pairing records; uninstall/reinstall does not preserve them.

## Wireless integrity baseline

The v1.1.0 development line preserves the validated VF12LQJ stock-derived
candidate and original hashes:

- candidate:
  `0d74f38fae3b7de919707ffc94da7fe7effcc9faec25e8bebb56ebf0a1852788`
- stock:
  `5edf2271550e7b1ee862ecc06528d94325d18c2040994cf53476db85bee0a58f`

Measured parked baseline:

- GOC readiness: approximately 20–22 seconds
- first CarPlay frame after request: approximately 41 seconds
- stock GOC restored after Wi-Fi handoff

## Required pre-publication checks

- repeat wired and wireless cycles;
- factory launcher/resume without a black frame;
- USB data-session recovery with the cable still attached;
- two trusted iPhones, one at a time;
- ignition OFF/ON, standby and cold boot;
- calls, music, Siri, microphone and steering controls;
- final APK asset audit with authorized MFi and native distribution inputs;
- release certificate verification and independently generated checksum.

## Installation and upgrade

Install the signed `Oka-E01-CarPlay-v1.1.0.apk` while parked. To upgrade an
existing production package, install it over the current `com.okavango.carplay`
installation without uninstalling. This preserves app-private settings and
pairing records when package/signing identity is unchanged.

## Compatibility

- Verified: Geely Okavango E01, VF12LQJ, MT6735, Android 5.1.1/API 22
- Verified firmware: `SWVX11A0126H5173.00036`
- Verified display: 1920 × 720, ARMv7
- Other E01/firmware variants remain community-reported until reproduced.

## Known limitations

- Full instrument-cluster maps and album artwork remain paused.
- Wireless support is not guaranteed for all E01 firmware variants.
- Launcher-return black-screen recovery, wired recovery without unplugging and
  two-iPhone trust switching are implemented but not yet physically confirmed.
- Ignition, short standby, cold boot and repeated automatic reconnect recovery
  remain pending physical validation.

## APK checksum

Current signed production candidate SHA-256:

`251b09ead26cb4cc9c812a8aa60655f8b6fe0b877931e0e2e3eabdcd24ff1589`

This is a pre-physical-validation candidate checksum, not a published-release
checksum. Rebuild and regenerate it after any source or asset change. Do not copy
the existing v1.0.1 checksum: that published asset's checksum and internal version
are documented below as inconsistent.

## Signing verification

The v1.1.0 candidate verifies with Android APK Signature Scheme v1 and v2 and
uses the same 3072-bit release certificate as v1.0.0 and v1.0.1:

`4eb59d76c08c728ff9f53db6d58cf6a9b8686b09446600b754cd0c148692172a`

No replacement key was generated. The signing store and credentials remain
outside the repository in the documented private signing directory. The APK
verification command uses minimum API 22.

## Supervisor harness output

The occasional `Terminated: 15` line is expected cleanup: the harness or
restoration path sends SIGTERM to the temporary AP-channel monitor/candidate,
then verifies `RESTORED`, stock process restoration and socket removal. The
overall harness must still end with `supervisor harness: PASS`; otherwise the
test is a failure.

## Credits

Coorlay, otnep, xcertplay, DiPlay, MarioZero99/DiPlay-Geely-E01 and their
contributors; see the repository license and third-party notices.

## Important notice

This is the first public release with native wireless CarPlay support. The
application has been tested on a Geely Okavango E01, but users may encounter
bugs, connection failures, performance variation or firmware-specific
compatibility problems. This independent project is under active development
and is not affiliated with Geely or Apple.

When reporting an issue, include vehicle model, head-unit firmware, iPhone/iOS
version and exported redacted diagnostic logs.

Signing keys, source private credentials and diagnostic dumps must not be
distributed. The development integrated build packages approved MFi and GOC
runtime inputs, so their redistribution authorization must be confirmed before
creating a public APK.

# Okavango E01 CarPlay v1.1.0

Development-only release preparation. Do not publish until physical parked validation
and redistribution authorization are complete.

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

## Wireless baseline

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

Signing keys, source private credentials and diagnostic dumps must not be
distributed. The development integrated build packages approved MFi and GOC
runtime inputs, so their redistribution authorization must be confirmed before
creating a public APK.

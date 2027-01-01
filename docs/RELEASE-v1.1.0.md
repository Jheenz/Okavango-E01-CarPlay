# v1.1.0 — Native Wireless CarPlay Update

## What's new

- Native wireless CarPlay through the original VF12LQJ Goodocom controller.
- Automatic factory Bluetooth preparation, iPhone detection and hotspot
  management.
- Faster wireless startup and supervised stock daemon restoration.
- English-only UI and refreshed connection-status dashboard.
- Synchronized Auto Connect, Fullscreen and Display Zoom quick controls.
- Bounded wired USB recovery, per-iPhone Lockdown pairing records and
  Surface/keyframe recovery for factory-launcher transitions.
- Pair New iPhone and Restore Factory Bluetooth controls.
- Day, Night, Auto and Scheduled appearance modes.
- Independent display density/zoom and video-resolution handling.
- Navigation audio ducking with configurable music reduction.
- Automatic stalled-handoff timeout and retry recovery.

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

## Connecting wirelessly

1. Install or update the CarPlay application.
2. Enable Bluetooth and Wi-Fi on the iPhone.
3. Pair the iPhone through the factory vehicle Bluetooth settings using
   `GEELY_BT` or the vehicle's configured Bluetooth name.
4. Ensure the iPhone is actually connected to vehicle Bluetooth, not only saved
   as a paired device.
5. Open CarPlay and configure the vehicle hotspot in Connection Settings if
   required.
6. Select Wireless connection or enable Auto Connect.
7. Wait while the application prepares the Bluetooth transport.
8. Accept the CarPlay permission prompt on the iPhone, if shown.
9. The application handles the supported hotspot connection and CarPlay startup.

Initial preparation can take several seconds or longer depending on the head
unit. Avoid repeatedly pressing Wireless while preparation is in progress. For
another iPhone, use Pair New iPhone and restore factory Bluetooth before pairing
when necessary.

## Reliability improvements

- Authoritative HFP/A2DP connected-state checks before hotspot activation.
- Strict GOC socket/state matching and duplicate-preparation prevention.
- App-owned hotspot cleanup and prior Wi-Fi-state restoration.
- Persistent bounded lifecycle logs and redaction.
- Per-iPhone wired Lockdown records.
- Surface recreation requests an H.264 keyframe.
- Transient USB data failures are distinguished from physical disconnection.

Stock-first pairing, the second-iPhone retry, stock restoration and the
20–22-second readiness path were physically exercised. The release also
contains additional recovery, appearance, density and navigation-audio features
that still require broader vehicle validation.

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

## Remaining physical validation

- repeated wired/wireless cycles across additional iPhones and firmware states;
- factory launcher/resume without a black frame in all transitions;
- prolonged USB data-session recovery with the cable still attached;
- ignition OFF/ON, standby and cold boot;
- extended persistent-GOC coexistence with HFP, A2DP and AVRCP;
- complete Apple Maps, Google Maps and Waze navigation-ducking verification.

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

- Wireless CarPlay support is firmware-specific; not every Geely E01 variant
  has been tested.
- Initial wireless connection may take longer while the Bluetooth service
  initializes.
- New iPhones must first be paired and connected through the original factory
  Bluetooth service.
- Switching between multiple iPhones may require reconnecting through the
  vehicle Bluetooth settings.
- Persistent Bluetooth transport is experimental and disabled by default.
- If factory Bluetooth becomes unavailable, use Restore Factory Bluetooth or
  restart the head unit.
- Automatic reconnection may not succeed in every situation.
- Instrument-cluster map projection and album artwork are not supported in this
  release.
- Day/night Auto follows verified factory UI mode where available, with a local
  time fallback.
- Users may encounter firmware-specific bugs, especially on untested variants.

## APK checksum

Signed production APK SHA-256:

`cf3899f871311c9c76c9ea3c332321becf3096c4b3d4fe844e1a23c584ab6b4a`

This checksum identifies the production-signed `Oka-E01-CarPlay-v1.1.0.apk`
release artifact. Do not copy the existing v1.0.1 checksum: that published
asset's checksum and internal version are documented below as inconsistent.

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

While this release provides working wired and native wireless CarPlay on tested
Geely E01 head units, development is ongoing. Some users may experience
connection delays, Bluetooth pairing issues or other unexpected behavior
depending on their vehicle firmware. Please report issues with diagnostic logs
to help improve future releases.

When reporting an issue, include vehicle model, head-unit firmware, iPhone/iOS
version and exported redacted diagnostic logs.

Signing keys, source private credentials and diagnostic dumps must not be
distributed. This independent project is not affiliated with Geely or Apple.

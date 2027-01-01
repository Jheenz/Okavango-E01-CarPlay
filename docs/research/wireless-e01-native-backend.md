# VF12LQJ native GOC Bluetooth backend

## Scope

This is offline evidence for firmware:

- device: `VF12LQJ`
- Android: 5.1.1 / API 22
- daemon: `/system/bin/gocsdk`
- size: 2,845,760 bytes
- SHA-256: `5edf2271550e7b1ee862ecc06528d94325d18c2040994cf53476db85bee0a58f`

No original binary was modified or executed.

## Original architecture

The factory application path is:

```text
com.neusoft.geely.btphone.nf BtManagerService
  -> com.nforetek.bt service Binder APIs
  -> process-local GocsdkService / GocsdkCommandSender
  -> Nforetek-owned /dev/goc_serial PTY reader
  -> native /system/bin/gocsdk serial dispatcher
  -> host Goodocom HCI/L2CAP/RFCOMM profile stack
  -> /dev/goc_stpbt
  -> MT6735 COMBO MediaTek controller transport
```

The recovered Nforetek APK uses `/dev/goc_serial` directly through
`libserial_goc.so` unless its `use_socket` fallback is enabled. That flag is
`false` in the recovered build. A second ordinary APK must therefore not open
the PTY as a competing reader.

The native Bluetooth stack executes in the `gocsdk` process. It is not delegated
to Bluedroid. The daemon embeds HCI, L2CAP, SDP, RFCOMM and profile state
machines. `/dev/goc_stpbt` is the only observed controller-facing device and has
group `bluetooth:radio`. `libbluetooth_mtk.so` and `libbluetoothdrv.so` provide
the MT6735 controller transport.

The daemon reports module identity `MD705`. The configuration identifies the
command family as Goodocom BC6/AT# with a GOC 1.0 version string.

UUID128 service discovery is host-daemon functionality. The controller path
remains HCI/RFCOMM/L2CAP; there is no evidence that the iAP2 UUID or UUID128 SDP
search is implemented in separate controller firmware.

## Stock native control flow

Relevant stock ELF virtual addresses:

| Address | Function |
| --- | --- |
| `0x35784` | `goc_socket_start` |
| `0x358de` | gated `goc_spp` listener startup |
| `0x35364` | local-socket listener helper |
| `0x35a1c` | client SPP handler |
| `0x35d08` | `spp_socket_thread` |
| `0x46c90` | app-to-SPP binary send |
| `0x46d34` | socket SPP connection entry |
| `0x46e04` | connected-client disconnect |
| `0x46fec` | SPP event dispatcher |
| `0x49b30` | old 28-byte SPP request constructor |
| `0x64c98` | UUID16 SDP request envelope |
| `0x64cc8` | UUID16 SPP activation |
| `0x69e1c` | `cmSdcUuid128RfcSearchReqHandler` |

The SPP listener has a ten-client table. A client sends exactly twelve ASCII
hexadecimal address digits. The daemon parses that value into the internal
eight-byte Bluetooth-address slot and then invokes the ordinary SPP connector.
There is no app-level selector or UUID in the stock framing.

The stock SPP connector constructs a request whose service UUID is
`0x00001101`. The socket startup, socket handler, client data thread and data
routing are all independently present, but listener/thread startup reaches
predicate `0xbe0ec`, which returns zero unconditionally.

Inbound and outbound data are raw:

```text
goc_spp client write
  -> 0x46c90
  -> stack SPP data envelope
  -> RFCOMM

RFCOMM SPP_DATA_IND
  -> 0x46fec / 0x46ea0
  -> 0x46a50
  -> 0x35f40
  -> goc_spp client write
```

No framing conversion, hex encoding or text conversion occurs on the data path.
The stock native daemon already has a suitable `BlockingDuplexByteStream`
carrier once a custom-UUID connection is established.

## Reference behavior

### GeekPlay

`gocsdk-spp-unified-v3` preserves the stock profile machinery and changes the
socket contract to:

```text
byte 0   = 1 (iAP2 UUID128) or 2 (Serial Port UUID16)
bytes 1..12 = compact ASCII Bluetooth address
```

Selector 2 reaches the ordinary 28-byte SPP request. Selector 1 constructs a
44-byte request:

```text
+00  u16  0x000f
+02  handle
+04  8-byte packed peer address
+0c  u32  2
+10  10-byte local Bluetooth address data
+1a  16-byte iAP2 UUID
+2a  u16  1
```

The UUID bytes are:

```text
00 00 00 00 de ca fa de de ca de af de ca ca fe
```

### 06Link

06Link retains the twelve-byte address-only handshake and redirects both
socket connection calls to an appended ARM Thumb code segment. That segment
constructs the same 44-byte UUID128 request. It is iAP2-only and does not
preserve the ordinary socket SPP selection branch.

### Common result

Neither reference replaces HFP, A2DP, AVRCP, pairing or the controller transport.
The enabling change is limited to:

1. making the existing `goc_spp` listener run;
2. parsing one optional service selector;
3. building the UUID128 request instead of the UUID16 request;
4. leaving the raw data and disconnect paths unchanged.

## E01 architecture decision

Approach priority:

1. **Ordinary APK over the original daemon**
   - No supported stock interface is currently available.
   - Enabling only a Binder method would not help because the native listener is
     not started and its connector is UUID16-only.
2. **Authorized companion service**
   - A service can mediate the protocol only if it owns a new privileged bridge.
   - Merely wrapping Nforetek `CommandSppImp` is not transport.
3. **Configuration-only enablement**
   - No property/config input is read by predicate `0xbe0ec`.
   - The present `config.ini` cannot switch the gate or select UUID128.
4. **Stock-derived VF12LQJ native extension**
   - Most promising deployable route.
   - Requires a root/system-privileged installer and daemon restart to install an
     ARM32 stock-derived replacement or launch an appended companion executable.
   - It should derive from the pinned VF12LQJ binary, not transplant GeekPlay or
     06Link binaries.

## Offline application implementation

`E01GocSppProtocol` implements the dual-selector contract:

```text
01 || 12-byte address -> iAP2
02 || 12-byte address -> Serial Port
```

`E01GocSppTransport`:

- rejects UUIDs other than iAP2 or Serial Port before opening a socket;
- validates and normalizes the Bluetooth address;
- retries only unavailable/refused listener errors;
- closes failed socket attempts;
- preserves binary data without text conversion;
- owns and closes only its client connection;
- remains disabled in `available()` and `open()`.

`E01GocSerialTransport` now requires the gateway to receive the requested
UUID explicitly. A gateway cannot silently downgrade an iAP2 request to
ordinary SPP.

## Offline candidate v1

The first reproducible candidate is derived exclusively from the pinned stock
ELF. It is produced by `tools/vf12lqj-goc/patch_gocsdk.py` and stored only in
the private workspace:

```text
size:   2845760
sha256: 0d74f38fae3b7de919707ffc94da7fe7effcc9faec25e8bebb56ebf0a1852788
```

The earlier `18886e728…` candidate is rejected. Its selector occupied byte 5 of
the packed MAC. The audited candidate stores the selector in the existing
per-client handshake slot and leaves the packed MAC unchanged.

The candidate changes 180 bytes across ten declared ranges:

| Change | Stock VMA |
| --- | --- |
| increase partial handshake capacity to 13 bytes | `0x35a7e` |
| reject zero/error reads before length accumulation | `0x35a86` |
| wait for 13 bytes before parsing | `0x35a90` |
| parse the address from offset 1 | `0x35aae` |
| validate ASCII hex and store selector 1/2 | `0x35ab6` |
| dispatch the UUID-specific request constructor | `0x46d92` |
| enable the existing SPP feature predicate | `0xbe0ec` |
| extend executable PT_LOAD #2 | ELF program header |
| insert stock-derived bridge | `0x2add20` |

The 172-byte bridge occupies the original zero file gap after executable
PT_LOAD #2. The segment extent is extended over that gap; no load segment is
added, no dependency changes, and no `.rodata` bytes are overwritten.

`validate_gocsdk.py` independently verifies the hashes, unchanged ELF identity
and dependencies, exact changed ranges, executable/non-writable bridge region,
gate/handshake/dispatch control flow, stock ordinary-SPP route and the UUID128
request fields.

`emulate_candidate.py` additionally executes the injected Thumb bridge in
Unicorn with mocked native allocator, local-address and copy calls. It verifies
selector isolation, malformed-selector/address rejection, nonpositive read
cleanup, UUID128 request fields, selector-2 dispatch, stack alignment and
callee-saved registers. This is CPU execution of the new bridge, not a full
daemon or controller test.

Reproduction:

```sh
python3 tools/vf12lqj-goc/patch_gocsdk.py \
  --input .private/wireless/e01-bluetooth-research/stock-native/gocsdk \
  --output .private/wireless/candidates/vf12lqj-goc-v1/gocsdk \
  --manifest .private/wireless/candidates/vf12lqj-goc-v1/manifest.json

python3 tools/vf12lqj-goc/validate_gocsdk.py \
  --original .private/wireless/e01-bluetooth-research/stock-native/gocsdk \
  --candidate .private/wireless/candidates/vf12lqj-goc-v1/gocsdk \
  --manifest .private/wireless/candidates/vf12lqj-goc-v1/manifest.json
```

### Native memory and ownership review

- The stock client buffer remains bounded by the original `0x404` stack
  workspace. Reads request only the missing portion of the 13-byte handshake.
- Partial reads remain accumulated in the existing per-client slot.
- Selector values other than 1 or 2 follow the invalid-client path.
- The original address parser still receives exactly 12 digits.
- UUID128 requests use the stock allocator convention and allocate 44 bytes.
- Raw outbound, inbound and disconnect functions are unchanged.
- Client close invokes the existing SPP disconnect/session cleanup.
- The stock listener remains a ten-client bounded table.

The modified `0xbe0ec` predicate has four direct callers, all in the stock SPP
subsystem:

- SPP queue/instance registration at `0x1ac24`;
- SPP listener creation at `0x358de`;
- SPP client handler at `0x35a32`;
- SPP thread at `0x35d3a`.

The registration caller is not bypassed: the listener and queue/thread data
must be initialized together. The predicate remains shared rather than
selectively forcing only socket creation.

The listener is created as mode `0666`. Once enabled, any local UID permitted by
the directory and SELinux policy can connect to it. The intended application is
the only test client; the permissive DAC mode remains a native design risk.

The remaining static risk is use of the daemon's existing hidden allocator and
queue ownership conventions. Offline disassembly verifies their arguments and
consumers, but cannot prove every allocation-failure or asynchronous timing edge
on live firmware.

### Integrated disabled build

Offline integrated debug APK:

```text
size:   9060113
sha256: e7a614b47fd2c3acbbd1c884872d2117f3e45c4751e3dd9b7ef6f8e126493cb1
```

It contains the application-side transport contract but no provisioned MFi
assets. `E01GocSppTransport.available()` remains `false`, so it cannot activate
or open the native endpoint.

## Privilege and reversible temporary test

The ordinary APK cannot execute this candidate. `/dev/goc_stpbt` is
`0660 bluetooth:radio`, `libnvram` access is required, and the original daemon
runs as root under an init service. A normal APK, Bluetooth permission,
ExtraUtils transaction or serial-file permission is insufficient.

The preferred physical experiment is a temporary privileged launch:

1. verify the stock file hash, service identity and original backup;
2. stop only `gocsdk` and wait for its PTY/controller descriptors to disappear;
3. launch the hash-verified candidate from a private executable path with the
   original service environment and working directory;
4. wait for one candidate process, factory Nforetek PTY connection and
   `goc_spp` listener;
5. perform the parked acceptance sequence without writing `/system`;
6. stop the candidate on completion, failure or timeout;
7. restart the original `gocsdk` init service;
8. re-read the original hash, process state, profiles and socket list.

This temporary mode still requires root or an equally privileged trusted vendor
service. Direct controller access granted to the app is not selected.

Collected evidence identifies `ExtraUtilsService` as the factory
`com.neusoft.alfus.os.IExtraUtilsService` root process. Its `ExecShell` event can
run shell commands under that service identity. This is a vendor maintenance
capability, not an application permission, supported deployment API or
authorization. No transaction was issued during this work. The preferred path
is an explicitly approved OEM/vendor operation rather than app-initiated shell
use. The exact init script for `gocsdk` was not collected, so launch environment
and service-class identity remain a physical capture prerequisite.

## Native patch plan

Do not patch the stock file in place during investigation. A later authorized
operation must:

1. verify `/system/bin/gocsdk` size and SHA-256;
2. preserve owner, mode, SELinux label and `/system` mount state;
3. keep an immutable private backup and rollback copy;
4. make a stock-derived build that:
   - enables the already-present `goc_spp` thread/listener;
   - accepts the 13-byte selector/address handshake;
   - keeps selector 2 on the existing UUID16 route;
   - routes selector 1 to the 44-byte UUID128 request;
   - retains the stock raw send/receive/disconnect paths;
5. for a permanent path, stop only `gocsdk`, atomically publish the candidate, and restart the same
   init service;
6. require listener, hash, service and factory Bluetooth readback;
7. on failure, stop the candidate and atomically restore the original hash;
8. verify HFP, A2DP, AVRCP, pairing and wired CarPlay after rollback or success.

No file replacement is part of the current candidate deliverable. The physical
test phase remains blocked until:

- the stock-derived candidate has byte-level unit verification;
- `/system` write capability and rollback are approved;
- the first test is performed with the vehicle parked and no active call.

## USB-assisted wireless pairing

The current wired engine already performs iAP2 identification, MFi
authentication, subscriptions and CarPlay session startup. A first-time
wireless association would simplify authentication by retaining the known
wired identity, but USB is not a substitute for the Bluetooth RFCOMM carrier.

The existing wired identification advertises only `USBHostTransport`. It does
not advertise the Bluetooth/WirelessCarPlay transport components or perform a
verified out-of-band pairing exchange. The physical implementation therefore
still requires:

1. a Bluetooth controller/RFCOMM connection;
2. iPhone pairing and iAP2 UUID128 SDP;
3. a wireless transport identification and 0x5703 Wi-Fi exchange;
4. a policy for preserving the association after USB removal.

No OOB claim is enabled in the application until an iAP2 trace demonstrates the
required identification/association messages on a real iPhone.

## Remaining parked tests

After separate approval:

1. Capture exact init stanza, node permissions and process maps.
2. Confirm approved MFi assets and record the exact integrated APK hash.
3. Run the stock-derived candidate temporarily without replacing `/system`.
4. Confirm one controller-owning daemon, `goc_spp` owner and HFP/A2DP.
5. Use a controlled compatible SPP peer for selector 2. Test framing,
   binary payloads, cancellation and disconnect.
6. Open selector 1 only with the iPhone and prove an iAP2 marker and
   identification response. Do not treat the iPhone as a binary echo peer.
7. Establish iAP2 identification/MFi and send 0x5703.
8. Confirm the iPhone joins the head-unit hotspot and Wi-Fi CarPlay starts.
9. Close the bootstrap socket and verify Wi-Fi media remains active.
10. Reconnect wirelessly with USB disconnected.
11. Test incoming/outgoing call, A2DP/AVRCP, Siri and steering controls.
12. Stop CarPlay and verify the factory phone UI still controls Bluetooth.
13. Restore original daemon hash and repeat the factory baseline.
14. Confirm no second controller owner exists during or after the test.
15. Reboot once and verify the original init service recreates the factory
    Bluetooth baseline.

## Recovery procedure

### Application crash

- The candidate does not modify `/system`; only its private executable runs.
- Stop the CarPlay process if still alive.
- Require normal `goc_spp` client cleanup.
- If native cleanup is not observed, stop the candidate and restart the
  original init service.

### Candidate startup or controller failure

- Do not retry with a modified binary.
- Stop the candidate PID and verify it no longer holds `/dev/goc_stpbt`.
- Restart the original `gocsdk` init service.
- Require original hash, one daemon process tree, Nforetek PTY connection,
  factory HFP/A2DP and no stale `goc_spp`.

### ADB loss

- Launch supervision must be time-bounded and own both candidate and rollback.
- On timeout, it stops the candidate and starts the original init service
  without further ADB input.
- If the supervised launch was never established, no system service is changed.

### Reboot

- Candidate remains private and is not referenced by init.
- Reboot loads the unchanged `/system/bin/gocsdk`.
- Verify its stock hash before another Bluetooth test.

No automatic deployment script or system partition write is included.

## VF12LQJ temporary-supervisor staging

The planning stage now includes
`tools/vf12lqj-goc/supervise_gocsdk.sh`. It does not contain a Binder client,
does not stage an APK, does not access the controller itself and never writes
`/system`. Its only intended privileged entry point is an explicitly authorized
launch by the firmware's OEM maintenance service:

```sh
/data/local/tmp/okavango-goc/supervise_gocsdk.sh detach
```

This command is short enough for the 220-byte wrapped command limit established
by Mario's public `RootShellBridge`. The script uses `nohup`, redirects all file
descriptors away from the maintenance command, writes its own PID, and returns
immediately. The detached root child therefore owns the timeout and restoration
instead of ADB or the application process.

### Maintenance mechanism comparison

The only firmware-resident privileged maintenance mechanism identified for
this head unit is `ExtraUtilsService` (`com.neusoft.alfus.os.IExtraUtilsService`).
It runs as root from `/system/bin/extra_utils` and its `ExecShell` implementation
can execute shell commands in that service context. No transaction was issued
during this planning stage.

Mario uses the same service in his public source:

- service `ExtraUtilsService`;
- binder descriptor `com.neusoft.alfus.os.IExtraUtilsService`;
- transaction 6, event 8, action 0;
- UTF-8 shell command with CR/LF rejected;
- 220-byte wrapped-command limit;
- synchronous reply with a trailing `__RC:` result marker;
- Java worker timeout of 1500 ms, which does not prove cancellation of a late
  command.

Mario's public fallback is one shell operation that stops and restarts
`gocsdk`. His distributed vendor hop/payload is not public, and its exact
process takeover and recovery mechanism cannot be reused as evidence. The
VF12LQJ attempt already confirmed that Mario's package did not activate a
replacement or expose `goc_spp` on this firmware.

The practical difference in this plan is lifecycle ownership: the short
maintenance Binder command launches only a detached, local supervisor. The
supervisor—not the Binder reply, ADB connection, CarPlay process or
`ExtraUtilsService` client thread—retains responsibility for stopping the
candidate and restarting the stock init service.

### Offline supervisor guarantees

The supervisor:

1. requires root, executable stock and candidate paths, a running `gocsdk`
   init service, a stock executable in `/proc` and no pre-existing `goc_spp`;
2. checks the configured timeout is an integer between 30 and 600 seconds;
3. stops `gocsdk` and waits for every exact `/system/bin/gocsdk` executable
   to disappear before launching anything;
4. launches the candidate from `/` with no `/system` change;
5. requires candidate executables, a UNIX `goc_spp` socket and an active
   `/dev/goc_serial` PTY client before reporting `READY`;
6. changes the newly created `goc_spp` socket to mode `0600` before `READY`;
   the first daemon test intentionally has no SPP client and therefore does
   not grant the application or any unrelated UID access;
7. restores on a release marker, candidate exit, missing socket or factory PTY
   client, timeout,
   `HUP`, `INT`, `TERM` or normal script exit;
8. terminates only PIDs whose `/proc/<pid>/exe` is the exact candidate path,
   escalating from `TERM` to `KILL` before stock restart;
9. removes the candidate-created stale `goc_spp` filesystem node only after
   no candidate executable remains;
10. restarts the `gocsdk` init service and requires at least one restored stock
   executable plus a factory PTY client;
11. writes persistent `PREFLIGHT_FAILED`, `READY`, `RESTORING`, `RESTORED` or
   `RESTORE_FAILED` state without treating a failed restore as success.

`nohup` is present on the firmware. The supervisor is independent of ADB and
redirects stdin and output, so an ADB disconnect does not terminate the
timeout/recovery owner. A machine power loss or forcible `SIGKILL` of the root
supervisor cannot execute a trap; however, `/system/bin/gocsdk` remains
unmodified and the init service will recreate stock `gocsdk` on boot. A reboot
is therefore the final invariant-preserving recovery.

The fake-process harness
`tools/vf12lqj-goc/test_supervise_gocsdk.py` validates:

- stock stop before candidate launch;
- candidate readiness through its socket;
- explicit release during the bounded window;
- wall-clock timeout during the bounded window;
- exact candidate process termination;
- stale socket removal;
- restart of the stock init service;
- final `RESTORED` state.

Candidate emulation and byte-level validation remain separate checks:

```sh
python3 tools/vf12lqj-goc/validate_gocsdk.py \
  --original .private/wireless/e01-bluetooth-research/stock-native/gocsdk \
  --candidate .private/wireless/candidates/vf12lqj-goc-v1/gocsdk \
  --manifest .private/wireless/candidates/vf12lqj-goc-v1/manifest.json
python3 tools/vf12lqj-goc/emulate_candidate.py \
  .private/wireless/candidates/vf12lqj-goc-v1/gocsdk
python3 tools/vf12lqj-goc/test_supervise_gocsdk.py
```

### Live-test gate

Before a future separately approved live test:

1. host-copy the exact stock daemon and candidate to the staging directory;
2. verify live and staged stock hashes equal
   `5edf2271550e7b1ee862ecc06528d94325d18c2040994cf53476db85bee0a58f`;
3. verify the staged candidate equals
   `0d74f38fae3b7de919707ffc94da7fe7effcc9faec25e8bebb56ebf0a1852788`;
4. verify the supervisor and candidate byte copies on-device, not merely by
   path or size;
5. confirm parked state, no active call, no active CarPlay session and current
   factory phone/A2DP baseline;
6. establish an explicit owner and time limit for the maintenance operation;
7. launch only the detached supervisor command through the OEM maintenance
   interface after separate confirmation;
8. abort on any preflight failure or `RESTORE_FAILED`.

Post-restore requires:

- stock init service `running`;
- `/system/bin/gocsdk` hash unchanged;
- only the stock executable family in `/proc`;
- `/dev/goc_serial` restored and connected by the factory Nforetek process;
- no `/dev/socket/goc_spp`;
- factory HFP, A2DP, AVRCP and pairing state responsive;
- wired CarPlay still functioning;
- a later reboot readback if normal factory behavior cannot be proven without
  ambiguity.

### Remaining execution blockers

The byte-level candidate, emulation and offline rollback harness are ready.
The live execution remains blocked by authorization and verification gaps:

- ADB is unprivileged and cannot directly `stop`, replace or inspect the root
  daemon launch context.
- `ExtraUtilsService` is the matching root maintenance mechanism, but no
  privilege policy, service authorization scope or approved operator procedure
  has been established for invoking its `ExecShell` event on this vehicle.
- The exact init `.rc` stanza and original init-supplied environment cannot be
  read by the current shell. The supervisor intentionally uses `/`, stock
  service control and the candidate's unchanged dynamic dependencies, but this
  is not equivalent to capturing the init stanza.
- A supervisor process can guarantee ADB-loss recovery within a bounded live
  test, but cannot guarantee recovery from a hard controller failure until the
  operator accepts the boot-based fallback and performs the required reboot
  checks.
- stock `gocsdk` creates `goc_spp` mode `0666`. The first-test supervisor now
  closes the exposure by changing the socket to `0600` before publishing
  `READY`; it does not connect an application client. A later iAP2 test would
  need a separately reviewed authenticated bridge, socket owner/group or
  SELinux/DAC design because the current Okavango application cannot connect
  to a root-only socket. SELinux is disabled on this firmware, so DAC is the
  sole isolation boundary during the first test.

These are execution blockers, not reasons to regenerate or replace the
validated candidate. The current decision remains **NO-GO for live activation
until an explicitly authorized maintenance invocation and operator recovery
procedure are confirmed**.

## First VF12LQJ temporary native test

Performed on 2026-12-29 with no application-side RFCOMM/iAP2 client:

1. ExtraUtils `ExecShell` was first verified with a harmless `echo`; the service
   executed it as root (`uid=0`, `gid=0`) and returned the expected marker.
2. The live stock binary matched
   `5edf2271550e7b1ee862ecc06528d94325d18c2040994cf53476db85bee0a58f`.
3. The staged candidate matched
   `0d74f38fae3b7de919707ffc94da7fe7effcc9faec25e8bebb56ebf0a1852788`.
4. The detached root supervisor stopped only `gocsdk` and started the candidate
   from `/data/local/tmp`.
5. The candidate started its normal three-process layout, acquired the
   `goc_stpbt` controller path and created `/dev/socket/goc_spp`.
6. Before readiness, the supervisor changed `goc_spp` from the daemon default
   `0666` to `0600`. No local application was allowed to connect.
7. The candidate retained the factory `/dev/goc_serial` PTY path for the
   existing Nforetek process. No Bluetooth command, pairing record or
   factory configuration was changed.
8. A 30-second test window exposed a supervisor wall-clock issue: slow `/proc`
   descriptor scans made an iteration-counted deadline longer than intended.
   The explicit release marker was then used.
9. Release restoration terminated the candidate, removed `goc_spp`, restarted
   the stock init service and returned the live system to `RESTORED`.
10. Post-test `/system/bin/gocsdk` again matched the original stock hash. Three
    stock daemon processes, factory Nforetek and Neusoft Bluetooth services,
    `/dev/goc_serial` and its Nforetek PTY descriptor were present; `goc_spp`
    was absent.

The result proves VF12LQJ candidate startup, controller acquisition, listener
creation, root-only isolation for the initial window and explicit stock
restoration. It does **not** prove RFCOMM selector behavior, iAP2
identification, MFi authentication or wireless CarPlay.

Following the test, the supervisor was changed to enforce the timeout by wall
clock (`date +%s`) rather than loop count. The harness now tests explicit
release, unexpected candidate exit and automatic 30-second timeout. All three
offline paths pass.

A repeat on 2026-12-29 confirmed automatic restoration, but candidate startup
plus Nforetek PTY reconnection took approximately 40 seconds. The separate
30-second readiness allowance expired before the intended test window began.
The supervisor now uses a 90-second readiness deadline by default and tracks
successful readiness explicitly. The 30-second candidate test starts only after
controller ownership, `goc_spp` root-only mode and the factory PTY client are
all observed.

A new live timeout validation remains the prerequisite before considering any
client connection or iAP2 negotiation.

Subsequent VF12LQJ runs showed Nforetek PTY reconnection is variable: several
successful runs reached readiness in roughly 50 seconds, while another took
longer than 90 seconds and restored correctly at the readiness deadline.
Readiness therefore remains bounded but is not a fixed 90-second invariant.
The next iAP2 attempt may use the supervisor's supported 180-second maximum
readiness deadline; the post-readiness test timeout remains independently
bounded and the one-shot app marker remains unconsumed on readiness failure.

The corrected 2026-12-29 run reached `READY`, created the root-only socket and
automatically expired without a release marker. However, the test loop still
performed a full `/proc/*/fd/*` scan each iteration to verify the Nforetek PTY.
On this firmware one such scan could take tens of seconds, so the measured
window was approximately 58 seconds rather than the intended 30 seconds.
Restoration completed successfully.

The steady-state timeout loop was subsequently reduced to only:

- the candidate owner PID (`kill -0`);
- `goc_spp` existence;
- release marker;
- one-second sleep.

The complete factory PTY check remains mandatory at preflight, readiness and
post-restoration. This keeps the factory-connectivity acceptance condition
while preventing a blocking diagnostic scan from stretching the test
deadline. The next live run remains NO-GO for app access until that optimized
30-second deadline is observed.

## Restricted application socket access design

The installed development application `com.okavango.carplay.dev` has UID/GID
`10043`. Its existing `E01GocSppTransport` remains disabled in `available()` and
`open()`, so staging a listener does not expose an active application path.

For a later separately approved socket test, the supervisor should:

1. create the candidate listener and first enforce `root:root 0600`;
2. prove candidate ownership, controller ownership and factory PTY connection;
3. only then change the socket to `root:10043 0660`;
4. verify the socket's UID, GID and mode by root readback;
5. open the application transport for that one supervised test;
6. restore `0600` and remove the socket during rollback.

This is narrower than granting the app's supplemental `net_bt_admin` or
`net_bt` groups and does not restore the stock listener's daemon-created `0666`
mode. A UID-derived group is usable by the Android app because its primary
application identity is `u0_a43` with GID 10043, while unrelated local UIDs do
not receive group membership.

The proposed change is supervisor configuration and DAC assignment only; it
must not be enabled for the readiness/timeout test. Authentication beyond the
filesystem peer ownership boundary remains for a separately reviewed controlled
RFCOMM test.

## First stable wireless CarPlay session

On 2026-12-31 the final full-handover run verified the complete E01 internal
Bluetooth path without an external dongle:

1. The supervisor started the pinned candidate and restricted `goc_spp` to
   `root:10043 0660`.
2. The factory hotspot started as `ap0`; the supervisor observed the live
   hostapd channel (11 in this run) and exposed only that value to UID 10043.
3. Selector 1 found Dock's iPhone `6083732FDF03`; native
   `SPP_CONNECT_IND result 0` completed.
4. Bidirectional iAP2 identification and MFi authentication completed.
5. The iPhone requested `0x5703`; the accessory sent the factory hotspot
   credentials with the observed channel and sent `0x4301` on port 7001.
6. The iPhone joined the AP and opened AirPlay at `192.168.43.65`.
7. The AirPlay iAP tunnel authenticated, became ready and handed off from the
   Bluetooth bootstrap without a failure.
8. `CarPlay connected` was logged at 10:52:44.
9. Video and audio flowed over `ap0` continuously for more than 12 minutes,
   with repeated video sessions near 23 fps and zero reported recovery events
   in the sampled intervals.
10. At 11:01:29 the independent supervisor timeout restored stock `gocsdk`.
    AirPlay continued over the established Wi-Fi tunnel after controller
    restoration, confirming that the candidate was only needed for bootstrap.
11. The application session ended later when the factory hotspot was disabled;
    this was not a spontaneous Bluetooth, AirPlay or watchdog failure.

The earlier one-second visible-session teardown was a false watchdog caused by
monitoring `wlan0` while the factory hotspot carried traffic on `ap0`.
`WlanStats` now selects `ap0` for manual/factory hotspot sessions and includes
an `ap0` unit test. Normal Wi-Fi Direct continues to use the existing
`p2p-*` selection and wired behavior is unchanged.

Persistent logcat uses 8 MiB files with four retained rotations. The application
connection journal is separately retained in its private files directory and
provided the complete high-level session timeline when the logcat window
rotated.

## Stock Bluetooth acceptance after automatic restoration

Following the successful wall-clock timeout run, the parked physical factory
checks passed on the restored stock daemon:

- existing phone pairing remained present;
- A2DP music playback;
- AVRCP previous/next and play/pause;
- outgoing call and microphone/speaker routing;
- incoming call, answer/hang-up and audio routing.

No application socket client or iAP2 negotiation was enabled during these
checks.

## First iPhone iAP2 bootstrap attempt

The persistent 2026-12-31 log verified:

- one-shot app marker consumed;
- GOC transport selected existing Dock's iPhone `6083732FDF03`;
- offline MFi client loaded a 607-byte certificate;
- selector 1 handshake reached the candidate;
- native SPP request and SDP/RFCOMM processing ran;
- `SPP_CONNECT_IND result 0` was received.

The first iAP2 read occurred approximately 2 seconds after the handshake and
returned Android `EAGAIN` (`Try again`) before this phone's native connection
completed at approximately 2.53 seconds. No CSM/iAP2 identification or MFi
response was therefore claimed. The app transport was changed to wait 5 seconds
before returning the connected stream and to treat `EAGAIN` as a transient
empty read rather than a terminal stream failure. The native candidate remained
unchanged.

The 2026-12-31 EAGAIN-safe run completed the intended bootstrap boundary:

- `E01GocSppTransport` selected Dock's iPhone `6083732FDF03`;
- selector 1 reached the stock-derived candidate;
- native `SPP_CONNECT_IND result 0` was received;
- iAP2 channel `READY` was observed;
- iPhone sent `0x1d00 StartIdentification`;
- accessory sent `0x1d01 IdentificationInformation`;
- iPhone sent `0x1d02 IdentificationAccepted`;
- iPhone requested MFi certificate `0xaa00`;
- accessory sent the 607-byte `0xaa01` certificate;
- iPhone sent a 32-byte challenge `0xaa02`;
- accessory sent a 64-byte signed `0xaa03` response;
- iPhone sent `0xaa05 AuthenticationSucceeded`;
- the five update subscriptions were sent;
- bootstrap-only terminated before `0x5703`, hotspot activation, VPN attach,
  Bonjour, AirPlay TCP or Wi-Fi handover.

The first UI attempt reported this intentional boundary as a generic
`ControlEnded` failure and retried after its one-shot marker was consumed. A
dedicated `BootstrapComplete` result was added so the completed test is not
misreported or repeated. This is an application/UI state correction; the
validated native candidate was not changed.

Persistent rotating logcat is active under `/data/local/tmp` with 8 MB per file
and four retained generations. The old full log was preserved separately. The
logger is shell-owned and independent of ADB; the supervisor remains the
independent owner of candidate timeout/restoration.

## Selector-2 Mac SPP smoke result

A temporary macOS `IOBluetooth` process published the standard Serial Port UUID
`0x1101` at RFCOMM channel 1 using Mac address `DC:93:96:02:0B:C9`.
The head unit paired to it temporarily, and the candidate was run with
`goc_spp` set to `root:10043 0660`, where 10043 is the installed Okavango app
UID/GID.

Read-only native logs proved:

- the app-UID client opened the restricted socket;
- selector 2 was parsed correctly;
- SDP found the Mac SPP service;
- the daemon emitted `SPP_CONNECT_IND result 0`;
- the connection later closed cleanly.

The first test client sent its eight-byte payload immediately after the
handshake. Native logs then showed `spp 255 not connected`, proving the RFCOMM
connection is asynchronous and the app cannot assume the handshake write is a
connection-ready acknowledgement. `E01GocSppTransport` now has a disabled,
tested 2-second post-handshake settle interval so a later authorized activation
does not immediately send the first iAP2 frame into the pending state.

Bidirectional echo remains unproven. Although the Mac advertised and accepted
the RFCOMM service, the temporary macOS process did not receive an incoming
channel callback and therefore could not echo the payload. The temporary
service, SPP helper and ExtraUtils helper were removed, the Mac pairing was
forgotten on both devices, and fresh stock logs showed the temporary address
removed while the original Dock iPhone and `juliesqy` pairings remained.

## Packaged standalone lifecycle status

Post-checkpoint development packages the exact validated candidate, the exact
stock copy, the supervisor and a fixed root wrapper as private APK assets. The
candidate and stock SHA-256 values are checked both by the Gradle build and by
the application before extraction.

The application uses the firmware's `ExtraUtilsService` only for two internally
generated operations, `start` and `restore`. The transaction does not accept a
user-provided command. Its privileged script accepts only those two exact
actions, compares the live stock daemon with the packaged stock before
takeover, stages only under `/data/local/tmp/okavango-goc`, and constrains the
socket to `root:<application GID> 0660`. The Binder call is bounded to 2.5
seconds; the supervisor remains independently bounded by its timeout and
process-death checks.

Normal wireless startup no longer depends on ADB, a staged marker or a phone
picker. The current connected iPhone is selected before takeover, with the last
successful or explicitly preferred iPhone used only as a restricted fallback.
Factory hotspot details are detected or reused from the dedicated settings
screen, the live `ap0` channel remains dynamic, and stock restoration is
requested as soon as the bootstrap transport closes at Wi-Fi handoff.

VF12LQJ automatic hotspot control uses the Android 5.1 `WifiManager` hidden
SoftAP API rather than an OEM shell. The factory `HUR` WPA2 configuration is
read and reused, the app waits through `DISABLED`, `ENABLING` and `ENABLED`,
and it then waits for an IPv4-capable `ap0` before continuing. The firmware's
`WifiServiceImpl` additionally requires `CHANGE_NETWORK_STATE`; that normal
permission is declared alongside `CHANGE_WIFI_STATE`. A persistent ownership
record distinguishes a hotspot started by Okavango from one already enabled by
the driver. Session end, cancellation and startup orphan recovery stop only an
app-owned hotspot and restore the previous Wi-Fi-client state. Wireless GOC
preparation is single-flight after automatic iPhone selection, so an early
Wireless tap waits on the same background readiness operation and wired mode
does not start the candidate.

The 2026-12-31 parked run verified app-owned factory hotspot activation on
VF12LQJ: the framework changed through SoftAP states 11, 12 and 13, read back
the existing SSID and password, and `ap0` became operational. After the
connection was cancelled, the app stopped the owned SoftAP and restored Wi-Fi
successfully. ADB loss occurred as expected during Wi-Fi radio switching.

The wireless screen now treats factory Bluetooth as a persistent prerequisite
state machine. `IBtSettings` transactions 14/16/18/19 provide the dynamic
local name, address, enabled flag and controller state. If Bluetooth is off,
the existing verified Neusoft control path enables it. The app registers the
factory `IHfpCallback` and `IBtSettingsCallback` binders, while also polling the
same state as a firmware fallback. No compatible connected iPhone produces the
normal “Connect your iPhone to <factory Bluetooth name>” screen; no GOC
takeover occurs in that state. Once a compatible factory HFP/A2DP-connected
iPhone is observed, its identity is captured and GOC preparation begins once
in the background. A queued Wireless action waits on that operation.

## Startup timing and home-state baseline

The VF12LQJ supervisor now records preflight, stock-stop, candidate process,
reserved-socket, PTY and total readiness timestamps without changing the
validated daemon. Measured runs consistently showed approximately two seconds
for stock shutdown and 43–48 seconds from candidate launch until the native
socket and Nforetek PTY were both ready. That native-controller interval is
the remaining cold-start bottleneck; safety checks are retained rather than
reporting readiness from the state file alone. Readiness additionally requires
`/dev/socket/goc_spp`, which prevents stale `READY` state from being reused
after stock restoration.

Automatic wireless preparation starts one second after application launch.
Factory Bluetooth enable, phone/state observation and saved hotspot validation
run before/alongside the candidate lifecycle; the driver sees
“Preparing Bluetooth…” instead of an unresponsive home or a premature phone
pairing instruction. The hotspot starts only after GOC readiness. A healthy
supervised instance is reused, duplicate preparation is single-flight, and
subsequent reconnects wait through restoration rather than launching a second
supervisor.

Automatic launch preparation stays in the background on the home screen. A
manual Wireless press exposes the Preparing Bluetooth card immediately and
queues behind the same single-flight operation. The full Bluetooth/waiting
icons and detailed instructions are used only for an explicit connection
screen or a genuine iPhone-waiting state, not as a forced launch overlay.

Mario v0.5.1's local VF12LQJ runtime evidence did not produce `goc_spp` or
replace the stock daemon, so it supplied no safe timing shortcut for this
firmware. The Okavango implementation therefore retains its corrected
stock-derived candidate and ExtraUtils-fixed-operation lifecycle.

The home screen's former Settings and Exit cards are replaced with a live
Bluetooth/iPhone/hotspot status card and Auto Connect, Fullscreen and Display
Zoom controls. These controls share the existing preference keys and zoom
reconnect behavior. The displayed package version comes from the installed
APK's user-facing `versionName`; the internal Android `versionCode` is not
shown.

The first parked run of the targeted PTY implementation measured:

- GOC preparation: 22.068 seconds;
- preflight: 5 seconds;
- stock shutdown: 2 seconds;
- candidate process: 3 seconds after launch;
- reserved socket: 13 seconds after launch;
- final PTY-verified `READY`: 22 seconds total;
- attempt to first CarPlay frame: 40.907 seconds;
- application launch to first frame: 42.010 seconds.

The reserved socket and PTY checks both remained mandatory. The prior
preflight was approximately 32 seconds, so targeting the two known VF12LQJ
factory processes removed most of that cost. The session completed iAP2 over
Bluetooth, Wi-Fi tunnel handoff and CarPlay video, then restored stock
`gocsdk`; the hotspot was stopped and the prior Wi-Fi client state restored.

The integrated debug APK, focused unit tests and legacy-core tests pass
offline. APK readback confirms:

- candidate `0d74f38fae3b7de919707ffc94da7fe7effcc9faec25e8bebb56ebf0a1852788`;
- stock `5edf2271550e7b1ee862ecc06528d94325d18c2040994cf53476db85bee0a58f`;
- packaged supervisor and root wrapper;
- approved offline MFi material.

## Power-loss reconciliation

Startup and resume now reconcile the live reserved socket, supervisor PID,
state file, restoration obligation and app-owned hotspot state before another
wireless attempt. A stale `READY` without `/dev/socket/goc_spp` is ignored. A
candidate with no live supervisor is restored through the fixed OEM operation;
the supervisor's `recover` mode kills only the staged candidate and restarts
the stock init service. Duplicate preparation requests share one completion
queue so a Wireless press during background preparation continues from the
same instance.

Standalone APK-only startup, automatic phone selection and immediate stock
restoration after Wi-Fi handoff have been physically verified. Repeated
ignition, short-standby and cold-boot recovery remain pending physical
validation. The remaining firmware dependency is the OEM ExtraUtils maintenance
service; no generic root shell, security bypass or `/system` replacement is part
of the design.

## Persistent lifecycle and stock-first pairing gate

Persistent candidate operation is available only through the opt-in
“Keep Bluetooth transport ready” setting. It changes the supervisor test
duration to zero, meaning app/process/socket health controls the lifetime rather
than the ten-minute development deadline. Release/hand-off behavior remains
bounded and stock restoration still occurs on failure, manual restore, power
recovery or app termination.

It is disabled by default until HFP, A2DP and AVRCP coexistence has been
physically verified during an active candidate run. The stock-first gate is
unchanged: no connected factory HFP iPhone means no candidate takeover. Pair
New iPhone and manual Restore Factory Bluetooth force stock restoration,
cancel Auto Connect and require the driver to explicitly choose Wireless
again.

The pairing UX intentionally distinguishes a renamed paired iPhone from an
unknown/unpaired device. A live HFP address is authoritative compatibility
evidence; a display name is not. A2DP-only devices do not qualify.

## App-layer community features

- Day/night Auto follows Android's verified factory UI mode, with local-time
  fallback. Always Day, Always Night and a midnight-spanning schedule send the
  existing AirPlay `setNightMode` command during active sessions.
- Display Small/Medium/Large changes negotiated physical dimensions while
  retaining the native 1920 × 720 video canvas and touch coordinate space.
- Navigation/audio streams classified as guidance lower only media tracks by
  the configured percentage and restore them when the final guidance stream
  ends. Siri, calls and ringtone streams are excluded.

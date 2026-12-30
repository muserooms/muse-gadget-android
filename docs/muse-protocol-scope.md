# Upstream tracking scope and verification

[日本語](ja/muse-protocol-scope.md)

## Deciding what to update

`baselineCommit` in `upstream/muse-gadget-sdk.json` is the upstream (official SDK) commit this library has been verified against.
The rules in `scopeRules` are checked from the top, and the first rule that matches is used. When upstream adds or moves files, review this classification first.
Do not copy the verified commit SHA into this document or the README.

| Category | What to check and what to do |
|---|---|
| `in_scope` | Linux BLE, Device API, Noise, Link, command contracts, chat, voice, RTC, wake word, official vectors. Update the matching Android code and tests. |
| `review_test` | Upstream specs, tests and licenses; CLI and sample arguments and default behaviour; diagnostics, network and interactive operations; ESP32 chat, captions, avatar updates, crash reports, and audio start and playback. When the wire protocol or distribution terms change, apply the change where it belongs. |
| `excluded` | MCU relay, Linux process control and arbitrary file operations, device-specific UI, and similar. |
| `unknown` | Paths no rule matches. Look at the content, classify it, then audit again. |

`commands.py` and `executor.py` are tracked to catch changes to definitions, types and limits.
This library does not provide shell execution, `file.read` or `file.write`. `sound.play` fetches an MP3 from the VM of the permitted session and handles it in memory.
`device.health` is built into the SDK. `device.guide` is registered only when the app supplies a guide. That command returns Markdown and, optionally, structured capabilities.
Device-specific work and requesting runtime permissions belong to the app.

## Linux operations and their Android counterparts

When you change a public API or a default, also update the [migration guide](migration.md). The mapping between upstream test files and the Android code and tests is kept on the same row of [FEATURES](../tools/interop/contracts.py). One row can hold several files that cover the same feature. Not every test that runs on Linux runs on Android under the same name.

| Linux operation or option | Android feature and differences |
|---|---|
| `pair`, `--timeout`, `--force`, `info`, `unpair` | `AndroidBlePairingServer.start`, `GadgetStateStore.loadOrCreateIdentity`, `loadPairing`, `unpairIfOwner`. Advertising, permissions and restoring the name are subject to Android's limits. |
| `run`, `--run-as`, `--verbose` | `GadgetService` and the registered `Command`s. Commands run with the app's UID. The library does not switch the process user or start a Linux service. You receive state through `ServiceEvent`. |
| `doctor` | `checkCredentials`, `diagnose`, `checkAudio`, `WakeWordDetector.selfCheck`. Instead of the OS service manager, the app checks that the service is running. |
| `chat`, `send-user-msg`, `--session-id`, `--wait`, `--image` | `subscribeChat`, `LiveUsers`, `LiveReplies`, `MuseTurn`, `sendAndWait`. The editing, drawing and history scrolling that Linux does in the terminal are up to the app. |
| `voice-call`, `--vm-id`, `--app-id`, `--thread-id` | `withCallSession`, `VoiceCall`, `VideoCall`. The VM is chosen by exact match. |
| `--live`, `--in-wav`, `--out-wav`, `--full-duplex`, `--mic-threshold`, `--mic-stats`, `--idle-timeout`, `--overall-timeout` | `AndroidMic24kCapture`, `AndroidPcm24kTrack`, `WavAudio`, and each call's arguments. Microphone threshold statistics are collected in voice calls. |
| `--wake-word`, `--wake-model`, `--wake-sensitivity`, `--wake-timeout` | `WakeWordDetector`, `listenForCalls`. In an app that does not use the wake word, the detector is not started. |
| `--video-out`, `--video-player` | `VideoStream`, `VideoOutputs`, `AndroidH264SurfaceDecoder`. The library does not start or clean up an external player. |
| Linux examples and ESP32 | The external ring's HTTP receiver and the command audit in the Linux examples are implemented by apps that need them. Post with `sendChat`, and decide permission in the `Command` handler. ESP32 chat, sound effects, avatar, wake word and similar are tracked for their protocol and data formats. |

MCU relay, separate phone apps, per-board I/O and drawing, and per-OS install steps and service definitions are not part of the distributed AAR. HTTP requests to VM data and file operations on the Android device need separate permissions.

ESP32 starts a call when it detects the wake word. On Android, the equivalent is starting the call inside `onWake` of `listenForCalls`. The wake word is not detected again during a call. To stop listening, cancel the parent job. Whether to place a call while the device is locked is up to the app. Per-board echo cancellation, RAM allocation and caption fonts do not affect the Android model or inference. Linux reads the SSID in a way that does not depend on `nmcli`'s display language; Android does not use that either.

RTC starts connecting to the IPv4 and IPv6 addresses received in JOIN. Within the same deadline, it also tries other addresses found through DNS. For video calls, slow DNS, duplicate addresses and a TCP drop before the connection is established are tested over loopback. WAV input of unknown length and truncated WAV input are also compared frame by frame with the official Python implementation.

## Verification steps

From the repository root, use JDK 17, Android SDK 35, Build Tools 36.0.0, Git and uv.
Set `JAVA_HOME` to JDK 17. A C compiler is also needed, because the Opus JNI is built for the host JVM. Linux uses `cc` and Windows uses MinGW-w64 `gcc`. To choose a compiler explicitly, set `CC`. Treat the upstream working tree given in `MUSE_SDK_DIR` as read-only. It must match the target commit and have no changes.
Do not run upstream shell scripts. Do not use real device credentials either. Tests run on synthetic data over loopback.

```powershell
$env:MUSE_SDK_DIR = (Resolve-Path ../muse-gadget-sdk).Path
$sha = git -C $env:MUSE_SDK_DIR rev-parse HEAD
uv run --frozen --project tools/interop python tools/interop/check_upstream.py --no-fetch --target $sha --diff
uv run --frozen --project tools/interop python tools/interop/check_upstream.py --no-fetch --target $sha --audit-tree
uv run --frozen --project tools/interop python tools/interop/verify_interop.py --commit $sha --contracts-only
uv run --frozen --project tools/interop python tools/interop/verify_interop.py --commit $sha --linux-reference ./build/linux-reference.json
.\gradlew.bat test lint assembleRelease
```

CI runs every test on Linux on each push to `main` and each pull request, against the `baselineCommit` in `upstream/muse-gadget-sdk.json`.

To run every test on Linux yourself, leave out `--linux-reference`. This needs libopus and curses as Linux system libraries. On another OS, create the following JSON in a Linux environment with the same commit checked out, and put it at the path above. Without the JSON, the Linux-only comparisons are `SKIP`ped, and the run does not count as a pass before release.

```bash
mkdir -p build
sha=$(git -C "$MUSE_SDK_DIR" rev-parse HEAD)
PYTHONPATH="$MUSE_SDK_DIR/linux/src" uv run --frozen --project tools/interop python tools/interop/linux_reference.py "$sha" > build/linux-reference.json
```

If you cloned only this repository, you can run `verify_interop.py` without setting `MUSE_SDK_DIR`. The upstream to verify against is then fetched into `.cache/muse-gadget-sdk`.
When you give an upstream tree, the script does not check anything out automatically.

Classifying upstream files alone cannot find arguments missing from an existing API. So `tools/interop/contracts.py` extracts the official Python public functions, arguments, events, CLI options and test names, plus the Android `@Test` method names, and compares them with `upstream/contracts.txt`. The Kotlin declarations and test names for each feature are kept in `FEATURES`. With `--contracts-only`, this comparison runs for the same commit without a JDK. For the tracked ESP32 files, it extracts the constants (limits and times) and the test names.

When a Linux test file is added, register it on the matching row of `FEATURES`. Review the diff, and either port it or record why it is out of scope. Update the code and tests, then regenerate the list. Matching names does not check that the behaviour matches.

```powershell
uv run --frozen --project tools/interop python tools/interop/contracts.py $env:MUSE_SDK_DIR > upstream/contracts.txt
```

`verify_interop.py` connects a Kotlin/JVM test process to the official Python implementation. It compares pairing, VM selection, certificates that must be rejected, Noise, RTC, voice and chat.
`link_peer.py` runs as a mock VM over a local WebSocket. It tests registration, command error details, rejection of duplicate sound requests, stream cancellation and unpairing. Audio output uses a test implementation.

What each script tests:

- `linux_reference.py` compares the official Service's VM wake interval, owner change, retries and the connecting app ID. Subscription results of the official `LiveUsers` and `LiveReplies` are compared post by post. The official `VideoCall.run` is also connected to the same mock media server.
- `voice_peer.py` tests the call target, the ready response, input holding, the order of audio and captions, call end, and reading streams to the end. When the thread ID in the response does not match or the call stops before it is ready, the same responses are passed to the official `VoiceCall.run` and the results compared.
- `chat_peer.py` tests main replies with no parent ID, creating a new thread, and extra replies that arrive while history is being matched. Sending WAV and images, and the fallback when TTS returns HTTP 404, are covered too. For `sendAndWait`, it checks send status, partial answers, empty answers and task failure. It also checks history paging, range fetches and chunked uploads on the VM side. 2 MiB of audio and of image data are each rebuilt from pieces of 16 KiB or less and compared with the data before sending. Follow-up questions and the exclusion of past turns are compared event by event with upstream Python.
- `avatar_peer.py` checks that missing or mismatched Range responses, oversize data and changes during transfer do not overwrite the existing file and revision.
- `esp32_peer.py` builds the call core of the official ESP32 firmware for this computer and sends it and Kotlin the same calls (over 4,000), most of them in a random order from a fixed seed. Both must agree, after every event, on which questions are open, whether Muse's reply is over, and which audio is played, held or dropped. It also checks the constants Kotlin takes from the firmware.
- `video_peer.py` tests TCP and UDP connections, aborting while connecting, disconnect requests, cancellation, a BYE from the peer, and ending on silence. For each call, it also checks how many times media was released and how many end requests were sent.

After `verify_interop.py`, `./gradlew :core:interopCoverageReport` writes what it covered to `core/build/interop-coverage/report.xml`. CI sends it to Codecov with the unit test reports.

When the official vectors change, update the two files in `media-rtc/src/test/resources/vectors/`, keeping the same names.
Other vectors are read directly from upstream at run time. When behaviour differs, reproduce it with the official vectors and the Python implementation of the target commit.

## Rebuilding the native libraries

When you change the wake word JNI, build settings, dependencies, model or inference, run the following script.
It has been tested with NDK r28c (28.2.13676358). The script checks downloaded dependencies with SHA-256 and writes the libraries for two ABIs to `wakeword/src/main/jniLibs`.

```powershell
uv run --frozen --project tools/interop python scripts/build_wakeword.py --commit $sha
```

On the device, Opus uses Android's MediaCodec, so there is no Opus library for Android. `scripts/build_opus.py` builds only the libopus that the desktop JVM uses in interop tests (`verify_interop.py` calls it automatically). Set `JAVA_HOME` to the JDK location.

Also compare the bundled documents in `licenses/` with upstream. When you change the model, apply the changes to `esp32/components/muse_wakeword/models/ATTRIBUTION.md`.
After rebuilding, run the verification above again. Recording, playback, decoding and BLE notifications on a device, and real detection accuracy, cannot be checked by JVM tests.

## Checks before publishing

```powershell
.\gradlew.bat "-PreleaseVersion=v0.1.0" "-Dmaven.repo.local=$PWD/build/m2" publishToMavenLocal
```

The version above is an example. In a separate Android project, resolve the target group from this directory (`build/m2`) only, and build an APK with R8 enabled.
Check that `media-rtc` resolves `core` of the same version. Also check that the APK contains the `wakeword` JNI for both ABIs and the license of each module.
`wakeword` needs the license notice for Kiss FFT, used in preprocessing, in addition to the inference runtime's license.

Launch the APK on `armeabi-v7a` and on `arm64-v8a`, and check which ABI was actually chosen.
Then try the following with synthetic data: saving and deleting pairing data, the official Pairing v5 vectors, Noise XX connection and messaging, and wake word inference on silent input. Also try Opus encoding and decoding (MediaCodec; the "Opus" item in the device diagnostics), MP3 playback, and extracting display text from chat.
If the test app does not declare the recording permission, also check that the APK does not contain `RECORD_AUDIO`.
For MP3, check duplicate requests during playback, stopping at the time limit, `close()` while preparing and while playing, and rejection of playback after close.
For BLE, check the notice that advertising started. Also check the name after Bluetooth is turned back on, both after advertising stops and after it stops with Bluetooth turned off.
[BLE on the emulator](https://developer.android.com/studio/run/emulator-networking) needs API 31 or later. When testing with two devices, match the service UUID and manufacturer data on the receiver, and rebuild the `get_device_info` response from GATT notifications. If the sender's initial name is blank, also check that the advertising does not include the device name.
For H.264, feed Annex B video containing 3-byte and 4-byte start codes to a Surface, and check the number of decoded frames.
BLE notifications, recording and detection accuracy on real hardware, and connecting to a real VM, cannot be checked by synthetic-data tests.

When the upstream commit changes, apply the changes and pass every verification, including the Linux comparison. Once they pass, update the verified commit with these commands.

```powershell
uv run --frozen --project tools/interop python tools/interop/check_upstream.py --no-fetch --set-baseline $sha
uv run --frozen --project tools/interop python tools/interop/check_upstream.py --no-fetch --target HEAD
uv run --frozen --project tools/interop python tools/interop/verify_interop.py --linux-reference ./build/linux-reference.json
```

Changing publish settings, pushing tags, fetching from JitPack and moving apps to the new version are not part of this procedure.

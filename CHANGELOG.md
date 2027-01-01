# Changelog

All notable changes to this library are listed here. The format follows
[Keep a Changelog](https://keepachangelog.com/en/1.1.0/), and versions follow
[Semantic Versioning](https://semver.org/spec/v2.0.0.html). Before 1.0.0, a minor version may break the API.

Each version is a git tag (`vX.Y.Z`) and is built by JitPack as
`com.github.muserooms.muse-gadget-android:<module>:vX.Y.Z`.

## [Unreleased]

## [0.10.3] - 2027-01-01

### Fixed

- `CallSilenceTimer`: the longer wait after a question of Muse lasts until the next reply. Any sound taken for speech put it back to
  the wait after speech.
- Video calls: a short sound in the room no longer cancels the countdown of a `CallSilenceTimer`. Sound has to last about 0.3 s,
  short pauses aside, to count as speech; a shorter one only leaves 3 s for words to follow.

## [0.10.2] - 2026-12-31

Follows the official SDK up to commit `61fa0f1` (2026-12-31). Of the changes since `b09e6df`, one is in a part this library
has: a full-duplex video call can be stopped while microphone input waits. It could be stopped here already.

### Fixed

- Video calls: Muse's voice starts once 100 ms of it have come, and again after a gap. Before, every packet was played as
  it came, so each one that was a little late left a gap, heard as noise in the voice.

## [0.10.1] - 2026-12-30

### Fixed

- Voice calls with a `CallSilenceTimer` end on silence in a noisy room. Any sound at the microphone used to stop the
  countdown, even when the server took it for no speech, and the call could stay open until the overall limit.

## [0.10.0] - 2026-12-30

Follows the official SDK up to commit `b09e6df` (2026-12-29). The one change since `e03fbcc` is in the Linux
client's terminal chat input, which this library does not have.

### Added

- `VoiceCall` takes `holdMicDuringReply`. In half duplex it keeps the microphone shut through the pauses between
  the sentences of Muse's reply, as the ESP32 SDK does. The default stays `false`, as in the Linux client.

### Fixed

- `AndroidH264SurfaceDecoder`: when the decoder has no room for a frame, the picture now waits for the next
  keyframe and asks for one. Before, the frames after the lost one were decoded without it and could look broken.
  `dropped` counts the frames that were not shown.
- A control stream refused with 403 now waits at least 15 seconds before the next connection, as the Linux
  client does. Before, it was treated as a dropped connection and retried sooner.
- Text that the server or the phone sends as an explicit `null` counts as missing. Before, Android read it as the
  word "null": a VM list could look like an error, a pairing could be refused, and Muse could be named "null".
  `params: null` in a command means no parameters.
- Voice calls end on silence again after a question that Muse answered without settling it by name, and after
  speech that the server dropped. Before, such a call stayed open, with its microphone, until the overall limit.
- Voice calls: the result of earlier work, such as a search, is heard once the current reply is finished, and after
  noise that the server dropped. It used to be discarded without sound or captions.
- Voice calls: a finished reply plays to its end when the next one starts. Its last words used to be cut off.
- Voice calls: a reply that arrives faster than it plays waits for its turn. More than 5 seconds of it used to end
  the call with "Voice playback buffer full".
- Voice calls: a reply starts once 60 ms of it have come, and again after a gap, as in the ESP32 SDK. Before, a packet
  that came a little late left a gap, heard as a short buzz.
- Video calls: a passing network error on UDP, such as "port unreachable", no longer ends the call. If the
  connection does not come back, the media and consent timeouts end it, as in the Linux client.
- Video calls: an Opus decoder that failed is replaced. Before, the rest of the call had no sound.

## [0.9.0] - 2026-12-30

Follows the official SDK up to commit `e03fbcc` (2026-12-29).

### Added

- `MicStats.gatedSamples` and `gatedSeconds`: microphone audio discarded before sending, for example
  while Muse speaks in half duplex or the input is held. It is never part of `sentSamples`.

### Fixed

- H.264 video: when the last packet of a frame is lost, its parts are no longer joined to the next
  frame. The unfinished frame is dropped, and a keyframe that follows shows at once.
- A UTF-8 byte order mark at the start of an NDJSON line is accepted, as in the official Python client.

## [0.8.2] - 2026-12-28

### Added

- `VoiceCall` takes `greeting`, sent as `proactive_greeting_enabled`, as the ESP32 SDK's call admission
  does. Muse speaks first when the call opens. The default stays `false`.

### Removed

- The `name` and `description` parameters of `soundPlayCommand` (added in 0.8.1). No official SDK has
  them; an app that needs another MP3 command registers its own.

## [0.8.1] - 2026-12-28

### Added

- `soundPlayCommand` takes an optional `name` and `description`, so an app can register the same MP3
  playback a second time under its own name, with its own player.

## [0.8.0] - 2026-12-28

### Changed

- A failed command now answers in the official Linux client's shape, `{"ok":false,"error":"<message>"}`,
  instead of `error:{code, message}`. `CommandFailure(code, message)` is unchanged; the code goes only
  to `onCommandEvent`, so write messages that explain themselves.

## [0.7.0] - 2026-12-28

### Changed

- The repository moved to [muserooms/muse-gadget-android](https://github.com/muserooms/muse-gadget-android).
  JitPack builds it as `com.github.muserooms.muse-gadget-android:<module>:vX.Y.Z` (was
  `com.github.ttsuru.muse-gadget-android`).
- **Breaking:** the packages are now `io.github.muserooms.muse.*` (were `io.github.ttsuru.muse.*`).
  Change the imports. The wake word libraries are rebuilt with the new JNI names.

## [0.6.5] - 2026-12-28

### Changed

- The silence timer starts only after Muse's reply has fully played. Before, it counted once no
  frame above the audible threshold was playing, so quiet stretches and audio still waiting in the
  queue or the device's buffer let it run during a long reply and end the call mid-sentence.
  `VoicePlayback.replying` covers that audio, for up to `REPLY_TAIL_MS` (10 s) after the last
  audible frame.
- At a call's overall limit (`overallTimeoutSec`), a reply that Muse is still speaking or working on
  finishes before the call ends, for up to two more minutes (`OVERALL_GRACE_MS`). Before, a long
  reply was cut off mid-sentence. Voice and video calls both wait.

## [0.6.4] - 2026-12-27

### Fixed

- A call no longer ends with "Incomplete AudioTrack write". A device may make the playback buffer
  smaller than asked (seen with `USAGE_VOICE_COMMUNICATION`); `AndroidPcm24kTrack` now reports the
  buffer it really got as `queueCapacityBytes`, and when the track is full it waits up to 40 ms,
  then drops the rest of that frame (`droppedBytes`) instead of failing. A dead track still fails.

## [0.6.3] - 2026-12-27

### Removed

- `BoundedDns` (added in 0.6.1). Name resolution is left to the system and the network again;
  `MuseApi.httpClient` uses OkHttp's default lookup.

## [0.6.2] - 2026-12-27

### Added

- `AndroidMic24kCapture(deviceRate = 16000)` opens a microphone that only runs at 16 kHz at its own
  rate and resamples it here (`Pcm16To24`, windowed sinc). Android's capture path resamples by linear
  interpolation, which cost the wake word detector enough of its score to miss a Japanese "Hey Muse".
  `AndroidMic24kCapture.nativeInputRate()` tells the rate the microphone runs at (API 29+), and
  `captureRateFor()` picks the capture rate for it.

### Changed

- `BoundedDns` waits 10 s instead of 5 s, long enough for Android to move past a first DNS server
  that does not answer, and then uses the last addresses found for the host instead of failing.

## [0.6.1] - 2026-12-27

### Fixed

- A name lookup no longer holds a request for minutes. The system lookup cannot be interrupted and
  OkHttp's timeouts do not cover it, so right after boot or a network change a VM lookup could wait
  far past its 15 s deadline. `MuseApi.httpClient` now gives up on a lookup after 5 s
  (`BoundedDns`).

## [0.6.0] - 2026-12-27

### Added

- `AndroidPcm24kTrack(usage = ...)` picks the audio usage Muse's voice plays as (default
  `USAGE_ASSISTANT`, as before). An app that turns the music down during a call can play the voice
  on another volume stream, such as `USAGE_VOICE_COMMUNICATION`.

## [0.5.1] - 2026-12-27

### Fixed

- The platform Opus codec no longer jams when it answers late. Each call now first takes the answers
  that came after the last call gave up. Before, they stayed in the codec, so each late answer added
  20 ms of delay, and once the codec had no free buffer every later frame failed until the call ended.
- A Keystore that fails for a moment no longer makes a sealed pairing look gone (which reported the
  device as unpaired and let a new pairing replace it) or the SDK token look unset. Such a pairing
  reads as unclear and is read again later; only data that can never be opened counts as gone.
  `SecretSealer.open` documents which exceptions mean that.
- Sealing is tried three times before a write fails, so a rotated token is not lost to a passing
  Keystore error.
- `saveNewPairing` seals the new pairing before it wipes the earlier owner's data, so a failed seal
  leaves that owner's pairing and data as they were.
- Temporary copies of `pairing.json` and `sdk_token` that an interrupted write left behind (plain
  text before 0.5.0) are deleted when the store opens.

## [0.5.0] - 2026-12-27

### Added

- Secrets encrypted at rest: `GadgetStateStore(dir, sealer = AndroidKeystoreSealer())` keeps the SDK
  token and the pairing (with its device tokens) sealed with AES-256-GCM under a key in Android
  Keystore. Plain files already there are sealed when the store opens. `SecretSealer` lets an app
  bring its own. Without a sealer the files stay plain, as in the official SDK. The store's new
  parameter comes before `onOwnerGone`, so a trailing lambda still means `onOwnerGone`.
- Tests that pair as the phone against a real `BleSetupController` and check each `wifi_failed` reason.
- Device tests for the platform Opus codec (`media-rtc`) and the bundled wake-word library
  (`wakeword`). Run them with `./gradlew connectedDebugAndroidTest`.
- GitHub Actions builds, tests and lints every push and pull request. Actions are named by major
  version and pinned in `.github/workflows/actions.lock`. Dependabot updates actions, Gradle
  dependencies and the interop tooling.

### Changed

- **Breaking:** the Kotlin package and Android namespace moved from `jp.nuits.muse` to
  `io.github.muserooms.muse`. Replace `import jp.nuits.muse.` with `import io.github.muserooms.muse.`.
  `libmuse_wakeword.so` was rebuilt for the new JNI names; its code is otherwise unchanged.
- Opus uses Android's own codec (MediaCodec). `media-rtc` no longer ships `libmuse_opus.so` and has
  no native code. `decode(null)` now returns 20 ms of silence instead of libopus loss concealment.
  The call code never calls `decode(null)`, so calls are not affected. The encoder may hold back its
  first frame, which is then not sent. The interoperability tests still use libopus on the computer's JVM.
- `THIRD_PARTY_NOTICES.md` moved to `docs/third-party-notices.md` and lists only what this repository
  contains. The README has a short list.
- The interoperability tooling uses the v0.4.0 names, and `upstream/contracts.txt` lists this fork's tests.

### Removed

- The tags `v0.3.0-echo.1`, `v0.3.0-echo.2` and `echo-muse-v0.2.0`, and their GitHub releases.

## [0.4.0] - 2026-12-27

### Changed

- **Breaking:** class and method names now follow the official Linux client. No aliases are kept.
  - `RealtimeVoiceCall` → `VoiceCall`, `RealtimeVideoCall` → `VideoCall`
  - `WakeVmAnswer` → `WakeAnswer`, `MuseApi.parseRetryAfterSeconds` → `MuseApi.retryAfterSeconds`
  - `LinkSession.openStreamRequest` → `LinkSession.streamRequest`
  - `CrashReports.startRun` → `CrashReports.watchRun`
  - `PairingSession.deviceInfoFields` → `PairingSession.deviceInfo`
  - `Pcm48To24Downsampler` → `Pcm48To24`, `Pcm24To48Upsampler` → `Pcm24To48`
  - `VoicePcmSink.writePcm` / `flushPcm` → `write` / `flush`
  - `WakeDetector.feed24k` → `feed`
- Versions are plain `vX.Y.Z` tags, without the `-echo.N` suffix.
- The default branch is `main`. `upstream` mirrors nuitsjp/muse-gadget-android's `main`.
- Japanese documents moved to `docs/ja/`, with a Japanese README at `docs/ja/README.md`.

### Added

- `WifiSetup.failureReason()` and `WifiFailure`: `wifi_failed` now carries the official `reason`
  (`not_found`, `wrong_password`, `unsupported_security`, `no_ip`, `timeout`, `muse_unreachable`).
- A warning when a Muse TLS chain goes through a retired root (emSign Root CA - C1,
  emSign ECC Root CA - C3), as the official client does. Compromised roots are still refused.
- `AGENTS.md` with the rules for changing this repository.

### Fixed

- BLE advertisement layout: the setup service UUID and manufacturer data are in the advertisement and
  the name is in the scan response, as protocols/README.md describes. They were the other way round.

## 0.3.0-echo.2 - 2026-12-27

The tag and release were removed; this entry is kept as history.

### Added

- Tests for the control link: text frames, the 128 KiB message limit, and commands that arrive before
  the register answer.

### Changed

- `LinkSession`'s socket listener is a named internal class, so tests can drive it.

## 0.3.0-echo.1 - 2026-12-27

The tag and release were removed; this entry is kept as history.

First release of this fork, built from the nuitsjp/muse-gadget-android v0.3.0 candidate
([PR #2](https://github.com/nuitsjp/muse-gadget-android/pull/2)).

### Added

- `GadgetService` options for apps: `ServicePolicy` (leave an unreachable VM resting, skip suspended
  VMs, wait while offline), `retryNow()`, `reconnect()`, `isWaiting`, `WaitReason`,
  `ServiceEvent.VmChosen`, `ServiceConnection`, and `onCommandEvent`.
- `device.skills` answered from the registered commands; `CommandCodes`; `Command.followsSkillRules`.
- Owner data: `GadgetStateStore(dir, ownerData, onOwnerGone)` deletes the app's owner files whenever
  the pairing goes.
- Crash report helpers for apps that turn them on: `startRun()` (now `watchRun()`) and
  `installUncaughtHandler()`.
- Input and output latency measured from `AudioTimestamp`, with fixed values as an option.
- The user's own words in a voice call, as `VoiceCallEvent.UserTranscript`.
- Silence timeouts an app can set.

### Changed

- Crash reports are off unless the app turns them on.
- Command results use the official codes: `unknown_skill` for an unknown command, `failed` for a
  cancelled handler.
- `fault.cause` and `version` in crash reports are trimmed to the official lengths.
- Published under `com.github.muserooms.muse-gadget-android`.

### Fixed

- Text frames after the handshake are ignored instead of closing the link; messages over 128 KiB
  close it with 1009; `link.invoke` runs even before the register answer.
- `pairing.json` was read again for every encrypted frame; it is now read when the file changes.
- Cancelling a video call's DNS lookup could leave an interrupt on a shared thread.

[Unreleased]: https://github.com/muserooms/muse-gadget-android/compare/v0.10.3...HEAD
[0.10.3]: https://github.com/muserooms/muse-gadget-android/compare/v0.10.2...v0.10.3
[0.10.2]: https://github.com/muserooms/muse-gadget-android/compare/v0.10.1...v0.10.2
[0.10.1]: https://github.com/muserooms/muse-gadget-android/compare/v0.10.0...v0.10.1
[0.10.0]: https://github.com/muserooms/muse-gadget-android/compare/v0.9.0...v0.10.0
[0.9.0]: https://github.com/muserooms/muse-gadget-android/compare/v0.8.2...v0.9.0
[0.8.2]: https://github.com/muserooms/muse-gadget-android/compare/v0.8.1...v0.8.2
[0.8.1]: https://github.com/muserooms/muse-gadget-android/compare/v0.8.0...v0.8.1
[0.8.0]: https://github.com/muserooms/muse-gadget-android/compare/v0.7.0...v0.8.0
[0.7.0]: https://github.com/muserooms/muse-gadget-android/compare/v0.6.5...v0.7.0
[0.6.5]: https://github.com/muserooms/muse-gadget-android/compare/v0.6.4...v0.6.5
[0.6.4]: https://github.com/muserooms/muse-gadget-android/compare/v0.6.3...v0.6.4
[0.6.3]: https://github.com/muserooms/muse-gadget-android/compare/v0.6.2...v0.6.3
[0.6.2]: https://github.com/muserooms/muse-gadget-android/compare/v0.6.1...v0.6.2
[0.6.1]: https://github.com/muserooms/muse-gadget-android/compare/v0.6.0...v0.6.1
[0.6.0]: https://github.com/muserooms/muse-gadget-android/compare/v0.5.1...v0.6.0
[0.5.1]: https://github.com/muserooms/muse-gadget-android/compare/v0.5.0...v0.5.1
[0.5.0]: https://github.com/muserooms/muse-gadget-android/compare/v0.4.0...v0.5.0
[0.4.0]: https://github.com/muserooms/muse-gadget-android/releases/tag/v0.4.0

# Changes from the upstream repository

[日本語](ja/fork-changes.md)

[muserooms/muse-gadget-android](https://github.com/muserooms/muse-gadget-android) is a fork of [nuitsjp/muse-gadget-android](https://github.com/nuitsjp/muse-gadget-android).

The working branch is `main`. The upstream `main` is kept as is on the branch `upstream`. This repository was created from the upstream v0.3.0 candidate ([PR #2](https://github.com/nuitsjp/muse-gadget-android/pull/2), branch `sdk-release/v0.3.0`, commit `6f72bfc`). PR #2 has not been merged upstream yet.

The changes that upstream does not have are listed below.

## Fixes to match the official specification

While writing [conformance.md](conformance.md), we found differences from the official SDK. The table lists the fixes for them.

| Change | Where |
|---|---|
| Answer `device.skills`. Use the official result codes (`unknown_skill` for an unknown command, `failed` for a cancellation). Failure replies use the Linux client's `{"ok":false,"error":"<string>"}`, and the result code goes only to `onCommandEvent`. Add `CommandCodes`. Check the code in `CommandFailure`. Add `Command.followsSkillRules` | `core/.../Commands.kt` |
| Ignore text frames after encryption setup has finished. Close the connection on a message over 128 KiB. Run commands that arrive before the registration reply | `core/.../LinkSession.kt` |
| Keep `fault.cause` within 47 printable ASCII characters and `version` within 31 characters. Add `watchRun()` and `installUncaughtHandler()` | `core/.../CrashReports.kt` |
| When the pairing goes, delete the data the app named as the owner's (`ownerData`, `onOwnerGone`) | `core/.../GadgetStateStore.kt` |
| Measure input and output latency with `AudioTimestamp`. `fixedInputLatencyMs` and `fixedOutputLatencyMs` can set fixed values | `media-rtc/.../AndroidAudioEngine.kt` |
| Put the service UUID and manufacturer data in the advertisement, and the name in the scan response. It used to be the other way round | `core/.../ble/AndroidBleGattServer.kt` |
| Add a reason (`reason`) to `wifi_failed`. Add `WifiSetup.failureReason()` and `WifiFailure` | `core/.../BlePairing.kt` |
| Log a warning for connections through the retired root certificates (emSign Root CA - C1, emSign ECC Root CA - C3) | `core/.../MuseTrustManager.kt` |
| Use Android's MediaCodec for Opus encoding and decoding. `libmuse_opus.so` was removed, and `media-rtc` no longer has native code. libopus is used only by tests that run on a desktop JVM | `media-rtc/.../MediaCodecOpus.kt` |

## Renamed to match the official client

In v0.4.0, class and method names were changed to match the official Linux client. The old names were not kept.

| Old name | New name | Official name |
|---|---|---|
| `RealtimeVoiceCall` | `VoiceCall` | `voice_call.VoiceCall` |
| `RealtimeVideoCall` | `VideoCall` | `video_call.VideoCall` |
| `WakeVmAnswer` | `WakeAnswer` | `muse_api.WakeAnswer` |
| `MuseApi.parseRetryAfterSeconds` | `MuseApi.retryAfterSeconds` | `muse_api.retry_after_s` |
| `LinkSession.openStreamRequest` | `LinkSession.streamRequest` | `LinkSession.stream_request` |
| `CrashReports.startRun` | `CrashReports.watchRun` | `error_report.watch_run` |
| `PairingSession.deviceInfoFields` | `PairingSession.deviceInfo` | `PairingSession.device_info` |
| `Pcm48To24Downsampler`, `Pcm24To48Upsampler` | `Pcm48To24`, `Pcm24To48` | `voice_audio.Pcm48To24` |
| `VoicePcmSink.writePcm`, `flushPcm` | `write`, `flush` | `LiveAudio.write`, `flush` |
| `WakeDetector.feed24k` | `feed` | `WakeWordDetector.feed` |
| `ReconnectDelay.take` (internal) | `Backoff.nextDelay` | `service.Backoff.next_delay` |

The names that still differ from the official ones, and why, are in [conformance.md](conformance.md#names).

## Additions for apps

| Change | Where |
|---|---|
| `GadgetService` gains `ServicePolicy` (do not wake a sleeping VM, do not connect to a `SUSPENDED` VM, wait while offline), `retryNow()`, `reconnect()`, `isWaiting`, the reason for a wait (`WaitReason`), `VmChosen`, the registered connection (`ServiceConnection`) and `onCommandEvent`. `commands` receives the pairing of that registration | `core/.../GadgetService.kt` |
| The SDK token and pairing data can be stored encrypted (`SecretSealer`, `AndroidKeystoreSealer`). Without a sealer they are stored in plain text, as in the official client | `core/.../SecretSealer.kt`, `core/.../GadgetStateStore.kt` |
| During a voice call, a transcript of what the user said reaches the app as `VoiceCallEvent.UserTranscript` | `media-rtc/.../VoiceCall.kt` |
| `AndroidPcm24kTrack(usage = ...)` selects the audio usage for Muse's voice. The default is `USAGE_ASSISTANT`, as in the official client | `media-rtc/.../AndroidAudioEngine.kt` |
| The app can set how long silence lasts before a call ends. There are three times: until the first speech, after speech, and after Muse asks a question (until the next reply). The defaults are 7, 15 and 30 seconds | `media-rtc/.../CallSilenceTimer.kt` |
| `VoiceCall(holdMicDuringReply = true)` keeps the half-duplex microphone shut until Muse's reply is over, pauses included, as the ESP32 SDK does. The default is `false`, as in the Linux client | `media-rtc/.../VoicePlayback.kt`, `VoiceTurns.kt` |

## Bug and performance fixes

| Change | Where |
|---|---|
| `pairing.json` was read again for every encrypted send (25 or more times a second during a call). Now only a result read as "valid" is kept, and the file is read again only when the size or modification time of `pairing.json` or `rejected.json` changes | `core/.../GadgetStateStore.kt` |
| Cancelling the DNS lookup for a video call could leave an interrupt flag on a shared thread and make the next task fail. The lookup now runs on a throwaway thread | `media-rtc/.../RtcVideoCall.kt` |
| On microphones that only run at 16kHz, Android converts to 24kHz with linear interpolation. This lowered the wake-word score and missed "Hey Muse" spoken with a Japanese accent. The microphone is now opened at 16kHz and converted to 24kHz with a windowed-sinc filter (Blackman window) (`Pcm16To24`, `AndroidMic24kCapture.nativeInputRate()`) | `media-rtc/.../Pcm16To24.kt`, `media-rtc/.../AndroidAudioEngine.kt` |
| When a device created an AudioTrack buffer smaller than requested (seen with `USAGE_VOICE_COMMUNICATION`), writes were partial and the call ended with "Incomplete AudioTrack write". `queueCapacityBytes` is now the actual buffer size. When the buffer is full, the SDK waits up to 40 milliseconds, then drops what it could not write and keeps the call going | `media-rtc/.../AndroidAudioEngine.kt` |
| The silence timer now starts only after Muse's reply has finished playing. It used to start counting whenever no audible sound was playing. So during a long reply (between sentences, while waiting for a final result, or while audio was still in the device buffer) it could start counting and end the call mid-conversation (`VoicePlayback.replying`; up to 10 seconds after the last audible sound) | `media-rtc/.../VoicePlayback.kt`, `VoiceCall.kt` |
| Any sound at the microphone stopped the countdown of the silence timer, so a call in a noisy room could stay open. Now only what the server takes for speech counts, for as long as it goes on (`CallerSpeech`) | `media-rtc/.../CallerSpeech.kt`, `VoiceCall.kt` |
| In a video call the server does not tell what it takes for speech. There, sound has to last about 0.3 seconds to count as speech. A shorter one does not cancel the countdown, and only leaves 3 seconds for words to follow (`RoomSound`) | `media-rtc/.../RoomSound.kt`, `VideoCall.kt` |
| When a call reaches its overall limit (`overallTimeoutSec`) while Muse is still speaking or working, or the user is talking, the call waits up to 2 minutes before ending (`overallDue`, `OVERALL_GRACE_MS`). The official client cuts the call even mid-reply | `media-rtc/.../OverallLimit.kt`, `VoiceCall.kt`, `VideoCall.kt` |
| 127.0.0.2 is not reachable on macOS, so `ApiReachabilityTest` skips that case | `core/src/test/.../ApiReachabilityTest.kt` |
| When the video decoder had no room for a frame, the following frames were decoded without it and could look broken. The picture now waits for the next keyframe and asks for one | `media-rtc/.../AndroidH264SurfaceDecoder.kt` |
| A control stream refused with 403 was treated as a dropped connection. It now waits at least 15 seconds, as the Linux client does | `core/.../LinkSession.kt` |
| An explicit `null` in JSON was read as the word "null" on Android (`optString`). It now counts as missing | `core/.../MuseTurn.kt` (`text`) and its callers |
| A question that Muse did not settle by name, or speech that the server dropped, kept a voice call and its microphone open until the overall limit. Turns are now counted as the ESP32 SDK counts them. The Linux client keeps them open | `media-rtc/.../VoiceTurns.kt` |
| The result of earlier work was discarded when it came after another question, and the end of a finished reply was cut off by the next one. Both are now heard, by the rules of the ESP32 SDK. The Linux client discards them | `media-rtc/.../VoiceCall.kt` (`ReplyGate`) |
| More than 5 seconds of queued reply audio ended the call. The rest now waits in the stream, as in the ESP32 SDK. The Linux client ends the call | `media-rtc/.../VoiceCall.kt`, `VoicePlayback.kt` |
| A reply was played as soon as its first packet came, so one that came a little late left a gap, heard as a short buzz. A reply now starts once 60 ms of it have come, and again after a gap, as in the ESP32 SDK. The Linux client starts at once | `media-rtc/.../VoicePlayback.kt` |
| The same in video calls, where the packets come over UDP and the device decodes video beside them: Muse's voice starts once 100 ms of it have come, and again after a gap | `media-rtc/.../VideoPlayback.kt` |
| One network error on UDP ended a video call. The Linux client ignores such errors, and so does this library now | `media-rtc/.../RtcVideoCall.kt` |
| After Android's Opus decoder failed once, a video call had no sound. A new decoder now takes its place | `media-rtc/.../RestartingOpusDecoder.kt` |

## Publishing

The JitPack group is `com.github.muserooms.muse-gadget-android`. The upstream group is `com.github.nuitsjp.muse-gadget-android`. Use a tag of this repository as the version (such as `v0.10.3`). Tags in the old formats (`v0.3.0-echo.1`, `v0.3.0-echo.2`, `echo-muse-v0.2.0`) were deleted.

## Taking in a new upstream release

Add upstream as the remote `upstream`, and move the branch `upstream` to upstream's `main`. Then merge it into `main`.

```sh
git remote add upstream https://github.com/nuitsjp/muse-gadget-android
git fetch upstream --tags
git push origin upstream/main:refs/heads/upstream
git switch main
git merge <new-tag>
```

If upstream already contains the same fix, resolve the conflicts in upstream's favour. Then check that `./gradlew test` passes before tagging.

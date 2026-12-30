# Migrating from v0.1.0

[日本語](ja/migration.md)

This document summarizes the APIs and defaults on this branch. Apps fetch a tag of this repository (such as `v0.10.0`). Use the same version for every module you use. APIs added in this fork are described in [fork-changes.md](fork-changes.md).

In v0.4.0, class and method names changed to match the official SDK. For the mapping from the old names, see [Names aligned with the official SDK in fork-changes.md](fork-changes.md#renamed-to-match-the-official-client).

## Calling in a side chat

Pass the ID of the VM to connect to as `vmId`. Pass the ID of the side chat the app chose as `threadId`. For the main chat, pass `null`. Empty or blank values are rejected. Do not use the call's `callId` or the ready response's `sessionId` as a chat ID.

```kotlin
import io.github.muserooms.muse.audio.AndroidMic24kCapture
import io.github.muserooms.muse.audio.AndroidPcm24kTrack
import io.github.muserooms.muse.protocol.GadgetStateStore
import io.github.muserooms.muse.protocol.VoiceCall
import io.github.muserooms.muse.protocol.withCallSession

// Call after the app has obtained the recording permission.
suspend fun talk(store: GadgetStateStore, vmId: String, threadId: String?): String =
    store.withCallSession(vmId) { link ->
        AndroidMic24kCapture().use { mic ->
            AndroidPcm24kTrack().use { speaker ->
                val call = VoiceCall(
                    session = link,
                    deviceId = link.device.nodeId,
                    threadId = threadId,
                    screen = true,
                )
                call.run(mic, speaker)
            }
        }
    }
```

`withCallSession` reloads the current pairing. It opens a call connection when exactly one VM matches. This connection does not do the usual device registration. The default `appId` for calls is `hatch-web`. A numeric value must be a positive signed 64-bit integer written in decimal.

In a voice call, `VoiceCallEvent.Ready` is sent once the requested chat matches the `thread_id` in the ready response. If no chat is given, the `thread_id` that Muse assigns is put into `call.threadId` and the end-call body. If it differs from the requested chat, the call fails and nothing is placed to another chat.

For a video call, use `VideoCall(session = link, deviceId = link.device.nodeId, videoSink = decoder, threadId = threadId)`. The same chat is used inside JOIN, in the HTTP body and in the end request. To show video, use `AndroidH264SurfaceDecoder`; to save it in Annex B format, use `VideoStream`. To do both at once, use `VideoOutputs`. Check that saving completed, and check `error` and `dropped`. The app releases decoders and files.

## Inputs and defaults

| Item | What to check when migrating |
|---|---|
| Screen and silence end | `screen` for voice calls defaults to `false`. On a device with a screen, set `true` explicitly. To use the app's own short countdown, pass `silenceTimer`. |
| Timeouts | Defaults: 45 s silence, 300 s overall, 35 s ready, 10 s cleanup. Video calls also have a timeout for when no media arrives, 10 s by default. The arguments are, in order, `idleTimeoutSec`, `overallTimeoutSec`, `readyTimeoutSec`, `cleanupTimeoutSec` and `mediaTimeoutSec`. |
| PCM input | 24 kHz, mono, PCM16LE. For your own microphone source, set `VoicePcmSource.realtime = true` explicitly. The SDK drops held audio for live input and waits for finite input. If you feed input through a queue, report it with `backlogBytes()` even when it is empty. `null` means there is no queue. Report input and output latency with `VoicePcmSource.inputLatencyMs` and `VoicePcmSink.outputLatencyMs` (up to 2000 ms). The SDK uses these values to hold back input in half duplex and to wait for playback at the end of a call. `AndroidPcm24kTrack` and `AndroidMic24kCapture` report values measured from `AudioTimestamp`. While they cannot measure, they report 0. To use a fixed value, pass `AndroidPcm24kTrack(fixedOutputLatencyMs = ...)` and `AndroidMic24kCapture(fixedInputLatencyMs = ...)`. These argument names changed in v0.4.0. Muse's voice plays as `USAGE_ASSISTANT` audio by default. You can change the kind with `AndroidPcm24kTrack(usage = ...)`. Open the microphone at 16000, 24000 or 48000 Hz with `AndroidMic24kCapture(deviceRate = ...)`. Opening it at the rate the microphone actually runs at avoids Android's linear-interpolation resampling. Find that rate with `AndroidMic24kCapture.nativeInputRate()`, and turn it into the rate to open with `captureRateFor()`. |
| Pairing state | `GadgetStateStore.pairingState()` tells apart `GONE`, `VALID`, `INVALID`, `UNCLEAR` and `REJECTED`. A pairing deleted or revoked on the Muse side is recorded in `rejected.json` by `reject()`. A recorded pairing is not reconnected, even after a restart. To act right after an unpair notice, use `onUnpaired` of `LinkSession`. |
| Microphone | Half duplex by default. For full duplex, for example with headphones, set `halfDuplex = false`. To keep the microphone shut through the pauses in Muse's reply, set `holdMicDuringReply = true` (voice calls). `micThreshold` is 0 to 32767; 0 turns it off. With a threshold set, quiet sound also passes for 400 ms from when sent speech was captured. Speech dropped before sending, for example while held, does not extend this period. In voice calls, set `collectMicStats = true` to read `micStats`. Audio discarded before sending is counted in `gatedSamples` and `gatedSeconds`, not in `sentSamples`. |
| WAV input | When the `data` length is `0xffffffff` or `0x7fffffff`, `WavAudio` reads to the end of the input. If the last sample then has only one byte, `nextFrame()` throws `IllegalArgumentException`. The same happens when input of known length is short of samples. Be ready for read errors during a call. |
| Events | Handle `ResponseStarted`, `ResponseDone` and `AudioChunk`. `PlaybackFlushed.responseIds` lists the responses that were dropped. `AudioChunk.offset` is in samples. Do not wait for recording or playback inside a callback. |

To listen for the wake word, the app calls `listenForCalls` of `WakeWordDetector` explicitly. Set the sensitivity with `WakeSensitivity` and the model with `model`. Call `selfCheck()` before use and `close()` when done. Errors from the given model are returned to the caller as they are.

When the wake word starts a call, microphone audio is sent until the call ends, even after a false detection. So make sure that turning listening off also stops call setup and the call. To do that, run the call from `onWake` in the same coroutine. To stop listening, cancel the `listenForCalls` job and wait for it to finish.

Inside `onWake`, check the VM and owner again. Pass `WakeWordInput.nextFrame()` and `backlogBytes()` as the call input. Set `wakePreRollBytes` to `preRollBytes`. If the wake word part is not sent, still pass 0, not `null`. A voice call ends with `no_speech` if there is no speech for 5 seconds in the audio sent after the pre-roll. For a manual call, set `wakePreRollBytes = null`. If the buffer waiting for live audio to start overflows, `WakeWordBacklogException` is thrown. Make sure the call has ended before the detector listens again.

## Ending calls and connections

Operations shared by voice and video calls are available through `RealtimeCall`. `VideoCall.bargeIn()` is now a suspend function, as in voice calls. Move code that called it synchronously into a coroutine tied to the call. The video-only `requestKeyframe()` is still called on `VideoCall`.

A call instance can be used only once. When the user chooses to end the call, the app calls `requestHangup()`. `run` returns the end reason. If setup fails or the end cannot be confirmed, it throws. If it is cancelled from outside, let the cancellation propagate as it is.

`admissionSent` tells whether sending the start request was attempted. Even if the ready notice did not arrive, the app must not place a new call automatically. Check `endCallAcknowledged` and, for voice calls, `mediaDrainIncomplete` separately. If an exception happens during the call and cleanup also fails, the original exception is thrown. The cleanup failure is available in `cleanupError`.

When you resend the end-call body received in `onRemoteCleanupFailed`, send it only to the same VM of the same owner. Send the bytes unchanged. The end is confirmed only when `LinkSession.sendEndCall(body, timeoutMs)` returns `EndCallResult.ACKNOWLEDGED`. `REJECTED` means HTTP 4xx, and `UNCONFIRMED` means any other response that could not be confirmed. Network failures and cancellation surface as exceptions. Do not log the body or credentials.

From v0.8.0, a failed command replies with `{"ok":false,"error":"<string>"}`, the same as the official Linux client. Up to v0.7.0 it was `error:{code, message}`. You still write `CommandFailure(code, message)` the same way, but only the message reaches Muse. If you used the result code to convey the reason, rewrite the message so that it explains the reason by itself. The result code is still available in `onCommandEvent`.

Apps that open the registration connection many times should use `GadgetService` or share `CommandSlots` across connections. `device.health` is built into the SDK. If you do not provide a guide, set `guide = null` and leave out `capabilities` too. Crash reports are optional.

`streamHttp` checks the order and limits of responses. When a stream's HTTP request is rejected, check the status code of `HttpStatusException` and the length-limited body. To tell whether a sent chat succeeded, use `sendAndWait`, and check `ChatResult.problem` and `partial` in the result.

## Re-setup and sound effects

Use `start(force = true)` only to redo setup over BLE. In the default mode, the connection to the VM is checked over the device's current network connection. To let the app configure Wi-Fi, pass `mode = ProvisioningMode.CONFIGURE_WIFI` together with `wifiSetup`. `TOKENS_ONLY` does not check the connection, so `SavedPairing.vmVerifiedAtSetup` is `false`.

Give your own `SoundPlayer` an `interruptions: Long`. Increase this value each time a call starts, sound is muted, or playback stops. In `play(mp3, limitMs, beforeStart)`, call `beforeStart()` after preparation finishes and right before playback. While muted, report `State.MUTED` as the state. The limits are 512 KiB for the MP3, 45 seconds for the download and 30 seconds for playback. If playback is interrupted before the fetch finishes, do not play the stale sound.

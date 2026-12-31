# Guide

[日本語](ja/guide.md)

This page explains how to use [muse-gadget-android](../README.md). Related documents:

- Summary of the official specification: [protocol-spec.md](protocol-spec.md)
- Differences from the official SDK: [conformance.md](conformance.md)
- Changes from the fork source (nuitsjp/muse-gadget-android): [fork-changes.md](fork-changes.md)
- How to verify: [muse-protocol-scope.md](muse-protocol-scope.md)

## Setup

Get the modules you need from [JitPack](https://jitpack.io/#muserooms/muse-gadget-android). Use the same version for every module. The version is a tag of this repository (such as `v0.10.2`).

```kotlin
// settings.gradle.kts, inside dependencyResolutionManagement
repositories {
    google()
    mavenCentral()
    maven("https://jitpack.io") {
        content { includeGroup("com.github.muserooms.muse-gadget-android") }
    }
}
```

```kotlin
// The app's build.gradle.kts
dependencies {
    val version = "v0.10.2"
    implementation("com.github.muserooms.muse-gadget-android:media-rtc:$version")
    implementation("com.github.muserooms.muse-gadget-android:wakeword:$version")
}
```

For text chat only, `com.github.muserooms.muse-gadget-android:core:$version` is enough. You can also add the source as a git submodule. In that case, replace the same coordinates with `dependencySubstitution` in `includeBuild`.

## Pairing and storage

### Storage folder

Give `GadgetStateStore` a folder private to the app. Choose one that is not backed up, for example `GadgetStateStore(File(context.noBackupFilesDir, "muse"))`. Create only one `GadgetStateStore` instance per folder, and keep using it.

Without a `sealer`, the SDK writes the stored data as plain text (encryption is described in the next paragraph). Do not share the files between users or write them to logs.

The SDK token and the pairing (the device's access token and refresh token) can be stored encrypted. Pass `GadgetStateStore(dir, sealer = AndroidKeystoreSealer())`. This feature is not in the official SDK.

`AndroidKeystoreSealer` encrypts with AES-256-GCM, using a key that never leaves Android Keystore. The key belongs to the app, so other apps and copies of the files cannot read the data. Whether the key is protected by hardware (such as a TEE) depends on the device. On a device whose Keystore runs in software, an attacker with root can also read the key. To see where the key is kept, run the device test `reportsWhereTheKeyIsKept`. The result goes to logcat with the tag `MuseKeystore`.

Files saved as plain text before encryption was turned on are encrypted when the SDK opens the folder. If the key is lost (for example, when the app's data is cleared), the SDK token becomes unregistered and the pairing becomes unreadable. Register and pair again in that case. When the Keystore fails for a moment, the SDK does not treat the pairing as gone. It waits and reads again.

To use your own encryption, implement `SecretSealer`. When given data that can never be opened, throw `AEADBadTagException` or a similar exception. The SDK treats any other exception as a temporary failure.

### BLE pairing

`AndroidBlePairingServer` needs a device with Bluetooth turned on that can act as a BLE peripheral. On Android 12 and later, the app must request the `BLUETOOTH_CONNECT` and `BLUETOOTH_ADVERTISE` permissions at runtime.

Create a new instance for each pairing and call `start()`. If a readable pairing already exists, `start()` throws `AlreadyPairedException`. If `store.hasUnreadablePairing()` returns `true`, tell the user on screen that the previous pairing cannot be read. Then call `start()` when the user asks for it. Calling `start()` does not remove the previous pairing. It is replaced when the new pairing is saved. When the file or the Keystore only cannot be read for the moment, `hasUnreadablePairing()` also returns `true`, but `start()` throws `AlreadyPairedException`. In that case, wait a while and try again. Use `start(force = true)` only when the user chooses to set the device up again.

While pairing is open, the SDK changes the device's Bluetooth name for a while. If the original name is empty or cannot be changed, it advertises without the device name. Whether the Muse app can then find the device depends on the device and the scan settings.

Call `stop()` to close pairing. The SDK then restores the Bluetooth name. If Bluetooth is off, the name is restored the next time the same process sees Bluetooth turned on. If the process ends before that, or the permission is revoked, the original name cannot be restored.

### SDK token

To use an SDK token, call `store.saveSdkToken(...)` before pairing starts. The SDK includes the token in the encrypted status it sends after `confirm_app` is confirmed.

### Connection check

For a direct connection, the SDK tries the IPv4 and IPv6 addresses returned by DNS in order. The check ends as soon as one connects. The default time limit is 5 seconds, and it covers name resolution and the connections to all candidates together. With an HTTP proxy, the result of CONNECT decides. On the device, `onStatusUpdate` shows where a failure happened: connection, name resolution, fetching VMs, rejected authentication, and so on.

With the default `ProvisioningMode.CURRENT_CONNECTION`, the SDK checks on the current network that the API is reachable and that VMs can be listed. In this mode `ssid` and `password` must be strings, but their values are not used to connect. To save only the tokens, use `TOKENS_ONLY`. Then leave `ssid` and `password` both empty, or omit them.

To join a new network, pass `CONFIGURE_WIFI` and a `WifiSetup`. `WifiSetup` must return `true` only when it connected with the requested authentication method. If it returns a reason from `failureReason()` on failure (`WifiFailure.NOT_FOUND`, `WRONG_PASSWORD`, and so on), the SDK sends that reason to the Muse app as the `wifi_failed` reason. The app must obtain the permissions it needs and the user's consent.

### Token refresh and waking a VM

Use `store.refresh(pairing)` to refresh the tokens, and `store.wake(pairing, vmId)` to wake a VM. A refresh replaces both the access token and the refresh token. Read the pairing again afterwards. Do not refresh the same token at the same time from another process or from a copied storage folder.

### Owner data

Pass the app's files and folders that belong to the pairing's owner with `GadgetStateStore(dir, ownerData = listOf(...), onOwnerGone = { ... })`. Examples are screens Muse made and settings it saved. When the pairing goes, the SDK deletes the files you passed and then calls `onOwnerGone`. The pairing goes when:

- it is unpaired
- Muse rejects it
- the token expires
- a new pairing replaces it

The official Linux client also never leaves the previous owner's files to the next owner.

The SDK calls `onOwnerGone` while holding the store's lock. Keep it short. `ownerData` cannot contain the storage folder itself or a folder that contains it.

## Link chat example

This example sends one message to a side chat from a paired device. `thread` is a non-empty thread ID that the app provides. An app that stays connected should reconnect or authenticate again according to the outcome `run` returns (`LinkOutcome`).

```kotlin
import io.github.muserooms.muse.protocol.*
import kotlinx.coroutines.*
import org.json.JSONObject

suspend fun ask(store: GadgetStateStore, thread: String, message: String): String =
    withContext(Dispatchers.IO) {
        val pairing = checkNotNull(store.loadPairing())
        val owner = pairing.pairingId
        val (vms, status) = MuseApi.fetchVmsWithStatus(
            pairing.accessToken, ServerHosts.apiRoot(pairing.apiUrlV2)
        )
        check(status == 200)
        val vm = checkNotNull(MuseApi.selectVm(vms, pairing.preferredVmId))
        val device = DeviceDescription(
            nodeId = pairing.nodeId,
            displayName = "Desk",
            version = "1.0",
            guide = "Use desk.read to read a label.",
        )
        val read = Command("desk.read", "Read a label",
            required = mapOf("key" to Parameter(JsonType.STRING, "Label key")),
        ) { args ->
            JSONObject().put("label", args.getString("key"))
        }
        val link = LinkSession(
            noiseHost = ServerHosts.noiseHost(pairing.noiseHost),
            vmId = MuseApi.vmSessionId(vm),
            vmAuthToken = vm.vmAuthToken,
            device = device,
            ownerGuard = { store.pairingMatchesOwner(owner) },
            commands = { listOf(read) },
        )
        val stop = CompletableDeferred<Unit>()
        val connection = launch { link.run(stop) }
        try {
            link.waitRegistered()
            link.chat(message, sessionId = thread).joinToString("\n") { it.text }
        } finally {
            stop.complete(Unit)
            connection.join()
        }
    }
```

### Command handlers

A `Command` handler returns the payload on success. To tell Muse why a command failed, throw an exception such as `throw CommandFailure("busy", "Wait for playback to finish", JSONObject().put("retry_ms", 500))`. The SDK then answers Muse with `{"ok":false,"error":"<message>"}`, the same shape as the official Linux client. If you pass a `payload`, the answer includes it too.

The result code (`busy` in this example) is not sent to Muse. The SDK passes it only to the app's `onCommandEvent`. Muse receives only the message, so write it so that the reason and what to do next are clear from the message alone. Put only information that is safe to disclose in the message and the `payload`. For any exception other than `CommandFailure`, the SDK does not send the exception's text.

In handlers, use work that can be cancelled. Run blocking work on a suitable dispatcher.

### Command names and limits

A command name is two or more parts joined by dots. Each part uses lowercase letters, digits and underscores, and starts with a letter. The whole name is at most 64 characters. Names starting with `system.`, `file.`, `device.` or `link.` are reserved. The SDK registers `device.health` itself, and also `device.guide` when there is a `guide`.

The official Skills rules allow a name of up to 48 bytes and a description of up to 300 bytes. `Command.followsSkillRules` tells whether a command fits these rules. The SDK still registers a command that does not fit. The official Linux client does not refuse it either. Muse may, however, cut the description short.

When Muse calls `device.skills`, the SDK answers with the list of registered commands (`{"v":1,"skills":[...]}`). Like `device.guide`, this answer does not use the four concurrent execution slots and returns at once.

`CommandCodes` holds the official result codes `unknown_skill`, `invalid_params`, `busy`, `unsupported`, `failed` and `timeout`. When the SDK receives a command that is not registered, it answers Muse with `"unknown command"` and passes `unknown_skill` to `onCommandEvent`. A `CommandFailure` code is at most 32 characters and starts with a lowercase letter. It may contain only lowercase letters, digits and underscores. A `CommandFailure` cannot be created with any other code.

A command's time limit is 1 to 600,000 ms, and the default is 30,000 ms. The time limit registered with Muse is this value plus 5,000 ms. If the whole registration does not fit in 256 KiB, the SDK leaves out the commands that do not fit: they are neither registered nor run. It reports the left-out commands through `onCommandsOmitted`. If a whole answer is larger than 96 KiB, the SDK answers with an error instead. The SDK checks the types of required and optional arguments, and passes only the declared arguments to the handler.

### Using LinkSession

Call `LinkSession.run` only once per instance. When a send fails, the SDK drops the connection. To reconnect, create a new instance.

With the optional `LinkSession` argument `onCommandEvent`, you can see the command name and the result. The values reported are:

| Value | Reported when |
|---|---|
| `received` | a request is received |
| `started` | the arguments have been checked and the app's handler is about to be called |
| `ok` | the handler finished |
| `dropped` | the answer was dropped |
| error code | the request was refused |

A command name that is not registered is reported as `unknown`. Arguments and answer bodies are not reported. Do not put personal information in your own error codes. Keep the callback short.

To stay connected all the time, `run()` `GadgetService(store, device, commands = { owner -> listOf(read) })` in a coroutine of the app. Call `stop()` to end it. `commands` receives the pairing of the current registration (`SavedPairing`). The current registered connection is available as `session`.

If you recreate `LinkSession` yourself, pass the same `CommandSlots`. This limits concurrent execution to four commands, including commands still running from before the disconnection. For details, see [Staying connected](#staying-connected-gadgetservice).

### Crash reports

Crash reports are optional. By default, the SDK records nothing and sends nothing. To use them, wrap the whole run of the resident service in `store.crashReports.trackService { ... }`, and pass the same `crashReports` to Link. With `GadgetService`, set `reportCrashes = true`.

In an app whose service work does not fit in one coroutine, start recording with `val run = store.crashReports.watchRun()`. Call `run.close()` when the service stops normally. After `store.crashReports.installUncaughtHandler()` is called, the SDK also records uncaught exceptions, then passes them to the original handler.

The SDK sends only:

- the reason
- the count
- the version (up to 31 characters)
- the uptime in seconds
- the exception's class name (up to 47 printable ASCII characters)

Exception messages and stack traces are never sent. If the previous run left no record of a normal exit and the device has not restarted since, the SDK records it as `unclean_exit`.

## Staying connected (GadgetService)

`GadgetService` stays connected with the same steps as `service.py` in the official Linux client. When 3 hours have passed since the token was saved, it refreshes the token before asking for VMs. If the refresh fails, it waits 5 minutes before trying again. If `fetch_vms` returns 401, it refreshes the token once. If the request is still refused, it waits at least 15 seconds.

When a connection that lasted at least 30 seconds after registration closes, it reconnects after 1 second. Otherwise it waits 2 seconds, doubling the wait each time up to 60 seconds. When the VM cannot be reached (502 to 504), it wakes the VM with `POST /vm/wake`.

Apps that need behaviour different from the official client set it with `policy = ServicePolicy(...)`.

| Setting | Default (same as official) | When changed |
|---|---|---|
| `wakeUnreachableVm` | `true`. Wakes a VM it cannot reach | `false`. Does not wake the VM; checks again at an interval that starts at `restingPollMs` and doubles, up to `restingPollMaxMs` |
| `skipSuspendedVm` | `false`. Ignores the state in `fetch_vms` | `true`. Does not connect to a VM with `vm_state: SUSPENDED`; checks again at the same interval as above |
| `isNetworkAvailable` | Always `true` | While `false`, sends no requests and checks again every `offlinePollMs` |

`vm_state` is not in the official documents, but the server sends it.

`retryNow()` ends the wait, but only while the service is waiting. Use it when the network comes back or pairing has finished, for example. Calling it while connected or while connecting does nothing. `isWaiting` tells whether the service is waiting. `reconnect()` closes the current connection and reconnects without waiting.

Use the `ServiceEvent` values sent to `onEvent` to show the state on screen. The events are:

| Event | Contents |
|---|---|
| `Waiting` | The reason for waiting (`WaitReason.RETRY`, `UNPAIRED`, `OFFLINE`, `TOKEN`, `NO_VM`, `VM_RESTING`) |
| `VmChosen` | The chosen VM, and whether `fetch_vms` reports it as suspended |
| `Registered` | `connection` (`ServiceConnection`) holds the registration's pairing, the VM, the endpoint and the `LinkSession`. Use it to open a call connection to the same VM |
| `TokenRefused`, `Disconnected` with `LinkOutcome.UNPAIRED` | The pairing is gone. The SDK has already marked the pairing and deleted it |

`onCommandEvent` on `GadgetService` reports the receipt, start and result of commands, as on `LinkSession`.

## Chat and attachments

`link.sendAndWait(ChatMessage.Text("こんにちは"), sessionId = thread)` returns a `ChatResult`. It holds the send state, the send receipt, the answer so far and the task result. `ChatMessage.Image` and `ChatMessage.Voice` can be sent too. When `sent == ChatSendState.UNKNOWN`, the message may already have been sent. The app must not resend it automatically.

To also show conversations from other devices, create a `LiveUsers` and a `LiveReplies` for each subscription, and pass the `subscribeChat` events to `feed`. Call `LiveUsers.beginSend()` before the app sends. Call `finishSend(receipt)` after a successful send, or `finishSend(null)` on failure. Show the returned post on screen.

### How chat() works

`link.chat("こんにちは")` returns these replies in the main chat:

- replies that follow your own `message.user`
- replies whose parent chain leads back to the send receipt ID

A reply being received is followed to the end, even after another user sends a message. If the task completes with no text to show, it returns an empty list.

`chat()` throws `IOException` when:

- only widgets or commentary arrived, and the subscription ended before the task completed
- the task failed

When the overall time limit runs out, it throws `TimeoutCancellationException`. Calls to `chat()` on the same chat of the same connection run one at a time, in order. Time spent waiting in line counts toward `timeoutMs`. A request whose time runs out while it waits is not sent.

When `sessionId` is a side chat ID, and only when the first subscription gets HTTP 404, the SDK sends once to create the thread and subscribes again. `link.openSideChat(id).exists` checks whether the thread exists without creating it.

In a side chat, the SDK matches the `chatHistory` history against the session, the device, the send receipt ID and `root_message_execution_id`. If a new reply arrives during matching, it fetches the history again. If the history is not complete within 5 seconds after replies settle, it throws `IOException`.

### Sending and attachments

To send without waiting for a reply, use `sendChat`. Send a WAV voice note with `sendVoice(wavBytes, message = "要約して")`, and an image with `sendImage(bytes, "image/png", message = "説明して")`. An attachment is 1 byte to 2 MiB. Images may be JPEG, PNG, GIF or WebP. If `voice` is omitted for a voice note, Muse decides the reply format.

To get the reply as speech, set `voice = true`. Pass the reply's `messageId` to `streamTts` to receive MP3 chunks. The SDK uses `/api/voice/tts-stream`, and uses `/voice/tts-stream` only when that returns HTTP 404.

### Subscribing over several turns

To subscribe to a dedicated side chat over several turns, share one `ReplayScope` for the same thread on the same connection. Confirm that the subscription has started with `onOpen` of `subscribeChat`. Then, in the same coroutine, do the following in order.

1. For each turn, create `val turn = MuseTurn(id, ownsChat = true, replayScope = scope)` and pass each received event to `turn.feed(event)`. After sending, call `turn.acknowledge(receipt)` so that events that arrived before the send receipt also count for the turn.
2. To ask a follow-up in the same turn, call `turn.expectFollowUp()` before sending. Pass the follow-up's send receipt to `turn.acknowledge(receipt, followUp = true)`. `complete()` tells whether the answer is complete. `settled()` tells whether the grace period for an empty answer has passed.
3. To end a turn, call `turn.retire()`. Record events received while idle with `scope.observeIdle(event, id)`. Record a send that does not wait for an answer with `scope.retireRequest(receipt)`. The SDK leaves out replayed events with a recorded ID from the next turn.

## Voice, video and wake word

`run` of `VoiceCall` and `VideoCall` takes a `VoicePcmSource` and a `VoicePcmSink`. The app provides `AndroidMic24kCapture` and `AndroidPcm24kTrack`. These two classes measure input and output latency from Android's audio timestamps (`AudioTimestamp`) and report it. The SDK uses the reported latency for two things: how long to mute the microphone in half-duplex, and how long to wait for playback to finish at the end of a call. The official client uses the latency its audio device reports in the same way.

While the latency cannot be measured, it counts as 0. To use fixed values, pass `fixedInputLatencyMs` and `fixedOutputLatencyMs`.

`AndroidPcm24kTrack` plays Muse's voice as `USAGE_ASSISTANT` audio. On Android 11 and earlier, this audio shares the music volume. An app that lowers the music volume during a call can pass another usage to `usage` (such as `AudioAttributes.USAGE_VOICE_COMMUNICATION`). This keeps Muse's voice at the same loudness.

To use WAV files, pass `WavAudio(input, output)` as both the input and the output. The audio format is 24 kHz, mono, PCM16LE.

An app that records audio declares `<uses-permission android:name="android.permission.RECORD_AUDIO" />` in its own `AndroidManifest.xml`. Apps that do not record do not need it. Obtain the runtime permission before recording. Close the input and the output when the call ends.

To receive video, implement `VideoH264Sink` or use `AndroidH264SurfaceDecoder.attachSurface`. Call `release()` when finished.

`AvatarSync.sync` syncs the avatar's still image and per-state MP4s into a folder private to the app. Set the preferred size of the still image with `stillEdge`. Set whether to prefer the light color scheme with `preferLight`.

`soundPlayCommand` is a command that fetches an MP3 (up to 512 KiB) from the same VM and plays up to 30 seconds of it. The command succeeds as soon as playback starts. Keep the `AndroidSoundPlayer` in an object that lives while sound plays, such as a service. Register it with `commands = { listOf(soundPlayCommand(player)) }`. If another request arrives during a download or playback, the SDK answers `busy`. When a call starts, call `interrupt()` to stop the pending fetch and the playback. `close()` stops preparation and playback. Call it when you are done with the player.

Pass 24 kHz mono audio to `WakeWordDetector` as a `ShortArray`. Call `close()` when you are done with it.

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

## Inputs and defaults of calls

| Item | What to know |
|---|---|
| Screen and silence end | `screen` for voice calls defaults to `false`. On a device with a screen, set `true` explicitly. To use the app's own short countdown, pass `silenceTimer`. |
| Timeouts | Defaults: 45 s silence, 300 s overall, 35 s ready, 10 s cleanup. Video calls also have a timeout for when no media arrives, 10 s by default. The arguments are, in order, `idleTimeoutSec`, `overallTimeoutSec`, `readyTimeoutSec`, `cleanupTimeoutSec` and `mediaTimeoutSec`. |
| PCM input | 24 kHz, mono, PCM16LE. For your own microphone source, set `VoicePcmSource.realtime = true` explicitly. The SDK drops held audio for live input and waits for finite input. If you feed input through a queue, report it with `backlogBytes()` even when it is empty. `null` means there is no queue. Report input and output latency with `VoicePcmSource.inputLatencyMs` and `VoicePcmSink.outputLatencyMs` (up to 2000 ms). The SDK uses these values to hold back input in half duplex and to wait for playback at the end of a call. Open the microphone at 16000, 24000 or 48000 Hz with `AndroidMic24kCapture(deviceRate = ...)`. Opening it at the rate the microphone actually runs at avoids Android's linear-interpolation resampling. Find that rate with `AndroidMic24kCapture.nativeInputRate()`, and turn it into the rate to open with `captureRateFor()`. |
| Pairing state | `GadgetStateStore.pairingState()` tells apart `GONE`, `VALID`, `INVALID`, `UNCLEAR` and `REJECTED`. A pairing deleted or revoked on the Muse side is recorded in `rejected.json` by `reject()`. A recorded pairing is not reconnected, even after a restart. To act right after an unpair notice, use `onUnpaired` of `LinkSession`. |
| Microphone | Half duplex by default. For full duplex, for example with headphones, set `halfDuplex = false`. To keep the microphone shut through the pauses in Muse's reply, set `holdMicDuringReply = true` (voice calls). `micThreshold` is 0 to 32767; 0 turns it off. With a threshold set, quiet sound also passes for 400 ms from when sent speech was captured. Speech dropped before sending, for example while held, does not extend this period. In voice calls, set `collectMicStats = true` to read `micStats`. Audio discarded before sending is counted in `gatedSamples` and `gatedSeconds`, not in `sentSamples`. |
| WAV input | When the `data` length is `0xffffffff` or `0x7fffffff`, `WavAudio` reads to the end of the input. If the last sample then has only one byte, `nextFrame()` throws `IllegalArgumentException`. The same happens when input of known length is short of samples. Be ready for read errors during a call. |
| Events | Handle `ResponseStarted`, `ResponseDone` and `AudioChunk`. `PlaybackFlushed.responseIds` lists the responses that were dropped. `AudioChunk.offset` is in samples. Do not wait for recording or playback inside a callback. |

To listen for the wake word, the app calls `listenForCalls` of `WakeWordDetector` explicitly. Set the sensitivity with `WakeSensitivity` and the model with `model`. Call `selfCheck()` before use and `close()` when done. Errors from the given model are returned to the caller as they are.

When the wake word starts a call, microphone audio is sent until the call ends, even after a false detection. So make sure that turning listening off also stops call setup and the call. To do that, run the call from `onWake` in the same coroutine. To stop listening, cancel the `listenForCalls` job and wait for it to finish.

Inside `onWake`, check the VM and owner again. Pass `WakeWordInput.nextFrame()` and `backlogBytes()` as the call input. Set `wakePreRollBytes` to `preRollBytes`. If the wake word part is not sent, still pass 0, not `null`. A voice call ends with `no_speech` if there is no speech for 5 seconds in the audio sent after the pre-roll. For a manual call, set `wakePreRollBytes = null`. If the buffer waiting for live audio to start overflows, `WakeWordBacklogException` is thrown. Make sure the call has ended before the detector listens again.

## Ending calls and connections

Operations shared by voice and video calls are available through `RealtimeCall`. `bargeIn()` is a suspend function: call it from a coroutine tied to the call. The video-only `requestKeyframe()` is on `VideoCall`.

A call instance can be used only once. When the user chooses to end the call, the app calls `requestHangup()`. `run` returns the end reason. If setup fails or the end cannot be confirmed, it throws. If it is cancelled from outside, let the cancellation propagate as it is.

`admissionSent` tells whether sending the start request was attempted. Even if the ready notice did not arrive, the app must not place a new call automatically. Check `endCallAcknowledged` and, for voice calls, `mediaDrainIncomplete` separately. If an exception happens during the call and cleanup also fails, the original exception is thrown. The cleanup failure is available in `cleanupError`.

When you resend the end-call body received in `onRemoteCleanupFailed`, send it only to the same VM of the same owner. Send the bytes unchanged. The end is confirmed only when `LinkSession.sendEndCall(body, timeoutMs)` returns `EndCallResult.ACKNOWLEDGED`. `REJECTED` means HTTP 4xx, and `UNCONFIRMED` means any other response that could not be confirmed. Network failures and cancellation surface as exceptions. Do not log the body or credentials.

Apps that open the registration connection many times should use `GadgetService` or share `CommandSlots` across connections. `device.health` is built into the SDK. If you do not provide a guide, set `guide = null` and leave out `capabilities` too. Crash reports are optional.

`streamHttp` checks the order and limits of responses. When a stream's HTTP request is rejected, check the status code of `HttpStatusException` and the length-limited body. To tell whether a sent chat succeeded, use `sendAndWait`, and check `ChatResult.problem` and `partial` in the result.

## Setting up again, and your own sound player

Use `start(force = true)` only to redo setup over BLE. In the default mode, the connection to the VM is checked over the device's current network connection. To let the app configure Wi-Fi, pass `mode = ProvisioningMode.CONFIGURE_WIFI` together with `wifiSetup`. `TOKENS_ONLY` does not check the connection, so `SavedPairing.vmVerifiedAtSetup` is `false`.

Give your own `SoundPlayer` an `interruptions: Long`. Increase this value each time a call starts, sound is muted, or playback stops. In `play(mp3, limitMs, beforeStart)`, call `beforeStart()` after preparation finishes and right before playback. While muted, report `State.MUTED` as the state. The limits are 512 KiB for the MP3, 45 seconds for the download and 30 seconds for playback. If playback is interrupted before the fetch finishes, do not play the stale sound.

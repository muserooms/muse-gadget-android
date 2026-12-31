# Conformance with the official specification

[日本語](ja/conformance.md)

This document lists where this SDK matches the [official specification](protocol-spec.md) and where it differs. It covers commit `61fa0f1` of [meta/muse-gadget-sdk](https://github.com/meta/muse-gadget-sdk). It was compared against the official documents (`protocols/`) and the Linux reference client (`linux/src/musegadget/`), which connects directly over Wi-Fi. The comparison was made on 2026-12-27.

In the tables, "same" means this SDK follows the rule in the official documents or the Linux client's implementation. "Selectable" means the official behaviour is the default and an app can change it. "Different" means this SDK behaves differently from the official one.

## Summary

| Area | Status |
|---|---|
| Bluetooth setup and pairing v5 | Same |
| Token refresh and the Muse API | Same |
| VM selection and VM wake | Same. Whether to wake is selectable |
| Control link (Noise, fragmentation, registration) | Same |
| Commands | Same. Failure replies have the Linux client's shape |
| Reconnect (`GadgetService`) | Same. Handling of offline time and suspended VMs is selectable |
| Crash reports | Same contents. Not sent by default |
| Deleting the owner's data | Same (the app names the files to delete) |
| Voice and video calls | Same |
| Wake word | Same (the app decides whether to use it) |
| In the official SDK but not here | No `system.run` or `file.*` |

## Same

### Setup

The following match the official SDK.

- Bluetooth fragmentation (the `0xFE` header, fragment size, reassembly rules)
- The pairing v5 procedure, transcript, keys, encryption, timeouts and command handling
- Advertising contents (flags, the setup service UUID, manufacturer data `FF FF <flags>`). The name goes in the scan response.
- The reasons (`reason`) sent with `wifi_failed`
- The `device_info` fields, node id rules, the server allow list, and validation of `preferred_vm_id`
- Checking with `fetch_vms` before saving, and the `sdk_token` sent in `pairing_confirmed`

### Tokens and the API

Token refresh requests are sent the same way as the official client. The SDK also decides the same way whether a request may have reached the server. It treats a request as "not received" only when it never reached the API, or when the response was 3xx, 4xx or 503. Recording before sending, treating 401 as token revocation, and handling `.pairing.held` are also the same.

Redirects are followed only within the same host. Checks for unsafe root certificates are also the same: connections through the two distrusted roots are refused, and connections through the two retired roots only log a warning.

### Control link

- Noise uses `Noise_XX_25519_AESGCM_SHA256`, with an empty prologue and an empty third message. Nonce construction and the fragmentation limit also match.
- GADGET=6, length-prefixed control messages, keepalive, the 256 KiB per-message limit, and the 20-second ping and handshake also match.
- A text frame received while encryption is being set up is a failure. After setup it is ignored. Received messages are limited to 128 KiB.
- `device_family:"gadget"`, validation of `model_id` and `model_name`, and the 4096-byte guide limit also match.
- Commands that arrive before the registration reply are still run. On an unpair notice (`link.unpaired`, `node.unpaired`), the SDK removes the pairing at once and closes the session.

### Commands

- Name rules (up to 64 characters, reserved prefixes), the default timeout of 30 seconds and the maximum of 600 seconds match. The `timeout_ms` sent at registration is the timeout plus 5 seconds.
- At most 4 commands run at the same time. `device.guide` is answered at once, outside that limit. Calls without an `id` get no reply. Exception details are not sent to Muse.
- Arguments are type-checked, and only declared arguments reach the handler. Results are limited to 96 KiB.
- A failed command replies with `{"ok":false,"error":"<string>"}`, the same shape as the Linux client. `error` holds the `CommandFailure` message or a fixed text such as `"command failed"`. The result code is not sent to Muse; it goes only to the app's `onCommandEvent`. If the app passes a `payload` to `CommandFailure`, the reply also contains `payload`.
- Commands whose name is over 48 bytes or whose description is over 300 bytes are still registered, as in the Linux client. They do not meet the Skills rules, though. `Command.followsSkillRules` tells whether a command meets them.
- `device.skills` is answered with `{"v":1,"skills":[...]}`, as the Skills rules require.

### Reconnect (`GadgetService`)

- If the access token was saved 3 hours ago or more, it is refreshed before looking up VMs. After a failed refresh, the service waits 5 minutes. A refresh whose response was missing or unreadable is not resent for 5 minutes, even when forced.
- If `fetch_vms` returns 401, the token is refreshed once. If the rejection continues, the service waits at least 15 seconds. The same applies when a connection ends with 401/403 or a rejected registration.
- When a connection that stayed up for 30 seconds or more after registration closes, the wait is reset and the service reconnects after 1 second. Otherwise the wait starts at 2 seconds and doubles up to 60 seconds.
- When the VM cannot be reached (502–504), the service wakes it with `POST /vm/wake`. It sends at most one wake every 30 seconds across all VMs. After 401/403/404, it waits 10 minutes.
- When there is no pairing, the service checks again every 30 seconds.

### Owner data

The previous owner's files are deleted when the pairing is removed, when Muse rejects it, when the token is revoked, or when a new pairing is made. This follows the same idea as `KEEP_FILES` in the official Linux client. In this SDK, the app passes the files to delete to `GadgetStateStore`.

### Voice and video calls

- The first two lines (`call.start` and `capability.offer`) match. Not sending the device type or `screen:true`, the readiness check, not sending microphone audio before ready, and error handling also match.
- The 24 kHz format and send pacing, and sending queued audio at 3x speed, match. Playback, barge-in, `response.cancel`, half-duplex and latency compensation also follow the official client. Latency is measured with Android's `AudioTimestamp`.
- In half duplex, the microphone opens between the sentences of a reply, as in the Linux client. With `holdMicDuringReply = true`, it stays shut until the reply is over, as in the ESP32 SDK. CI compares when a reply is over with the ESP32 SDK's own code.
- Four rules of voice calls follow the ESP32 SDK instead of the Linux client. A settlement with nothing pending closes every answered turn, so that the call can end on silence. Earlier work that reports back after a finished reply is heard. A reply that arrives faster than it plays waits instead of ending the call. A reply starts once 60 ms of it have come. In video calls Muse's voice starts once 100 ms of it have come.
- The default timeouts (45 seconds of silence, 300 seconds overall) match. The 5-second `no_speech` for calls started by the wake word, the end-call body and the receive checks also match.
- For video calls, media-endpoint and JOIN, ICE, consent freshness checks, PT and SSRC, the keyframe request rate, the 0.3-second microphone hold after playback, and the 10-second `media_lost` also match.

### Crash reports

The fields sent are `schema_version`, `kind`, `reason` (`unhandled_exception` or `unclean_exit`), `consecutive_count`, `version` (up to 31 characters), `uptime_seconds` and `fault.cause`. `fault.cause` holds the exception class name, cut to 47 printable ASCII characters. The exception message, paths and arguments are not sent.

A report is sent once, after the registration reply. It is kept until it has been sent.

## Selectable

`ServicePolicy` on `GadgetService` can change the following. The defaults are the official behaviour.

| Item | Official (default) | When changed |
|---|---|---|
| Unreachable VM | Wake the VM | Do not wake it; check again at intervals (`wakeUnreachableVm = false`) |
| `vm_state: SUSPENDED` | Not read | Do not connect to that VM (`skipSuspendedVm = true`). The official documents and clients do not have this field, but the server sends it. `vm_state: RUNNING` was seen in `fetch_vms` on 2026-12-27. `SUSPENDED` has not been seen yet |
| No network | Try to connect, fail, and wait | Wait without sending requests (`isNetworkAvailable`) |

There are also two operations the official client lacks: `retryNow()` ends a wait early, and `reconnect()` reconnects.

## Names

Class and method names are the official Linux client's names written the Kotlin way (camel case), for example `VoiceCall`, `VideoCall`, `WakeAnswer`, `Pcm48To24`, `Backoff.nextDelay`, `LinkSession.streamRequest` and `CrashReports.watchRun`. Only the following names differ from the official ones.

| Official | This SDK | Reason |
|---|---|---|
| `Service` | `GadgetService` | Easily confused with Android's `Service` |
| `Outcome` | `LinkOutcome` | The name says what the outcome is of |
| `Reply` | `ChatReply` | Same as above |
| `PairingError`, `HTTPStatusError` and other `…Error` | `PairingException`, `HttpStatusException` and other `…Exception` | Kotlin names exceptions `…Exception` |
| `WavAudio.frames()`, `WakeWordInput.frames()` | `nextFrame()` | The Python generators became calls that return one frame at a time |

## Different

| Item | Official | This SDK | Reason |
|---|---|---|---|
| Crash reports | Sent by default (an environment variable turns them off) | Not sent by default | Send only when the user chooses to |
| `platform` | `"linux"` | `"android"` | Match the OS it runs on |
| `device.skills` | Answered under the Skills rules | Answered, but not listed in `commands_v2` | Keep the registration from doubling in size |
| Wi-Fi setup mode | Assumes Wi-Fi is already connected | Also `TOKENS_ONLY` and `CONFIGURE_WIFI` | For apps that set up Wi-Fi |
| Command `timeout_ms` | In the Linux client, only `system.run` uses it | Not used (each command's own timeout is used) | There is no `system.run` |

## Not in this SDK

- There is no `system.run`, `file.read` or `file.write`, so Muse cannot operate the device's files or shell.
- The protocol for Bluetooth-only gadgets (`mgcommands.h`) is not supported.
- The official CLI, service definitions and per-device UI are not included.

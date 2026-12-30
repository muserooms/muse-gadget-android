# The Muse Gadget SDK specification (Meta official)

[日本語](ja/protocol-spec.md)

This document summarises the communication rules defined by Meta's official Muse Gadget SDK. This SDK is implemented to follow them. How far it matches the official SDK is described in [conformance.md](conformance.md).

It is based on Meta's public [meta/muse-gadget-sdk](https://github.com/meta/muse-gadget-sdk) (Apache-2.0), at commit `b09e6df` as of 2026-12-29. It focuses on the rules a gadget follows when it talks to Muse.

An Android gadget built with this SDK connects to Muse directly over Wi-Fi. It is the same kind of gadget as the Linux reference client (`linux/src/musegadget/`), so this document covers the parts that concern this kind of gadget in detail. The specification for small gadgets that connect over Bluetooth only (`protocols/mgcommands.h`) is outlined in the last chapters.

Items marked "required" are rules that the official documents mark as MUST. Items introduced with "in the Linux client" describe how the reference client implements something; other implementations are allowed.

Sources are given as paths in the official repository. `linux/…` means a file under `linux/src/musegadget/`.

---

## 1. Overview

1. Setup: the Muse app on the phone pairs with the gadget over Bluetooth (Link setup) and hands it a device token.
2. VM lookup: the gadget asks the Muse API for the VMs of its account. A VM is where Muse itself runs. The gadget picks one of the returned VMs to connect to.
3. Control link: the gadget connects to the VM over WebSocket and sets up a channel encrypted with Noise. It then registers itself with `link.register` and tells Muse which commands it can call.
4. Commands: Muse calls a command with `link.invoke`, and the gadget returns the result with `link.result`.
5. Conversation: voice calls use `/voice/realtime`, and video calls use RTC (UDP/TCP). When a call ends, the gadget must always send `/voice/end-call`.

In the Muse app, turn on "Allow community devices" (developer mode) under "Settings > Devices", and gadgets whose names start with `MuseGadget` appear. Pairing needs an SDK token (`mgst_…`) (README.md).

---

## 2. Setup (Bluetooth Link setup)

### 2.1 GATT service and fragments

The UUID of the setup service is `7fdd3d1c-38ea-46cf-8b46-314ecf5f240c` (protocols/README.md:50-57, linux/ble_server.py:54-56).

| Characteristic | UUID | Direction | Properties |
|---|---|---|---|
| RX | `4d593029-28a2-4a6e-a1f0-3c2d5e8f9b01` | Phone writes | write, write without response |
| TX | `d75dc4ca-7b2b-4e9c-8f0a-1d2e3f4a5b6c` | Gadget notifies | read, notify |

Long messages are sent in fragments. Each fragment starts with `0xFE, index, total`. A packet that does not start with `0xFE` is a complete message on its own.

The fragment size is min(MTU−3, 160) − 3. One message is at most 255 fragments and 8192 bytes. Fragments are sent 50 ms apart. The receiver only assembles fragments that arrive in index order. It restarts assembly when fragment 0 arrives or the total changes. It resets the receive state when the total is 0, a fragment is out of order, or the size limit is exceeded (linux/ble_framing.py:24-83).

Errors sent before encryption starts (`error_encryption_required`, `error_pairing_invalid_hello`, `error_pairing_unavailable`, `error_pairing_decrypt`) are sent as-is, without fragmenting (linux/ble_setup.py:48-53).

The Linux client's advertising contains the name, the service UUID and manufacturer data. The name is `MuseGadget` followed by the last 6 hex digits of a random MAC address (upper case, no hyphens). The manufacturer data has company ID 0xFFFF and flags 0x00 (linux/ble_server.py:125-135).

### 2.2 Pairing (community pairing v5)

- The constants are version 5, model `hatch_link`, suite `p256-hkdf-sha256-aes-gcm-v1`, `pairing_auth "none"` and epoch 0 (linux/pairing.py:45-59).
- The `pairing_client_hello` sent by the phone contains `version`, `pairing_auth`, `pairing_policy`, `mobile_pub` (an uncompressed P-256 point, 65 bytes) and `mobile_nonce` (16 bytes). Keys and nonces are base64url (no padding), up to 4096 characters each. If the hello does not meet these rules, the gadget returns `error_pairing_invalid_hello` (linux/pairing.py:263-291).
- The gadget replies with `pairing_ready`. It contains device_id, node_id, mac, model, firmware_version, auth, epoch and policy, plus device_pub, device_nonce, transcript_hash and session_id (linux/pairing.py:325-340).
- The transcript is 18 lines of text starting with `hatch-link-pairing-v5`. It includes `confirm_timeout_seconds`, which is 60 for `confirm_press` and 0 for `confirm_app` (linux/pairing.py:113-156).
- Keys are derived as follows. The salt is SHA-256(mobile_nonce‖device_nonce‖transcript_hash), and HKDF (info `hatch-link ble setup v1`) produces the session secret. Two keys, `mobile->device` and `device->mobile`, are derived from it. session_id is the first 16 bytes of SHA-256("hatch-link session id v1"‖hash‖ecdh) (linux/pairing.py:159-184).
- Encrypted messages (`pairing_encrypted`) use AES-GCM. The nonce is `direction,0,0,0‖counter (8 bytes, big-endian)`. The AAD is `label|sid|<direction>|counter`, where `<direction>` is `m2d` or `d2m`. If the counter is out of order, decryption fails. When decryption fails, the gadget deletes the session, sends `error_pairing_decrypt` and disconnects 0.3 seconds later (linux/pairing.py:187-193, 342-373).
- The first encrypted message must be `{"action":"pairing_client_finished"}`. How the pairing is then confirmed depends on the kind of gadget (protocols/README.md:307-342).
  - The Linux client (a Wi-Fi gadget) uses `confirm_app`. Confirmation in the app is enough, and the gadget returns `pairing_confirmed`.
  - Bluetooth gadgets must use `confirm_press`. Pairing completes when the button on the device is pressed once.
- If the gadget has an `sdk_token`, it puts it in `pairing_confirmed` (protocols/README.md:371-377).
- There are three timeouts: 60 seconds until client_finished, 120 seconds after confirmation, and 120 seconds for receiving the settings. The settings timeout is extended each time the settings are received again (linux/pairing.py:57-59).
- The gadget accepts `get_device_info` in plaintext at any time. After it has answered the hello, it ignores every plaintext command except `get_device_info`. Before the hello, a sensitive action (`wifi_scan`, `provision_v2` and others) sent in plaintext gets `error_encryption_required`. A sensitive action that arrives encrypted but before the pairing is confirmed gets `error_pairing_confirm_required`. It returns `error_unknown_action` for an unknown action and `error_invalid_command` for broken JSON (linux/ble_setup.py:185-223).

### 2.3 `device_info`

`device_info` contains the following fields (linux/ble_setup.py:225-234): `type:"device_info"`, `node_id` (`gadget-` and 6 hex digits), `version`, `device_id` (`hatch-link:<mac>`), `mac`, `model:"hatch_link"` (always this value), `pairing_protocol:5`, `pairing_auth`, `pairing_auth_epoch`, `pairing_policy`, `build_sha` and `network_ready`.

`wifi`, `mgcommands:1` and `wifi_auth` are fields for Bluetooth gadgets, so the Linux client does not send them. `wifi` is one of `"required"`/`"optional"`/`"none"`. If the field is missing, it is treated as required (protocols/README.md:60-69).

### 2.4 `provision_v2` (handing over tokens and settings)

- The required fields are `access_token`, `refresh_token` and `token_type:"device"`. The Linux client also requires `ssid` and `password` to be strings. It assumes it is already on a network, though, so it does not use these two values. If a field is missing, it returns `error_missing_credentials` (linux/ble_setup.py:273-305).
- `api_url`, `api_url_v2` and `noise_host`, which name the servers to connect to, must each be empty or one of the fixed values (`https://api.muse.ai`, `https://hatch-api.meta.ai`, `hatch.metaaivm.com`). If any value differs, the gadget applies nothing and returns `error_invalid_host`. Only `api_url_v2` is used as the API root, and the default is api.muse.ai (linux/server_hosts.py:34-58).
- `preferred_vm_id` is 1–64 printable ASCII characters (no spaces). A value that does not meet this is ignored without any notice (linux/ble_setup.py:88-104).
- The gadget reports its progress as states: first `wifi_connecting`, then `wifi_failed` or `wifi_connected`, and `auth_ok` once verification succeeds. After `wifi_failed`, the setup can be retried in the same session. If verification fails, the gadget sends `auth_failed` or `error_storage` and disconnects 0.5 seconds later (linux/ble_setup.py:320-345).
- The Linux client calls `fetch_vms` before saving what it received. If no VM comes back, it reports `auth_failed` (linux/pair.py:105-111).
- `wifi_failed` can carry a reason (`reason`): `not_found`, `wrong_password`, `unsupported_security`, `no_ip`, `timeout` or `muse_unreachable`. Without a reason, it is treated as a plain failure (protocols/README.md:132-148).
- The Linux client saves the tokens, `token_type`, username, each URL, noise_host, `access_token_saved_at`, `sdk_token_hint`, `node_id` and `preferred_vm_id`. `sdk_token_hint` is the first 12 characters and is never logged. `node_id` is saved in the same write (linux/pair.py:113-132).

### 2.5 Re-pairing and unpairing

The Linux client accepts setup only when there is no pairing, when the pairing has been removed, or when the saved pairing cannot be read. Otherwise, setup needs `pair --force` (linux/pair.py:163-170). Before a new pairing, it deletes the previous owner's files (linux/config.py:453-458).

There are three triggers for unpairing: a local action, `link.unpaired`/`node.unpaired` received on the link, and the token being revoked. On unpairing, everything in the state folder is deleted except the items chosen to keep. The kept items are the identity, the SDK token, the run records and the locks; files added later are deleted too. The removed pairing is marked so that it is not used again after a restart (linux/config.py:44-53, 569-588).

The gadget never rewrites a saved node id. A pairing with no recorded id is not used; the gadget pairs again instead. When the saved pairing cannot be read, the gadget sends no tokens until it can be read (protocols/README.md:239-273).

---

## 3. Tokens

Tokens are refreshed with `POST {root}/device_token/refresh`. The header is `Authorization: Bearer hatch_refresh:<refresh token>` and the body is `{"device_id": <node_id>, "sdk_token"?}`. The response may be wrapped in `payload`. The access token is not sent with this request (linux/muse_api.py:329-402).

An access token lives about 4 hours, and the gadget refreshes it after 3 hours. When `fetch_vms` returns 401, it refreshes immediately. If a refresh fails, it waits 300 seconds (linux/service.py:78-83, 420-457).

A refresh request that may have reached the server is not resent. This is because the server issues a new token each time it accepts a refresh, and accepts only the one previous token. A request is known not to have arrived when it never reached the API, or when the response is 3xx, 4xx or 503. If the response was cut off or unreadable, the refresh is not resent for 300 seconds, even when it is urgent (linux/muse_api.py:353-361).

Before sending a refresh request, the gadget records a hash of the refresh token. When it receives new tokens, it saves them together before using them (linux/service.py:162-216).

If a refresh returns 401, the pairing has been revoked, and the gadget deletes the pairing. If the previous refresh was cut off midway, however, it keeps only the node id in `.pairing.held` (linux/service.py:885-897).

---

## 4. Muse API

- `GET {root}/fetch_vms` carries the Bearer token, `X-API-Version: 1.0.0` and a User-Agent. The timeout is 15 seconds. From `vm_list[]` in the response, it reads `vm_ws_url` (or `vm_url`), `vm_auth_token`, `vm_name`, `vm_id` and `default`. If the body contains `error_title` or `backend_error_code`, the call has failed. Fields that describe the VM's state, such as whether it is sleeping, are not read (linux/muse_api.py:202-253).
- The body of `POST {root}/vm/wake` is `{"vm_id"}`, and the timeout is 10 seconds (linux/muse_api.py:299-326).
- Redirects are followed only when the scheme, host and port stay the same. GET follows any redirect; POST follows only 307/308. At most 5 redirects are followed, and `Proxy-Authorization` is removed when following them (linux/muse_api.py:99-149).
- TLS uses the certificates the OS trusts. The Linux client refuses to start if the OS trusts either of two root certificates whose intermediates had their private keys leaked (emSign ECC G3, Comodo AAA). For two retired root certificates, it only prints a warning (linux/tls.py:33-55).

---

## 5. Choosing the VM to connect to

The gadget checks the following in order and uses the first VM that matches (protocols/README.md:170-191).

1. The VM the device key is bound to
2. The VM chosen with `device.set_vm`
3. The VM named by `preferred_vm_id` (if it is in the `fetch_vms` list)
4. The VM with `default: true`, or else the first VM in the list

For a Wi-Fi gadget with neither a device key nor `device.set_vm`, only 3 and 4 apply. The session id is `vm_id`; if there is no `vm_id`, the first part of the host name of vm_url is used. The VM name is never used as the id (linux/service.py:117-135).

---

## 6. Control link

### 6.1 Connecting

The endpoint is `wss://<noise_host>/v1/noise?vm_id=<vm_id>`, sometimes with `&app_id=` added. `Authorization` carries the per-VM Bearer token from `fetch_vms`. The default noise host is `hatch.metaaivm.com` (linux/AGENTS.md:274-279).

HTTP responses while connecting are handled as follows (linux/AGENTS.md:280-302).

| Response | Handling |
|---|---|
| 401/403 | Do not retry with the same Bearer; fetch the VM information again. |
| 502/503/504 | The VM cannot be reached (it is sleeping). Send `POST /vm/wake`, at most once every 30 seconds across all VMs. |

The per-VM wait is 10 minutes after 401/403/404, and 30 seconds to 1 hour after 429 or a 503 with Retry-After. Up to 25% jitter is added to the wait.

The Noise pattern is `Noise_XX_25519_AESGCM_SHA256`. The prologue is empty, and a new static key is created for every connection. The third message is empty, because the Bearer token has already authenticated the gadget. The AES-GCM nonce is 4 zero bytes followed by a 64-bit counter (linux/noise/noise_xx.py).

The following values are the Linux client's own choices. The handshake timeout is 20 seconds. WebSocket pings are sent every 20 seconds and time out after 20 seconds. Received messages are limited to 128 KiB, and text frames are ignored.

### 6.2 Frames and services

- One ciphertext maps to one `NoiseTransportFrame` (protobuf). A fragment is at most 65489 bytes, and a message is at most 256 fragments. Up to 16 messages can be in assembly at once, each up to 16 MiB, and a message still incomplete after 60 seconds is discarded (linux/noise/framing.py:38-42).
- The service numbers are DAEMON=0 and GADGET=6.
- For control, the gadget keeps `POST /api/gadget/control` open on the GADGET service. `/chat/stream`, `/voice/end-call` and similar use the DAEMON service.
- A control message is a 4-byte little-endian length followed by JSON. A zero-length message is a keepalive and is skipped. Received messages are limited to 4 MiB; anything larger is treated as a channel error. Broken JSON is dropped.
- The VM accepts messages of up to 256 KB each. `link.register` must also fit in this size (linux/AGENTS.md:351-352).

---

## 7. `link.register` and the device guide

### 7.1 Registration

The registration request is `{"type":"req","id":<uuid4>,"method":"link.register","params":{…}}`. params contains `node_id`, `display_name`, `platform`, `version`, `device_family`, `model_id`, `metadata.model_name`, `is_wakeup_supported:false` and `commands_v2` (linux/link_client.py:129-147).

protocols/DEVICE.md sets these rules for the values:

- `device_family` must be `"gadget"`.
- `model_id` matches `[a-z0-9-]{1,64}`. It identifies the model, so it does not change later. Values starting with `muse-` or `esp-link` are not allowed.
- `model_name` is 1–128 printable ASCII characters, excluding `"` and `\`.
- The client must reject values that break these rules.

The registration response is a message with the same `id` as the request and no `method`. If it has `error` or `ok:false`, the registration was rejected. The gadget registers again after every reconnect.

### 7.2 Defining commands (`commands_v2`)

- Each command is defined under its name as `{description, required:{name:{type, description}}, optional:{…}, timeout_ms?}`. type is one of string, integer, number, boolean, object or array.
- Under the Skills rules (protocols/README.md:434-482), a command name is lower-case `<domain>.<action>`, up to 48 bytes, and a description is up to 300 bytes. `timeout_ms` defaults to 10000. Muse reads the descriptions, so write what the command does, the value ranges and the return value.
- Under the Linux client's rules, names starting with `system.`, `file.`, `device.` or `link.` are reserved. The timeout defaults to 30 seconds, with a maximum of 600 seconds.
- There is no way to mark a command as privileged, so register only safe commands.

### 7.3 The device guide (`device.guide`)

`device.guide` is registered in `commands_v2` as an ordinary command with no arguments. It returns `{"format":"markdown","guide":…}`. `capabilities` may be added (DEVICE.md:91-130).

The guide is at most 4096 bytes of UTF-8. It must not contain anything that overrides the user's or Muse's judgement, grants permissions, or reveals secrets (DEVICE.md:146-152).

The guide describes what the device is, what it shows, how to operate it, how to recover when something goes wrong, its limits and its purpose. It does not cover setup or pairing. Rules that concern a single command go in that command's description; rules that span several commands go in the guide.

Guides included in the official repository have stricter conditions (2048 bytes, generic content). For your own gadget's guide, only the 4096-byte limit applies.

---

## 8. Calling commands

Muse calls a command with `{"method":"link.invoke","id","command","params","timeout_ms"?}`. The gadget returns the result with `{"method":"link.result","id", …result}`.

The official sources use two result shapes:

- The Linux client returns `{"ok":true,"payload":{…}}` or `{"ok":false,"error":"<string>"}` (linux/AGENTS.md:544-547).
- The Skills rules return errors as `error:{code, message}`, where code is one of `unknown_skill`, `invalid_params`, `busy`, `unsupported`, `failed` or `timeout` (protocols/README.md:465-469).

The Linux client runs up to 4 commands at once. `device.guide` is handled outside this limit and answered immediately. Calls without an `id` get no reply. If a command throws, the client returns only `"command failed"` and logs only the exception type.

The Linux client's built-in commands are `system.run`, `file.read`, `file.write` and `device.health`. Standard output and standard error are each truncated at 96 KB.

Under the Skills rules, a Wi-Fi gadget answers `device.skills` with `{"v":1,"skills":[…],"manifest":…}`. The Linux client does not implement this command.

---

## 9. Unpairing and chat (on the link)

When `{"event":"link.unpaired"}` or `node.unpaired` arrives, the gadget has been removed from Muse. The gadget removes its pairing immediately and closes the session.

Chat messages are sent with `POST /chat/stream`. The body contains `message`, `device_id` (the node id) and `output_modality`, and may also contain `session_id`. The response contains only a `message_id` confirming receipt.

---

## 10. Reconnecting and waking the VM (Linux client)

- The reconnect wait starts at 2 seconds and doubles each time, up to 60 seconds. After a registration is rejected for an authentication error or 403, and after a refreshed token is rejected too, the client waits at least 15 seconds.
- When a session that lasted 30 seconds or more after registration closes, the wait goes back to its initial value and the client reconnects after 1 second.
- When there is no pairing, the client checks every 30 seconds.
- When the VM cannot be reached (502/503/504), the client wakes it with `/vm/wake`.

---

## 11. Error reports (`link.error_report`)

A report has the form `{"method":"link.error_report","report":{schema_version:1, kind:"crash", reason, consecutive_count(1 or more), version?(1–31 characters), build_sha?, uptime_seconds?, fault?{address?, return_address?, cause?(1–47 characters), detail?(1–95 characters)}}}`. It has no `id` and gets no response. The whole report must be smaller than 512 bytes (ERROR_REPORT.md:29-54). The Linux client's reason is `unhandled_exception` or `unclean_exit`.

To protect privacy, a report must not contain log contents, exception messages, paths, URLs, arguments or output, network data, or identifiers (required). cause and detail use only strings from the program's own source code (ERROR_REPORT.md:70-82).

A report is sent once per crash, after the registration response. The gadget keeps it until it can be sent, and replaces it when a newer report is made. Muse accepts at most 1 report per device per minute. If any field breaks the rules, the whole report is discarded.

In the Linux client, `MUSEGADGET_ERROR_REPORT=0` turns sending off.

---

## 12. Voice calls

### 12.1 Starting a call

The Linux client opens a Noise channel for audio for each call. This channel does not register (`register_device=False`). app_id is `hatch-web`. The timeouts are 15 seconds for the VM lookup, 35 seconds for channel setup and 35 seconds for call setup.

A call starts with `POST /voice/realtime?call_id=<uuid4>`. `Content-Type` is `application/x-ndjson; charset=utf-8`.

The first line of the body is `{"type":"hatch.voice.call.start","call_id","device_id","call_media_type":"audio","proactive_greeting_enabled":false}`. `proactive_greeting_enabled` may be `true` (the ESP32 SDK takes it as a parameter of the call admission); Muse then speaks first. `thread_id` may be added.

- Do not declare a device type (required). Declaring one such as `mcu-wearable` drops the start of what the user says.
- Do not send `screen:true` (required). A gadget with a screen leaves this field out. A gadget without a screen sends `screen:false` (DEVICE.md:82).

The second line is `{"type":"hatch.voice.capability.offer","end_call_stop":1}`. Do not add other capabilities or invent events that are not in the specification.

The call is ready when the HTTP request succeeds and `hatch.voice.session` arrives. That message must have a matching `call_id` and a non-empty `session_id`. If you sent a `thread_id`, the returned value must match it too. Do not send microphone audio until the call is ready (required).

An `error` that arrives before the call is ready, and an error with `code:"session_dead"`, are fatal. Other errors are informational: they are only counted, and their bodies are not logged.

### 12.2 Audio format

- Outgoing audio is PCM16LE, mono, 24 kHz. A frame is 1–960 samples (40 ms). Audio is sent with `input_audio_buffer.append`, carrying base64 `audio` and `send_timestamp_ms`.
- The gadget does not send speech boundaries; the server decides where speech breaks. After the audio ends, the gadget keeps sending silence every 40 ms.
- Incoming audio is `continuous_audio_video.delta` (`audio/pcm`, 24000 Hz, mono). The older `response.output_audio.delta`/`response.audio.delta` also arrive. Each item is at most 4 seconds. Audio waiting to play and responses not yet final are each capped at 5 seconds.
- Audio is sent at real-time speed. Audio buffered during wake word detection is sent at 3x speed.

### 12.3 Events

- Receiving `response.created/done/completed` or `response.output_audio_transcript.delta/done` does not end the call.
- On `hatch.voice.switch_input_hold {held}`, stop sending audio.
- Track conversation turns with `hatch.voice.turn_started`/`turn_settled`. Use `async_handoffs_pending` to show a "thinking" state.
- An interruption happens on `input_audio_buffer.speech_started` or on a user action on the gadget. Either way, the gadget stops playback and drops the old response. When the gadget interrupts, it sends `response.cancel {response_id}`. If sending has not finished after 1 second, it gives up on the cancel.
- `hatch.voice.input_suppressed` means the current speech was suppressed.
- The Linux client does not use the transcript of the user's speech (`conversation.item.input_audio_transcription.completed`). The ESP32 firmware reads it.
- There is no special handling for quiet speech. Audio counts as voice when its level (RMS) is at least max(300, `mic_threshold`).

### 12.4 Half duplex and latency compensation

The Linux client runs half duplex by default. Full duplex can be selected.

While audio is playing, microphone audio is not sent. Here, "playing" means sound at RMS 300 or above is still being output. After playback ends, sending stays stopped for the output latency plus 0.2 seconds plus the input latency. Each latency is the value reported by the audio device, capped at 2 seconds. Microphone audio captured while sending is stopped is discarded, not sent later.

### 12.5 Timeouts (values chosen by the client)

- The silence timeout is 45 seconds. It pauses while a turn is in progress and is extended when audible sound plays. The timeout for the whole call is 300 seconds.
- A voice call started by the wake word ends with `no_speech` if there is no voice for 5 seconds after the pre-roll.
- The Linux client has no countdown before disconnecting.
- When Muse ends the call (`session_control` in `conversation.item.added`, `name:"stop"`), or when the gadget finishes sending, the remaining audio is played before the call ends. Playback lasts up to 5.2 seconds plus the output latency.

### 12.6 Ending a call

However the call ends, the gadget sends `POST /voice/end-call` (required). The body is `call_id`, `call_started_at`, `call_ended_at` and the accepted `thread_id`. Times are ISO format with milliseconds, and the end time must be after the start time.

If the response is HTTP 2xx and both `ok` and `result.ok` in its body are true, the server is considered to have received it. Cleanup takes at most 10 seconds.

When receipt cannot be confirmed:

- The Linux client treats it as a cleanup failure and does not go back to listening for the wake word.
- The ESP32 firmware keeps one unconfirmed end-call request. After reconnecting, it resends the same body before starting a new call (up to 10 seconds). It resends at most 3 times in 10 minutes, and never after a 4xx. If receipt still cannot be confirmed, it disconnects.

---

## 13. Wake word

The wake word is off by default and is turned on only when the user chooses it. The official SDK labels the model "experimental".

Detection runs at 16 kHz (converted from 24 kHz). Sensitivity has three levels, low/normal/high = 0/1/2.

The gadget also sends Muse the preceding 1 second of audio (24 kHz) that contains the wake word, as the pre-roll. Up to 91 seconds can be buffered while the call is being set up; if the buffer overflows, the call fails.

Detection stops during a call, and the detector is reset before going back to listening. There is no wait or sound effect.

---

## 14. Video calls

- To set up, first call `GET /voice/calls/media-endpoint` to get `host`, `port` and `vip_type`. Then send `POST /voice/calls/join`. The body is `payload_b64`, `call_id`, `call_media_type:"video"`, `device_id`, `proactive_greeting_enabled:false` and `enable_media_to_cosmos`, and may also contain `thread_id`. Again, do not declare a device type.
- The JOIN payload is Thrift Compact. The client creates the ICE ufrag and password and the SRTP key (AES_CM_128_HMAC_SHA1_80, 30 bytes). DTLS is not used.
- The connection uses ICE-lite. The client tries UDP and TCP (RFC 4571) at the same time, to the announced address and to the address from DNS, and uses the first path that answers. Connectivity checks are sent every 0.2 seconds. Consent freshness checks (RFC 7675) are sent every 4 seconds, and the connection is treated as lost if none is answered for 30 seconds. A TCP connection attempt is limited to 5 seconds.
- Audio is Opus (PT 111, 48 kHz, 20 ms, VOIP, 32 kbit/s) and video is H.264 (PT 127). Keyframe requests are limited to once per second. The call does not end when video stops.
- In half duplex, silence is sent instead of microphone audio until 0.3 seconds plus the input latency have passed since playback ended.
- If nothing arrives for 10 seconds, the call ends with `media_lost`. The timeouts are 300 seconds for the whole call and 45 seconds of silence. However the call ends, end-call is sent.

---

## 15. Gadgets that connect over Bluetooth only (outline)

Small gadgets built on ESP32, Zephyr or Beken talk to the Muse app on the phone over a custom Bluetooth protocol (`protocols/mgcommands.h`). This SDK does not handle this protocol. The specification covers:

- GATT services (Control and Data), and the standard battery, device information and Nordic UART services
- Push-to-talk, audio format and playback, sending video, UI and still images (UI.md, VIDEO.md), and touch input notifications
- Token proof, recovery mode, device sessions (a gadget's own VM session through the phone), clock, vibration, link types, offline clips and legacy skills
- Pixel avatars (PIXEL_AVATAR.md) and mirroring (MIRROR.md)
- Setup is always confirmed by pressing the button on the device once. Bit 1 of the advertising flags marks a Bluetooth gadget.

---

## 16. The official Amazon Echo skill

`skills/gadget-amazon-echo/SKILL.md` is a skill for controlling Alexa-enabled Echo speakers from a Linux Home Link. It uses the unofficial `alexa-remote-control`. It covers announcements, volume, music, routines and smart home control.

The skill's rules have it pick devices by their row in a list and take a lock for each action. It asks for confirmation before switching, routines and Bluetooth actions. It never makes purchases or uses Drop In.

This skill is unrelated to running a gadget on Android, so it does not concern this SDK.

# muse-gadget-android

[![CI](https://img.shields.io/github/actions/workflow/status/muserooms/muse-gadget-android/ci.yml?branch=main&label=CI&logo=githubactions&logoColor=white)](https://github.com/muserooms/muse-gadget-android/actions/workflows/ci.yml)
[![Coverage](https://img.shields.io/codecov/c/github/muserooms/muse-gadget-android?branch=main&label=coverage&logo=codecov&logoColor=white)](https://codecov.io/gh/muserooms/muse-gadget-android)

[日本語](docs/ja/README.md)

A Kotlin library for building Android gadgets that connect to a Muse VM over Wi-Fi. It implements the protocol of Meta's [Muse Gadget SDK](https://github.com/meta/muse-gadget-sdk), following its Linux reference client. It targets Android 11 (API 30) and later. The app provides the UI and device control.

This repository is a fork of [nuitsjp/muse-gadget-android](https://github.com/nuitsjp/muse-gadget-android), built from its v0.3.0 candidate, with fixes that bring it closer to the official specification and a few additions. See [docs/fork-changes.md](docs/fork-changes.md) for the full list.

| Module | What it does | Depends on |
|---|---|---|
| `core` | BLE pairing v5, Device API, Noise XX, the control link, commands, chat, TTS, crash reports | no native code |
| `media-rtc` | Realtime voice, H.264 video, two-way Opus calls, avatar sync, `sound.play` | the same version of `core` |
| `wakeword` | "Hey Muse" detection, 24 kHz to 16 kHz resampling, pre-roll | nothing |

`wakeword` ships JNI libraries for `armeabi-v7a` and `arm64-v8a` (Meta's "Hey Muse" model). `media-rtc` has no native code: Opus and H.264 use Android's own codecs (MediaCodec).

## Install

Get the modules from [JitPack](https://jitpack.io/#muserooms/muse-gadget-android), all at the same version (a tag of this repository, such as `v0.9.0`).

```kotlin
// settings.gradle.kts, in dependencyResolutionManagement
repositories {
    google()
    mavenCentral()
    maven("https://jitpack.io") {
        content { includeGroup("com.github.muserooms.muse-gadget-android") }
    }
}
```

```kotlin
// app/build.gradle.kts
dependencies {
    val version = "v0.9.0"
    implementation("com.github.muserooms.muse-gadget-android:media-rtc:$version")
    implementation("com.github.muserooms.muse-gadget-android:wakeword:$version")
}
```

For text only, depend on `com.github.muserooms.muse-gadget-android:core:$version`. To work against a local checkout, substitute the same coordinates with `includeBuild`.

## Quick start

Pair once over BLE with the Muse phone app, then keep the gadget connected with `GadgetService`, which follows the Linux client's `service.py`: token refresh, VM lookup, the control link and reconnects.

```kotlin
val store = GadgetStateStore(
    File(context.noBackupFilesDir, "muse"),
    // Files that belong to the paired owner; deleted whenever the pairing goes.
    ownerData = listOf(File(context.filesDir, "scenes")),
    // Keeps the SDK token and the pairing's tokens encrypted on disk.
    sealer = AndroidKeystoreSealer(),
)

// Staying connected.
val device = DeviceDescription(nodeId = "", displayName = "Desk", version = "1.0",
    guide = "A desk display. Use desk.show to put a short text on it.")
val service = GadgetService(
    store, device,
    commands = { owner ->
        listOf(Command("desk.show", "Show a short text on the desk display.",
            required = mapOf("text" to Parameter(JsonType.STRING, "Text, up to 80 characters."))) { args ->
            show(args.getString("text"))
            JSONObject()
        })
    },
    onEvent = { event -> Log.i("Muse", event.toString()) },
)
scope.launch { service.run() }   // service.stop() when done

// Pairing: one AndroidBlePairingServer per pairing window.
store.saveSdkToken(sdkToken)
val pairing = AndroidBlePairingServer(
    context, store,
    onStatusUpdate = { status -> Log.i("Muse", status) },
    onPairedSuccess = { service.retryNow() },
    onClosed = { reason -> Log.i("Muse", "pairing window closed: $reason") },
)
pairing.start()   // pairing.stop() when the window should close
```

`ServicePolicy` lets an app depart from the official behaviour where it has a reason to: leave a sleeping VM alone instead of waking it, skip VMs listed as suspended, or wait while there is no network. `retryNow()` cuts a wait short (for example when Wi-Fi returns).

Voice calls use `VoiceCall` with `AndroidMic24kCapture` and `AndroidPcm24kTrack`, which measure the device's input and output latency for half-duplex gating. Video calls use `VideoCall` with `AndroidH264SurfaceDecoder`.

Class and method names follow the Linux client (`VoiceCall`, `VideoCall`, `WakeAnswer` and so on). The names that still differ are listed in [docs/conformance.md](docs/conformance.md#names).

## Documentation

The detailed documents are in [docs/](docs/). Each one has a Japanese version under [docs/ja/](docs/ja/README.md).

| Document | Contents |
|---|---|
| [CHANGELOG.md](CHANGELOG.md) | Changes in each version (English) |
| [docs/guide.md](docs/guide.md) | How to use the library: pairing, storage, the control link, commands, `GadgetService`, chat, calls, wake word |
| [docs/protocol-spec.md](docs/protocol-spec.md) | The official protocol, summarised from meta/muse-gadget-sdk |
| [docs/conformance.md](docs/conformance.md) | Where this library matches the official specification, where it differs, and why |
| [docs/fork-changes.md](docs/fork-changes.md) | Changes from nuitsjp/muse-gadget-android, the renames in v0.4.0, and how to take in a new upstream release |
| [docs/migration.md](docs/migration.md) | API changes since v0.1.0, with call examples |
| [docs/muse-protocol-scope.md](docs/muse-protocol-scope.md) | Tracking the upstream SDK, interoperability tests against the official Python, rebuilding the native libraries |

## Build and test

Use JDK 17, Android SDK 35 and Build Tools 36.0.0.

```sh
./gradlew test lint assembleRelease
```

The AARs are written to each module's `build/outputs/aar/`.

## Policies built in

- Crash reports are off unless the app turns them on, and carry only the reason, count, version, uptime and exception class name.
- The library never runs shell commands or touches files on Muse's behalf: there is no `system.run` or `file.*`.
- Secrets are stored in the folder the app gives, encrypted when it passes a sealer ([guide](docs/guide.md)). Keep the folder out of backups and logs.

## License

[MIT](LICENSE). This repository also contains:

- Code adapted from [nuitsjp/muse-gadget-android](https://github.com/nuitsjp/muse-gadget-android) and [nuitsjp/echo-muse](https://github.com/nuitsjp/echo-muse) (MIT).
- Code adapted from Meta's [Muse Gadget SDK](https://github.com/meta/muse-gadget-sdk), and copies of three of its test vectors (Apache-2.0).
- The prebuilt `libmuse_wakeword.so`, which contains Meta's wake-word runner and its `hey_muse.pte` model, ExecuTorch (BSD-3-Clause), FlatBuffers, ESP-NN and ESPHome micro speech features (Apache-2.0), Kiss FFT (BSD-3-Clause), and the LLVM C++ runtime.
- The Gradle Wrapper (Apache-2.0).

Muse, its name, "Hey Muse", the wake-word model, and Muse's voice and icon belong to Meta. This SDK is not made or endorsed by Meta.

Details and full license texts are in [docs/third-party-notices.md](docs/third-party-notices.md).

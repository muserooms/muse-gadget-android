# muse-gadget-android

[English](../../README.md)

Android の端末を、Wi-Fi で Muse の VM につながるガジェットにするための Kotlin のライブラリです。Meta の [Muse Gadget SDK](https://github.com/meta/muse-gadget-sdk) のプロトコルを、公式の Linux の参照クライアントに合わせて実装しています。Android 11（API 30）以降で動きます。画面と端末の操作はアプリが受け持ちます。

この repo は [nuitsjp/muse-gadget-android](https://github.com/nuitsjp/muse-gadget-android) の fork です。本家の v0.3.0 候補から作り、公式の仕様に近づける直しと、いくつかの機能を足しています。違いの一覧は [fork-changes.md](fork-changes.md) にあります。

| モジュール | できること | 依存 |
|---|---|---|
| `core` | BLE のペアリング v5、Device API、Noise XX、制御用の接続、コマンド、チャット、読み上げ、障害報告 | ネイティブのコードなし |
| `media-rtc` | 音声通話、H.264 の映像、Opus の双方向の通話、アバターの同期、`sound.play` | 同じバージョンの `core` |
| `wakeword` | 「Hey Muse」の検出、24 kHz から 16 kHz への変換、直前の音声の保持 | なし |

`wakeword` には、`armeabi-v7a` と `arm64-v8a` の JNI のライブラリ（Meta の「Hey Muse」のモデル）が入っています。`media-rtc` にはネイティブのコードがありません。Opus と H.264 は、Android の機能（MediaCodec）を使います。

## 導入

[JitPack](https://jitpack.io/#ttsuru/muse-gadget-android) から、使うモジュールをすべて同じバージョンで取得します。バージョンはこの repo のタグ（`v0.4.0` など）です。

```kotlin
// settings.gradle.kts の dependencyResolutionManagement の中
repositories {
    google()
    mavenCentral()
    maven("https://jitpack.io") {
        content { includeGroup("com.github.ttsuru.muse-gadget-android") }
    }
}
```

```kotlin
// app/build.gradle.kts
dependencies {
    val version = "v0.4.0"
    implementation("com.github.ttsuru.muse-gadget-android:media-rtc:$version")
    implementation("com.github.ttsuru.muse-gadget-android:wakeword:$version")
}
```

文字のやりとりだけなら `core` だけで足ります。手元の checkout を使うときは、`includeBuild` で同じ座標を置き換えます。

## 使い始め

Muse のスマホのアプリと一度 BLE でペアリングし、そのあとは `GadgetService` でつながったままにします。`GadgetService` は、公式の Linux クライアントの `service.py` と同じ流れで、トークンの更新、VM の選択、制御用の接続、つなぎ直しを受け持ちます。コードの例は [英語の README](../../README.md#quick-start) と [guide.md](guide.md) にあります。

- 公式と違う動きが必要なときは `ServicePolicy` で選べます（眠った VM を起こさない、休止中の VM を飛ばす、ネットワークがない間は待つ）。
- `retryNow()` で待ちを打ち切れます（Wi-Fi が戻ったときなど）。
- クラスとメソッドの名前は、公式の Linux クライアントに合わせています（`VoiceCall`、`VideoCall`、`WakeAnswer` など）。違う名前のままのものは [conformance.md](conformance.md#名前) にあります。

## 文書

| 文書 | 中身 |
|---|---|
| [CHANGELOG.md](../../CHANGELOG.md) | バージョンごとの変更（英語） |
| [guide.md](guide.md) | 使い方：ペアリング、保存、制御用の接続、コマンド、`GadgetService`、チャット、通話、ウェイクワード |
| [protocol-spec.md](protocol-spec.md) | 公式のプロトコルのまとめ（meta/muse-gadget-sdk から） |
| [conformance.md](conformance.md) | 公式の仕様と同じところ、違うところ、その理由 |
| [fork-changes.md](fork-changes.md) | 本家からの変更、v0.4.0 の名前の変更、本家の新しいバージョンの取り込み方 |
| [migration.md](migration.md) | v0.1.0 からの API の変更と、呼び出しの例 |
| [muse-protocol-scope.md](muse-protocol-scope.md) | 公式の SDK への追随、公式の Python との相互運用の試験、ネイティブのライブラリの作り直し |

## ビルドと試験

JDK 17、Android SDK 35、Build Tools 36.0.0 を使います。

```sh
./gradlew test lint assembleRelease
```

AAR は各モジュールの `build/outputs/aar/` にできます。

## 組み込みの決まり

- 障害報告は、アプリが有効にしない限り送りません。送るのは理由、回数、バージョン、稼働時間、例外のクラス名だけです。
- Muse の代わりにシェルのコマンドを動かしたり、ファイルを触ったりはしません（`system.run` や `file.*` はありません）。
- ペアリングの情報は、アプリが渡したフォルダにそのままのファイルで保存します。バックアップやログに入れないでください。

## ライセンス

[MIT](../../LICENSE)。この repo には、ほかに次のものが入っています。

- [nuitsjp/muse-gadget-android](https://github.com/nuitsjp/muse-gadget-android) と [nuitsjp/echo-muse](https://github.com/nuitsjp/echo-muse) のコードを元にしたコード（MIT）
- Meta の [Muse Gadget SDK](https://github.com/meta/muse-gadget-sdk) のコードを元にしたコードと、試験のデータ 3 つの写し（Apache-2.0）
- ビルド済みの `libmuse_wakeword.so`。Meta のウェイクワードの処理と `hey_muse.pte` のモデル、ExecuTorch（BSD-3-Clause）、FlatBuffers・ESP-NN・ESPHome の micro speech features（Apache-2.0）、Kiss FFT（BSD-3-Clause）、LLVM の C++ ランタイムが入っています
- Gradle Wrapper（Apache-2.0）

Muse と、その名前、「Hey Muse」、ウェイクワードのモデル、Muse の声とアイコンは Meta のものです。この SDK は Meta が作ったものではなく、Meta が認めたものでもありません。

くわしい内容とライセンスの文は [docs/third-party-notices.md](../third-party-notices.md)（英語）にあります。

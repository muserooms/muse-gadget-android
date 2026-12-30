# muse-gadget-android

[![CI](https://img.shields.io/github/actions/workflow/status/muserooms/muse-gadget-android/ci.yml?branch=main&label=CI&logo=githubactions&logoColor=white)](https://github.com/muserooms/muse-gadget-android/actions/workflows/ci.yml)
[![Coverage](https://img.shields.io/codecov/c/github/muserooms/muse-gadget-android?branch=main&label=coverage&logo=codecov&logoColor=white)](https://codecov.io/gh/muserooms/muse-gadget-android)

[English](../../README.md)

muse-gadget-androidは、Android端末をMuseのガジェットにするためのKotlinライブラリです。ガジェットは、Wi-Fi経由でMuseのVMに接続します。このライブラリは、Metaの[Muse Gadget SDK](https://github.com/meta/muse-gadget-sdk)のプロトコルを、公式のLinux参照クライアントに合わせて実装しています。対応するのはAndroid 11（API 30）以降です。画面と端末の制御は、アプリで実装してください。

このリポジトリは[nuitsjp/muse-gadget-android](https://github.com/nuitsjp/muse-gadget-android)のフォークです。フォーク元のv0.3.0候補をもとに、公式仕様に近づける修正と、いくつかの機能を加えています。変更の一覧は[fork-changes.md](fork-changes.md)にあります。

| モジュール | 機能 | 依存関係 |
|---|---|---|
| `core` | BLEペアリングv5、Device API、Noise XX、制御リンク、コマンド、チャット、音声合成（TTS）、クラッシュレポート | ネイティブコードなし |
| `media-rtc` | 音声通話、H.264の映像、Opusによる双方向の通話、アバターの同期、`sound.play` | 同じバージョンの`core` |
| `wakeword` | 「Hey Muse」の検出、24 kHzから16 kHzへのリサンプリング、検出直前の音声の保持 | なし |

`wakeword`には、`armeabi-v7a`と`arm64-v8a`向けのJNIライブラリが入っています。このライブラリにはMetaの「Hey Muse」モデルが含まれます。`media-rtc`にはネイティブコードがありません。OpusとH.264の処理には、AndroidのMediaCodecを使います。

## 導入

モジュールは[JitPack](https://jitpack.io/#muserooms/muse-gadget-android)から取得します。使うモジュールは、すべて同じバージョンにしてください。バージョンには、このリポジトリのタグ（`v0.9.0`など）を指定します。

```kotlin
// settings.gradle.kts の dependencyResolutionManagement の中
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

テキストのやりとりだけなら、`core`だけで足ります。ローカルにチェックアウトしたソースを使うときは、`includeBuild`で同じ座標を置き換えてください。

## 使い始め

まず、MuseのスマートフォンアプリとBLEで一度ペアリングします。その後は、`GadgetService`がガジェットの接続を保ちます。`GadgetService`は、公式のLinuxクライアントの`service.py`と同じ手順で動き、トークンの更新、VMの選択、制御リンク、再接続を受け持ちます。コード例は[英語のREADME](../../README.md#quick-start)と[guide.md](guide.md)にあります。

公式と違う動きが必要なときは、`ServicePolicy`で次の動きを選べます。

- 休止中のVMを起動しない
- 状態が`SUSPENDED`のVMに接続しない
- ネットワークがない間は待つ

Wi-Fiが戻ったときなどは、`retryNow()`で待ちを打ち切れます。

音声通話には、`VoiceCall`と`AndroidMic24kCapture`、`AndroidPcm24kTrack`を使います。`AndroidMic24kCapture`と`AndroidPcm24kTrack`は、端末の入力と出力の遅延を測ります。`VoiceCall`は、その値を半二重の制御に使います。映像通話には、`VideoCall`と`AndroidH264SurfaceDecoder`を使います。

クラス名とメソッド名は、公式のLinuxクライアントに合わせています（`VoiceCall`、`VideoCall`、`WakeAnswer`など）。公式と違う名前のまま残したものは、[conformance.md](conformance.md#名前)にあります。

## 文書

どの文書にも英語版があります。英語版は[docs/](../)に、同じファイル名で置いています。

| 文書 | 内容 |
|---|---|
| [CHANGELOG.md](../../CHANGELOG.md) | バージョンごとの変更点（英語） |
| [guide.md](guide.md) | ペアリング、保存、制御リンク、コマンド、`GadgetService`、チャット、通話、ウェイクワードの使い方 |
| [protocol-spec.md](protocol-spec.md) | 公式プロトコルの要約（meta/muse-gadget-sdkをもとに作成） |
| [conformance.md](conformance.md) | 公式仕様と同じところ、違うところ、その理由 |
| [fork-changes.md](fork-changes.md) | フォーク元からの変更、v0.4.0での名前の変更、フォーク元の新しいバージョンを取り込む手順 |
| [migration.md](migration.md) | v0.1.0以降のAPIの変更と、呼び出しの例 |
| [muse-protocol-scope.md](muse-protocol-scope.md) | 公式SDKの更新への追従、公式のPython実装との相互運用テスト、ネイティブライブラリの再ビルド |

## ビルドとテスト

JDK 17、Android SDK 35、Build Tools 36.0.0を使います。

```sh
./gradlew test lint assembleRelease
```

AARは、各モジュールの`build/outputs/aar/`に出力されます。

## ライブラリの方針

- クラッシュレポートは、アプリが有効にしない限り送りません。送るのは、理由、回数、バージョン、稼働時間、例外のクラス名だけです。
- このライブラリは、Museから頼まれてシェルコマンドを実行したり、ファイルを操作したりしません。`system.run`や`file.*`はありません。
- トークンは、アプリが指定したフォルダに保存します。暗号化して保存することもできます（[使い方](guide.md)）。このフォルダは、バックアップやログの対象から外してください。

## ライセンス

このリポジトリのライセンスは[MIT](../../LICENSE)です。このほかに、次のものを含みます。

- [nuitsjp/muse-gadget-android](https://github.com/nuitsjp/muse-gadget-android)と[nuitsjp/echo-muse](https://github.com/nuitsjp/echo-muse)のコードをもとにしたコード（MIT）
- Metaの[Muse Gadget SDK](https://github.com/meta/muse-gadget-sdk)のコードをもとにしたコードと、テストデータ3件のコピー（Apache-2.0）
- ビルド済みの`libmuse_wakeword.so`。Metaのウェイクワードの処理と`hey_muse.pte`モデル、ExecuTorch（BSD-3-Clause）、FlatBuffers・ESP-NN・ESPHomeのmicro speech features（Apache-2.0）、Kiss FFT（BSD-3-Clause）、LLVMのC++ランタイムを含みます
- Gradle Wrapper（Apache-2.0）

Muse、その名前、「Hey Muse」、ウェイクワードのモデル、Museの声とアイコンはMetaに帰属します。このSDKは、Metaが作ったものでも、Metaが承認したものでもありません。

詳細とライセンスの全文は、[docs/third-party-notices.md](../third-party-notices.md)（英語）にあります。

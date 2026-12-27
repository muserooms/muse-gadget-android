# muse-gadget-android

[English](../../README.md)

muse-gadget-androidは、Android端末をMuseのガジェットにするためのKotlinライブラリです。ガジェットはWi-Fi経由でMuseのVMに接続します。Metaの[Muse Gadget SDK](https://github.com/meta/muse-gadget-sdk)のプロトコルを、公式のLinux参照クライアントに合わせて実装しています。対応するのはAndroid 11（API 30）以降です。画面と端末の制御は、アプリ側で実装してください。

このリポジトリは[nuitsjp/muse-gadget-android](https://github.com/nuitsjp/muse-gadget-android)のフォークです。フォーク元のv0.3.0候補をもとに、公式仕様に近づける修正といくつかの機能を加えています。変更点の一覧は[fork-changes.md](fork-changes.md)にあります。

| モジュール | 機能 | 依存関係 |
|---|---|---|
| `core` | BLEペアリングv5、Device API、Noise XX、制御用の接続、コマンド、チャット、読み上げ、障害報告 | ネイティブコードなし |
| `media-rtc` | 音声通話、H.264の映像、Opusによる双方向の通話、アバターの同期、`sound.play` | 同じバージョンの`core` |
| `wakeword` | 「Hey Muse」の検出、24 kHzから16 kHzへのリサンプリング、検出直前の音声の保持 | なし |

`wakeword`には、`armeabi-v7a`と`arm64-v8a`向けのJNIライブラリが入っています。中身はMetaの「Hey Muse」モデルです。`media-rtc`はネイティブコードを含みません。OpusとH.264の処理には、AndroidのMediaCodecを使います。

## 導入

使うモジュールは、[JitPack](https://jitpack.io/#ttsuru/muse-gadget-android)からすべて同じバージョンで取得してください。バージョンには、このリポジトリのタグ（`v0.4.0`など）を指定します。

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

テキストのやりとりだけなら、`core`だけで足ります。ローカルのチェックアウトを使う場合は、`includeBuild`で同じ座標を置き換えてください。

## 使い始め

最初に、MuseのスマートフォンアプリとBLEで一度ペアリングしてください。その後は`GadgetService`で接続を維持します。`GadgetService`は、公式Linuxクライアントの`service.py`と同じ手順で動きます。`GadgetService`の処理範囲は、トークンの更新、VMの選択、制御用の接続、再接続です。コード例は[英語のREADME](../../README.md#quick-start)と[guide.md](guide.md)にあります。

公式と異なる動作が必要な場合は、`ServicePolicy`で次の動作を選べます。

- スリープ中のVMを起こさない
- 休止中と表示されたVMをスキップする
- ネットワークがない間は待機する

Wi-Fiが復旧したときなどは、`retryNow()`で待機を打ち切れます。

音声通話には、`VoiceCall`と`AndroidMic24kCapture`、`AndroidPcm24kTrack`を使います。`AndroidMic24kCapture`と`AndroidPcm24kTrack`は端末の入力と出力の遅延を測り、その値は半二重の制御に使われます。映像通話には、`VideoCall`と`AndroidH264SurfaceDecoder`を使います。

クラス名とメソッド名は、公式のLinuxクライアントに合わせています（`VoiceCall`、`VideoCall`、`WakeAnswer`など）。公式と異なる名前のまま残したものは、[conformance.md](conformance.md#名前)にあります。

## 文書

| 文書 | 内容 |
|---|---|
| [CHANGELOG.md](../../CHANGELOG.md) | バージョンごとの変更点（英語） |
| [guide.md](guide.md) | ペアリング、保存、制御用の接続、コマンド、`GadgetService`、チャット、通話、ウェイクワードの使い方 |
| [protocol-spec.md](protocol-spec.md) | 公式プロトコルの要約（meta/muse-gadget-sdkをもとに作成） |
| [conformance.md](conformance.md) | 公式仕様と一致する点、異なる点、その理由 |
| [fork-changes.md](fork-changes.md) | フォーク元からの変更点、v0.4.0での名前の変更、フォーク元の新しいバージョンを取り込む手順 |
| [migration.md](migration.md) | v0.1.0以降のAPIの変更点と呼び出し例 |
| [muse-protocol-scope.md](muse-protocol-scope.md) | 公式SDKへの追従、公式のPython実装との相互運用テスト、ネイティブライブラリの再ビルド |

## ビルドとテスト

JDK 17、Android SDK 35、Build Tools 36.0.0を使います。

```sh
./gradlew test lint assembleRelease
```

AARの出力先は、各モジュールの`build/outputs/aar/`です。

## ライブラリの方針

- 障害報告は、アプリが有効にしない限り送信しません。送信するのは、理由、回数、バージョン、稼働時間、例外のクラス名だけです。
- ライブラリは、Museの要求でシェルコマンドを実行したり、ファイルを操作したりしません。`system.run`や`file.*`は実装していません。
- ペアリング情報とSDKトークンは、アプリが指定したフォルダに保存されます。`sealer = AndroidKeystoreSealer()`を指定すると、Android Keystoreの鍵で暗号化して保存します。指定しなければ、公式のSDKと同じく平文のファイルです。どちらの場合も、このフォルダはバックアップやログの対象にしないでください。

## ライセンス

このリポジトリのライセンスは[MIT](../../LICENSE)です。ほかに次のものが含まれています。

- [nuitsjp/muse-gadget-android](https://github.com/nuitsjp/muse-gadget-android)と[nuitsjp/echo-muse](https://github.com/nuitsjp/echo-muse)のコードをもとにしたコード（MIT）
- Metaの[Muse Gadget SDK](https://github.com/meta/muse-gadget-sdk)のコードをもとにしたコードと、テストデータ3件のコピー（Apache-2.0）
- ビルド済みの`libmuse_wakeword.so`。Metaのウェイクワード処理と`hey_muse.pte`モデル、ExecuTorch（BSD-3-Clause）、FlatBuffers・ESP-NN・ESPHomeのmicro speech features（Apache-2.0）、Kiss FFT（BSD-3-Clause）、LLVMのC++ランタイムを含みます
- Gradle Wrapper（Apache-2.0）

Muse、その名前、「Hey Muse」、ウェイクワードのモデル、Museの声とアイコンはMetaに帰属します。このSDKは、Metaが作成または承認したものではありません。

詳細とライセンスの全文は、[docs/third-party-notices.md](../third-party-notices.md)（英語）にあります。

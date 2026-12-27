# 上流の追随範囲と検証

## 更新対象の判断

`upstream/muse-gadget-sdk.json`の`baselineCommit`は、このライブラリで検証を終えた上流のコミットです。
`scopeRules`の規則は上から順に調べ、最初に一致したものを使います。上流でファイルが追加・移動されたときは、まず分類を見直してください。
検証済みのSHAは、この文書やREADMEに書き写さないでください。

| 区分 | 確認対象と対応 |
|---|---|
| `in_scope` | LinuxのBLE、Device API、Noise、Link、コマンド契約、チャット、音声、RTC、ウェイクワード、公式ベクター。Androidの対応箇所とテストを更新する。 |
| `review_test` | 上流の仕様・テスト・ライセンス、CLIとサンプルの引数と既定動作、診断・ネットワーク・対話操作、ESP32のチャット、字幕、アバターの更新、障害報告、音声の開始と再生。通信仕様や配布条件が変わる場合は、該当箇所に反映する。 |
| `excluded` | MCU中継、Linuxのプロセス制御・任意のファイル操作、端末固有のUIなど。 |
| `unknown` | 既存の規則に一致しないパス。内容を調べて分類してから、再監査する。 |

`commands.py`と`executor.py`は、定義・型・制限値の変更を見るために追跡します。
このライブラリはシェル実行、`file.read`、`file.write`を提供しません。`sound.play`は、許可したセッションのVM内にあるMP3を取得し、メモリ上で扱います。
`device.health`はSDKに組み込みます。`device.guide`はガイドを指定したときだけ登録し、Markdownと、任意で構造化したcapabilitiesを返します。
端末固有の処理と、実行時の権限の取得はアプリ側に置きます。

## Linuxの操作とAndroidの対応

公開APIや既定値を変えたときは、[移行手順](migration.md)も更新してください。上流の試験ファイルと、Android側の実装・試験との対応は、[FEATURES](../../tools/interop/contracts.py)の同じ行で管理します。1つの行には、同じ機能を扱う複数のファイルが入ります。Linuxで実行する全テストが、Androidでも同名で動くという意味ではありません。

| 操作・オプション | Androidで使う機能と相違点 |
|---|---|
| `pair`、`--timeout`、`--force`、`info`、`unpair` | `AndroidBlePairingServer.start`、`GadgetStateStore.loadOrCreateIdentity`、`loadPairing`、`unpairIfOwner`。アドバタイズ・権限・名前の復元はAndroidの制約を受ける。 |
| `run`、`--run-as`、`--verbose` | `GadgetService`と登録した`Command`。実行権限はアプリのUID。プロセスのユーザー変更やLinuxのサービス起動は行わない。状態は`ServiceEvent`で受け取る。 |
| `doctor` | `checkCredentials`、`diagnose`、`checkAudio`、`WakeWordDetector.selfCheck`。OSのサービスマネージャーの代わりに、アプリがサービスの稼働を確認する。 |
| `chat`、`send-user-msg`、`--session-id`、`--wait`、`--image` | `subscribeChat`、`LiveUsers`、`LiveReplies`、`MuseTurn`、`sendAndWait`。端末上の編集・描画・履歴のスクロールは利用アプリで実装する。 |
| `voice-call`、`--vm-id`、`--app-id`、`--thread-id` | `withCallSession`、`VoiceCall`、`VideoCall`。VMは完全一致で選ぶ。 |
| `--live`、`--in-wav`、`--out-wav`、`--full-duplex`、`--mic-threshold`、`--mic-stats`、`--idle-timeout`、`--overall-timeout` | `AndroidMic24kCapture`、`AndroidPcm24kTrack`、`WavAudio`、各通話の引数。閾値の統計は音声通話で取得する。 |
| `--wake-word`、`--wake-model`、`--wake-sensitivity`、`--wake-timeout` | `WakeWordDetector`、`listenForCalls`。ウェイクワードを使わない場合は検出器を起動しない。 |
| `--video-out`、`--video-player` | `VideoStream`、`VideoOutputs`、`AndroidH264SurfaceDecoder`。外部プレイヤーの起動や後始末は行わない。 |
| Linuxの例とESP32 | 外部リングのHTTP受信とコマンド監査のサンプルは、各利用アプリが実装する。投稿は`sendChat`、許可の判定は`Command`のハンドラーで行う。ESP32のチャット・効果音・アバター・ウェイクワードなどは、通信とデータ形式を追跡する。 |

MCUの中継、別製品のスマホアプリ、ボードごとの入出力・描画、OSごとのインストール手順やサービス定義は、配布するAARに含めません。VMのデータに対するHTTP要求と、Android端末のファイル操作には、別々の権限が必要です。

ESP32では、ウェイクワードを検出すると通話を始めます。Androidでは、`listenForCalls`の`onWake`の中で通話を始める処理がこれに当たります。通話中は再検出しません。待ち受けをやめるときは、親のジョブをキャンセルします。端末ロック中の発信の制御は、アプリが行います。ボードごとのエコー除去、RAMの配分、字幕用フォントは、Androidのモデルや推論処理に影響しません。Linuxで`nmcli`の表示言語に依存せずにSSIDを取得する処理も、Androidでは使いません。

RTCは、JOINで受け取ったIPv4・IPv6のアドレスで接続を始め、同じ期限内にDNSで分かった別のアドレスも試します。映像通話では、DNSが遅い場合、同じアドレスの重複、接続確定前のTCP切断をループバックで検証します。WAVは、長さが確定していない入力と途中で切れた入力も、公式のPython実装とフレーム単位で比較します。

## 検証手順

リポジトリ直下で、JDK 17、Android SDK 35、Build Tools 36.0.0、Git、uvを使います。
`JAVA_HOME`にJDK 17を設定してください。ホストJVM用のOpus JNIをビルドするため、Cコンパイラも用意します。LinuxではCコンパイラは`cc`、WindowsではMinGW-w64の`gcc`を使い、明示するときは`CC`で指定します。`MUSE_SDK_DIR`に指定する作業ツリーは、読み取り専用として扱ってください。対象コミットと一致し、変更がない状態にしてください。
上流のシェルスクリプトは実行しないでください。実機の認証情報も使いません。テストは合成データとループバックで実行します。

```powershell
$env:MUSE_SDK_DIR = (Resolve-Path ../muse-gadget-sdk).Path
$sha = git -C $env:MUSE_SDK_DIR rev-parse HEAD
uv run --frozen --project tools/interop python tools/interop/check_upstream.py --no-fetch --target $sha --diff
uv run --frozen --project tools/interop python tools/interop/check_upstream.py --no-fetch --target $sha --audit-tree
uv run --frozen --project tools/interop python tools/interop/verify_interop.py --commit $sha --contracts-only
uv run --frozen --project tools/interop python tools/interop/verify_interop.py --commit $sha --linux-reference ./build/linux-reference.json
.\gradlew.bat test lint assembleRelease
```

Linux上で全試験を行うときは、`--linux-reference`を省略します。この場合、Linuxのシステムライブラリとしてlibopusとcursesが必要です。別のOSで実行する場合は、同じコミットを展開したLinux環境で次のJSONを作り、上記のパスに置いてください。JSONがない場合はLinux専用の比較が`SKIP`になるので、配布前の合格とはみなしません。

```bash
mkdir -p build
sha=$(git -C "$MUSE_SDK_DIR" rev-parse HEAD)
PYTHONPATH="$MUSE_SDK_DIR/linux/src" uv run --frozen --project tools/interop python tools/interop/linux_reference.py "$sha" > build/linux-reference.json
```

このリポジトリを単独でクローンした場合は、`MUSE_SDK_DIR`を設定せずに`verify_interop.py`を実行できます。このとき、検証対象は`.cache/muse-gadget-sdk`に取得されます。
上流のツリーを指定した場合は、自動のcheckoutを行いません。

上流のファイル分類だけでは、既存のAPIに足りない引数を見つけられません。そこで`tools/interop/contracts.py`が、公式Pythonの公開関数、引数、イベント、CLIオプション、テスト名と、Androidの`@Test`メソッド名を抽出し、`upstream/contracts.txt`と照合します。各機能に対応するKotlinの宣言と試験名は、`FEATURES`で管理します。`--contracts-only`を付けると、同じコミットに対してJDKなしでこの照合を実行できます。

Linuxの試験ファイルが追加されたら、`FEATURES`の対応する行に登録してください。差分を確認して、移植するか、対象外とする理由を記録します。実装と試験を更新してから、一覧を生成し直します。名前が照合できても、動作が一致するとは判定しません。

```powershell
uv run --frozen --project tools/interop python tools/interop/contracts.py $env:MUSE_SDK_DIR > upstream/contracts.txt
```

`verify_interop.py`は、Kotlin/JVMの検証プロセスと公式Pythonを接続します。ペアリング、VMの選択、拒否対象の証明書、Noise、RTC、音声、チャットを照合します。
`link_peer.py`は模擬VMとして、ローカルのWebSocket上で動きます。登録、コマンドのエラー詳細、音の重複要求の拒否、ストリームのキャンセル、ペアリングの解除を検証します。音声出力にはテスト用の実装を使います。

各スクリプトが検証する内容は次のとおりです。

- `linux_reference.py`は、公式Serviceの次の動作を照合します。VMをwakeする間隔、所有者の交代、再試行、接続するアプリのIDです。公式の`LiveUsers`と`LiveReplies`の購読結果は、投稿ごとに比較します。公式の`VideoCall.run`は、同じ模擬メディアサーバーに接続します。
- `voice_peer.py`は、通話の宛先、準備の応答、入力の保留、音声と字幕の順序、通話の終了、ストリームの読み切りを検証します。会話の相手が違う場合や準備前に停止した場合も、同じ応答を公式の`VoiceCall.run`に渡して比較します。
- `chat_peer.py`は、親IDのないメインの応答、新規スレッドの作成、履歴の照合中に届く追加の応答を検証します。WAVと画像の送信、TTSがHTTP 404を返したときの切り替えも対象です。`sendAndWait`の送信状態、部分回答、空回答、タスクの失敗も確認します。VM側の履歴ページ、範囲取得、分割アップロードも確認します。2 MiBの音声と画像は、それぞれ16 KiB以下の断片から復元し、送信前のデータと比較します。追加の質問と過去のターンの除外は、上流のPythonとイベントごとに照合します。
- `avatar_peer.py`は、Range応答の欠落・不一致、サイズ超過、転送中の変更があっても、既存のファイルと更新番号が上書きされないことを確認します。
- `video_peer.py`は、TCPとUDPの接続、接続中の中止、切断要求、キャンセル、相手のBYE、無音による終了を検証します。通話ごとに、メディアの解放と終了要求の回数を確認します。

`media-rtc/src/test/resources/vectors/`の2ファイルは、公式ベクターが変わったときに同じ名前のファイルを更新してください。
それ以外のベクターは、実行時に上流から直接読みます。動作が食い違う場合は、対象コミットの公式ベクターとPython実装で再現させてください。

## ネイティブライブラリの再生成

ウェイクワードのJNI、ビルド設定、依存関係、モデル、推論処理のどれかを変えたときは、次のスクリプトを実行してください。
動作はNDK r28c (28.2.13676358)で検証しています。スクリプトは、ダウンロードした依存ファイルをSHA-256で検査し、2つのABIのライブラリを`wakeword/src/main/jniLibs`に出力します。

```powershell
uv run --frozen --project tools/interop python scripts/build_wakeword.py --commit $sha
```

Opusは、端末ではAndroidのMediaCodecを使います。そのため、Android向けのOpusライブラリはありません。`scripts/build_opus.py`は、相互運用の試験でパソコンのJVMが使うlibopusだけを作ります（`verify_interop.py`が自動で呼びます）。`JAVA_HOME`にはJDKの場所を設定しておいてください。

`licenses/`内の同梱文書も上流と比較してください。モデルを変えたときは、`esp32/components/muse_wakeword/models/ATTRIBUTION.md`の変更を反映します。
再生成したあとは、上の検証をもう一度実行してください。端末での録音・再生・デコード・BLE通知と、実際の検出精度は、JVMテストでは確認できません。

## 公開前の確認

```powershell
.\gradlew.bat "-PreleaseVersion=v0.1.0" "-Dmaven.repo.local=$PWD/build/m2" publishToMavenLocal
```

上記のバージョンは例です。別のAndroidプロジェクトで、このディレクトリだけから対象のグループを解決し、R8を有効にしたAPKを作ります。
`media-rtc`が同じバージョンの`core`を解決することを確認してください。APKに`wakeword`の両ABIのJNIと、各モジュールのライセンスが入ることも確認します。
`wakeword`には、推論ランタイムのライセンスに加えて、前処理で使うKiss FFTのライセンス表示も必要です。

APKを`armeabi-v7a`と`arm64-v8a`でそれぞれ起動し、実際に選ばれたABIを確認します。
そのうえで、合成データを使って次の動作を試します。ペアリング情報の保存と削除、公式のPairing v5ベクター、Noise XXの接続と送受信、無音入力でのウェイクワードの推論です。Opusの符号化と復号（MediaCodec。端末の診断の「Opus」）、MP3の再生、チャットの表示文の抽出も試します。
検証アプリが録音権限を宣言しない場合は、APKに`RECORD_AUDIO`が含まれないことも確認してください。
MP3では、再生中の重複要求、制限時間での停止、準備中と再生中の`close()`、終了後の再生の拒否を確認します。
BLEでは、アドバタイズ開始の通知を確認します。停止したとき、およびBluetoothを無効にしてから停止したときに、再び有効にしたあとの名前も確認します。
[エミュレーターのBLE対応](https://developer.android.com/studio/run/emulator-networking)はAPI 31以降です。2台で確認する場合は、受信側でサービスUUIDとメーカー情報を照合し、GATT通知から`get_device_info`の応答を復元します。送信側の初期の名前が空白なら、アドバタイズに端末名が含まれないことも確認します。
H.264では、3バイトと4バイトの開始コードを含むAnnex Bの映像をSurfaceに渡し、復号されたフレーム数を確認します。
実機のBLE通知、録音、検出精度、実際のVMへの接続は、合成データの試験では確認できません。

上流のコミットが変わったときは、変更を反映し、Linuxでの比較を含む全検証を通してください。通過したら、次のコマンドで検証済みのコミットを更新します。

```powershell
uv run --frozen --project tools/interop python tools/interop/check_upstream.py --no-fetch --set-baseline $sha
uv run --frozen --project tools/interop python tools/interop/check_upstream.py --no-fetch --target HEAD
uv run --frozen --project tools/interop python tools/interop/verify_interop.py --linux-reference ./build/linux-reference.json
```

公開設定の変更、タグのpush、JitPackでの取得、利用アプリの切り替えは、この手順には含みません。

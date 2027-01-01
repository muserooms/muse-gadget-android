# 公式SDKへの追従範囲と検証

## 更新対象の判断

`upstream/muse-gadget-sdk.json`の`baselineCommit`は、このライブラリで検証を終えた公式SDKのコミットです。
`scopeRules`の規則は上から順に照合され、最初に一致した規則が使われます。公式SDKでファイルが追加・移動されたときは、まずこの分類を見直してください。
検証済みのコミットのSHAは、この文書やREADMEに書き写さないでください。

| 区分 | 確認する対象と対応 |
|---|---|
| `in_scope` | LinuxのBLE、Device API、Noise、Link、コマンド契約、チャット、音声、RTC、ウェイクワード、公式ベクター。Android側の対応箇所とテストを更新します。 |
| `review_test` | 公式SDKの仕様・テスト・ライセンス、CLIとサンプルの引数と既定の動作、診断・ネットワーク・対話操作、ESP32のチャット・字幕・アバターの更新・クラッシュレポート・音声の開始と再生。通信仕様や配布条件が変わったときは、該当する箇所に反映します。 |
| `excluded` | MCUの中継、Linuxのプロセス制御と任意のファイル操作、端末固有のUIなど。 |
| `unknown` | どの規則にも一致しないパス。内容を調べて分類してから、もう一度監査します。 |

`commands.py`と`executor.py`は、定義・型・制限値の変更を見つけるために追跡しています。
このライブラリは、シェルの実行、`file.read`、`file.write`を提供しません。`sound.play`は、許可されたセッションのVMにあるMP3を取得し、メモリ上で扱います。
`device.health`はSDKに組み込まれています。`device.guide`は、アプリがガイドを指定したときだけ登録されます。このコマンドは、Markdownと、任意で構造化したcapabilitiesを返します。
端末固有の処理と、実行時の権限の取得は、アプリが受け持ちます。

## Linuxの操作とAndroidの対応

公開APIや既定値を変えたときは、[使い方](guide.md)も更新してください。公式SDKのテストファイルと、Android側の実装・テストとの対応は、[FEATURES](../../tools/interop/contracts.py)の同じ行にまとめています。1つの行には、同じ機能を扱う複数のファイルが入ります。Linuxで実行するテストのすべてが、Androidでも同じ名前で動くわけではありません。

| Linuxの操作・オプション | Androidで使う機能と違い |
|---|---|
| `pair`、`--timeout`、`--force`、`info`、`unpair` | `AndroidBlePairingServer.start`、`GadgetStateStore.loadOrCreateIdentity`、`loadPairing`、`unpairIfOwner`。アドバタイズ、権限、名前の復元は、Androidの制約を受けます。 |
| `run`、`--run-as`、`--verbose` | `GadgetService`と、登録した`Command`。コマンドはアプリのUIDの権限で動きます。プロセスのユーザーの切り替えや、Linuxのサービスの起動は行いません。状態は`ServiceEvent`で受け取ります。 |
| `doctor` | `checkCredentials`、`diagnose`、`checkAudio`、`WakeWordDetector.selfCheck`。OSのサービスマネージャーの代わりに、アプリがサービスの稼働を確認します。 |
| `chat`、`send-user-msg`、`--session-id`、`--wait`、`--image` | `subscribeChat`、`LiveUsers`、`LiveReplies`、`MuseTurn`、`sendAndWait`。Linuxのターミナル画面で行う編集・描画・履歴のスクロールは、アプリが実装します。 |
| `voice-call`、`--vm-id`、`--app-id`、`--thread-id` | `withCallSession`、`VoiceCall`、`VideoCall`。VMは完全一致で選びます。 |
| `--live`、`--in-wav`、`--out-wav`、`--full-duplex`、`--mic-threshold`、`--mic-stats`、`--idle-timeout`、`--overall-timeout` | `AndroidMic24kCapture`、`AndroidPcm24kTrack`、`WavAudio`、各通話の引数。マイクの閾値の統計は、音声通話で取得します。 |
| `--wake-word`、`--wake-model`、`--wake-sensitivity`、`--wake-timeout` | `WakeWordDetector`、`listenForCalls`。ウェイクワードを使わないアプリでは、検出器は起動しません。 |
| `--video-out`、`--video-player` | `VideoStream`、`VideoOutputs`、`AndroidH264SurfaceDecoder`。外部プレイヤーの起動と終了処理は行いません。 |
| Linuxの例とESP32 | Linuxの例にある外部リングのHTTP受信とコマンド監査は、必要なアプリが実装します。投稿には`sendChat`を使い、許可の判定は`Command`のハンドラーで行います。ESP32のチャット、効果音、アバター、ウェイクワードなどは、通信とデータ形式を追跡します。 |

MCUの中継、別製品のスマホアプリ、ボードごとの入出力と描画、OSごとのインストール手順とサービス定義は、配布するAARに含めません。VMのデータへのHTTP要求と、Android端末のファイル操作には、それぞれ別の権限が必要です。

ESP32は、ウェイクワードを検出すると通話を始めます。Androidでは、`listenForCalls`の`onWake`の中で通話を始める処理がこれに当たります。通話中は、ウェイクワードを再検出しません。待ち受けをやめるときは、親のジョブをキャンセルします。端末がロックされているときに発信するかどうかは、アプリが制御します。ボードごとのエコー除去、RAMの配分、字幕用のフォントは、Androidのモデルや推論処理に影響しません。Linuxでは`nmcli`の表示言語に依存せずにSSIDを取得していますが、この処理もAndroidでは使いません。

RTCは、JOINで受け取ったIPv4・IPv6のアドレスに接続を始めます。同じ期限内に、DNSで分かった別のアドレスも試します。映像通話については、DNSが遅い場合、同じアドレスが重複する場合、接続の確定前にTCPが切れる場合を、ループバックで検証します。WAVは、長さが確定していない入力と途中で切れた入力についても、公式のPython実装とフレーム単位で比較します。

## 検証手順

リポジトリのルートで、JDK 17、Android SDK 35、Build Tools 36.0.0、Git、uvを使います。
`JAVA_HOME`にはJDK 17を設定してください。ホストのJVM用にOpusのJNIをビルドするので、Cコンパイラも必要です。Linuxでは`cc`を、WindowsではMinGW-w64の`gcc`を使います。コンパイラを明示するときは`CC`で指定します。`MUSE_SDK_DIR`に指定する公式SDKの作業ツリーは、読み取り専用として扱ってください。このツリーは、対象のコミットと一致し、変更がない状態にしておきます。
公式SDKのシェルスクリプトは実行しないでください。実機の認証情報も使いません。テストは、合成データとループバックで実行します。

```powershell
$env:MUSE_SDK_DIR = (Resolve-Path ../muse-gadget-sdk).Path
$sha = git -C $env:MUSE_SDK_DIR rev-parse HEAD
uv run --frozen --project tools/interop python tools/interop/check_upstream.py --no-fetch --target $sha --diff
uv run --frozen --project tools/interop python tools/interop/check_upstream.py --no-fetch --target $sha --audit-tree
uv run --frozen --project tools/interop python tools/interop/verify_interop.py --commit $sha --contracts-only
uv run --frozen --project tools/interop python tools/interop/verify_interop.py --commit $sha --linux-reference ./build/linux-reference.json
.\gradlew.bat test lint assembleRelease
```

CIは、`main`へのプッシュとプルリクエストのたびに、すべての検証をLinuxで実行します。比べる相手は、`upstream/muse-gadget-sdk.json`の`baselineCommit`です。

Linux上ですべてのテストを実行するときは、`--linux-reference`を省略します。この場合は、Linuxのシステムライブラリとしてlibopusとcursesが必要です。ほかのOSで実行するときは、同じコミットを展開したLinux環境で次のJSONを作り、上のパスに置いてください。JSONがないと、Linux専用の比較は`SKIP`になります。この状態は、配布前の合格とはみなしません。

```bash
mkdir -p build
sha=$(git -C "$MUSE_SDK_DIR" rev-parse HEAD)
PYTHONPATH="$MUSE_SDK_DIR/linux/src" uv run --frozen --project tools/interop python tools/interop/linux_reference.py "$sha" > build/linux-reference.json
```

このリポジトリだけをクローンした場合は、`MUSE_SDK_DIR`を設定しなくても`verify_interop.py`を実行できます。このとき、検証対象の公式SDKは`.cache/muse-gadget-sdk`に取得されます。
公式SDKのツリーを指定した場合、スクリプトは自動でcheckoutしません。

公式SDKのファイルの分類だけでは、既存のAPIに足りない引数を見つけられません。そのため`tools/interop/contracts.py`が、公式Pythonの公開関数、引数、イベント、CLIオプション、テスト名と、Androidの`@Test`メソッド名を抽出して、`upstream/contracts.txt`と照合します。各機能に対応するKotlinの宣言とテスト名は、`FEATURES`で管理します。`--contracts-only`を付けると、同じコミットに対するこの照合を、JDKなしで実行できます。追跡しているESP32版のファイルからは、定数（上限や時間）とテスト名を抽出します。

Linuxのテストファイルが追加されたら、`FEATURES`の対応する行に登録してください。差分を確認し、移植するか、対象外とするならその理由を記録します。実装とテストを更新してから、一覧を生成し直します。名前の照合では、動作が一致するかどうかまでは確かめません。

```powershell
uv run --frozen --project tools/interop python tools/interop/contracts.py $env:MUSE_SDK_DIR > upstream/contracts.txt
```

`verify_interop.py`は、Kotlin/JVMの検証プロセスと公式のPython実装をつなぎます。ペアリング、VMの選択、拒否すべき証明書、Noise、RTC、音声、チャットを照合します。
`link_peer.py`は、ローカルのWebSocket上でモックVMとして動きます。登録、コマンドのエラーの詳細、音の重複要求の拒否、ストリームのキャンセル、ペアリングの解除を検証します。音声出力にはテスト用の実装を使います。

各スクリプトが検証する内容は次のとおりです。

- `linux_reference.py`は、公式のServiceについて、VMを起動（wake）する間隔、所有者の交代、再試行、接続するアプリのIDを照合します。公式の`LiveUsers`と`LiveReplies`の購読結果は、投稿ごとに比較します。公式の`VideoCall.run`も、同じモックメディアサーバーに接続させます。
- `voice_peer.py`は、通話の宛先、準備の応答、入力の保留、音声と字幕の順序、通話の終了、ストリームの読み切りを検証します。応答のスレッドIDが一致しない場合や、準備の前に停止した場合も、同じ応答を公式の`VoiceCall.run`に渡して比較します。
- `chat_peer.py`は、親IDのないメインの応答、新しいスレッドの作成、履歴の照合中に届く追加の応答を検証します。WAVと画像の送信や、TTSがHTTP 404を返したときの切り替えも対象です。`sendAndWait`については、送信状態、部分回答、空の回答、タスクの失敗を確認します。VM側の履歴のページ送り、Range取得、分割アップロードも確認します。2 MiBの音声と画像は、それぞれ16 KiB以下の断片から復元し、送信前のデータと比較します。追加の質問と過去のターンの除外は、公式SDKのPythonとイベントごとに照合します。
- `avatar_peer.py`は、Range応答の欠落や不一致、サイズの超過、転送中の変更が起きても、既存のファイルとリビジョンが上書きされないことを確認します。
- `esp32_peer.py`は、公式のESP32版の通話の中核部分を手元のパソコン用にビルドし、Kotlinと同じ4,000通り以上の通話を流します。ほとんどは、固定の乱数で順番を変えた通話です。イベントごとに、完了していない質問、Museの返事が終わったかどうか、音声を流すか、待たせるか、捨てるかの判定が一致することを確認します。Kotlinがファームウェアから取り入れた定数も照合します。
- `video_peer.py`は、TCPとUDPの接続、接続中の中止、切断要求、キャンセル、相手からのBYE、無音による終了を検証します。通話ごとに、メディアを解放した回数と終了要求の回数も確認します。

`verify_interop.py`の後に`./gradlew :core:interopCoverageReport`を実行すると、比較で動いたコードのカバレッジが`core/build/interop-coverage/report.xml`に書き出されます。CIは、単体テストの分と一緒にCodecovとGitHubへ送ります。

`media-rtc/src/test/resources/vectors/`にある2つのファイルは、公式ベクターが変わったときに、同じ名前のまま更新してください。
それ以外のベクターは、実行時に公式SDKから直接読み込みます。動作が食い違うときは、対象コミットの公式ベクターとPython実装で再現させてください。

## ネイティブライブラリの再生成

ウェイクワードのJNI、ビルド設定、依存関係、モデル、推論処理のどれかを変えたときは、次のスクリプトを実行してください。
動作はNDK r28c (28.2.13676358)で確認しています。スクリプトは、ダウンロードした依存ファイルをSHA-256で検査し、2つのABI向けのライブラリを`wakeword/src/main/jniLibs`に出力します。

```powershell
uv run --frozen --project tools/interop python scripts/build_wakeword.py --commit $sha
```

端末でのOpusの処理には、AndroidのMediaCodecを使います。そのため、Android向けのOpusライブラリはありません。`scripts/build_opus.py`が作るのは、相互運用テストでパソコンのJVMが使うlibopusだけです（`verify_interop.py`が自動で呼び出します）。`JAVA_HOME`にはJDKの場所を設定しておいてください。

`licenses/`にある同梱の文書も、公式SDKと比較してください。モデルを変えたときは、`esp32/components/muse_wakeword/models/ATTRIBUTION.md`の変更を反映します。
再生成したあとは、上の検証をもう一度実行してください。端末での録音、再生、デコード、BLE通知と、実際の検出精度は、JVMのテストでは確認できません。

## 公開前の確認

```powershell
.\gradlew.bat "-PreleaseVersion=v0.1.0" "-Dmaven.repo.local=$PWD/build/m2" publishToMavenLocal
```

上のバージョンは例です。別のAndroidプロジェクトを用意し、このディレクトリ（`build/m2`）だけから対象のグループを解決して、R8を有効にしたAPKを作ります。
`media-rtc`が同じバージョンの`core`を解決することを確認してください。APKに、`wakeword`の両ABIのJNIと、各モジュールのライセンスが入っていることも確認します。
`wakeword`では、推論ランタイムのライセンスに加えて、前処理で使うKiss FFTのライセンス表示も必要です。

APKを`armeabi-v7a`と`arm64-v8a`の環境でそれぞれ起動し、実際に選ばれたABIを確認します。
そのうえで、合成データを使って次の動作を試します。ペアリング情報の保存と削除、公式のPairing v5ベクター、Noise XXの接続と送受信、無音入力でのウェイクワードの推論です。Opusのエンコードとデコード（MediaCodecを使用。端末の診断では「Opus」の項目）、MP3の再生、チャットの表示文の抽出も試します。
検証用のアプリが録音権限を宣言していない場合は、APKに`RECORD_AUDIO`が含まれないことも確認してください。
MP3については、再生中の重複要求、制限時間での停止、準備中と再生中の`close()`、終了後の再生要求の拒否を確認します。
BLEについては、アドバタイズ開始の通知を確認します。停止したときと、Bluetoothを無効にしてから停止したときについて、Bluetoothを再び有効にしたあとの名前も確認します。
[エミュレーターのBLE対応](https://developer.android.com/studio/run/emulator-networking)はAPI 31以降です。2台で確認するときは、受信側でサービスUUIDと製造者データを照合し、GATT通知から`get_device_info`の応答を復元します。送信側の初期の名前が空白のときは、アドバタイズに端末名が含まれないことも確認します。
H.264については、3バイトと4バイトのスタートコードを含むAnnex B形式の映像をSurfaceに渡し、デコードされたフレーム数を確認します。
実機でのBLE通知、録音、検出精度、実際のVMへの接続は、合成データのテストでは確認できません。

公式SDKのコミットが変わったときは、変更を反映し、Linuxでの比較を含むすべての検証を通してください。通過したら、次のコマンドで検証済みのコミットを更新します。

```powershell
uv run --frozen --project tools/interop python tools/interop/check_upstream.py --no-fetch --set-baseline $sha
uv run --frozen --project tools/interop python tools/interop/check_upstream.py --no-fetch --target HEAD
uv run --frozen --project tools/interop python tools/interop/verify_interop.py --linux-reference ./build/linux-reference.json
```

公開設定の変更、タグのpush、JitPackでの取得、アプリ側での切り替えは、この手順に含みません。

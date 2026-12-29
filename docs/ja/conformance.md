# 公式仕様との対応

この文書では、このSDKが[公式の仕様](protocol-spec.md)とどこまで同じで、どこが違うかをまとめます。対象は[meta/muse-gadget-sdk](https://github.com/meta/muse-gadget-sdk)のコミット`761f983`です。比べた相手は、公式の文書（`protocols/`）と、Linuxの参照クライアント（`linux/src/musegadget/`）です。Linuxクライアントは、Wi-Fiで直接接続するクライアントです。比べた日は2026-12-27です。

表の「同じ」は、公式の文書の規則か、Linuxクライアントの実装にこのSDKが合わせている項目です。「選べる」は、既定では公式どおりに動き、アプリが設定で変えられる項目です。「違う」は、このSDKが公式と違う動きをする項目です。

## まとめ

| 分野 | 状態 |
|---|---|
| Bluetoothでのセットアップとペアリングv5 | 同じ |
| トークンの更新とMuse API | 同じ |
| VMの選択とVMの起動（wake） | 同じ。起動するかどうかは選べる |
| 制御リンク（Noise、分割、登録） | 同じ |
| コマンド | 同じ。失敗時の応答はLinuxクライアントと同じ形 |
| 再接続（`GadgetService`） | 同じ。オフライン時と休止中のVMの扱いは選べる |
| クラッシュレポート | 送る内容は同じ。既定では送らない |
| 所有者のデータの消去 | 同じ（消すファイルはアプリが指定する） |
| 音声通話・映像通話 | 同じ |
| ウェイクワード | 同じ（使うかどうかはアプリが決める） |
| 公式にあってこのSDKにないもの | `system.run`と`file.*`はない |

## 同じもの

### セットアップ

次の項目は公式と同じです。

- Bluetoothでの分割（`0xFE`のヘッダー、フラグメントのサイズ、再構成の規則）
- ペアリングv5の手順、トランスクリプト、鍵、暗号化、タイムアウト、コマンドの扱い
- アドバタイズの内容（フラグ、セットアップ用のサービスUUID、製造者データ`FF FF <フラグ>`）。名前はスキャン応答に入れます。
- `wifi_failed`で返す理由（`reason`）
- `device_info`の項目、node idの規則、サーバーの許可リスト、`preferred_vm_id`の検証
- 保存の前に`fetch_vms`で確かめること、`pairing_confirmed`に入れて送る`sdk_token`

### トークンとAPI

トークンを更新する要求の送り方は公式と同じです。要求がサーバーに届いたかもしれないかどうかの判断も同じです。「届いていない」とみなすのは、要求がAPIまで届かなかったときと、応答が3xx、4xx、503のときだけです。送る前に記録を残すこと、401でトークンを失効とすること、`.pairing.held`の扱いも同じです。

リダイレクトは、同じ接続先の中でだけたどります。信頼できないルート証明書の確認も公式と同じです。信頼できなくなった2つのルート証明書を経由する接続は拒否し、廃止された2つについては警告だけを出します。

### 制御リンク

- Noiseは`Noise_XX_25519_AESGCM_SHA256`を使い、プロローグと3番目のメッセージは空です。nonceの作り方と分割の上限も公式と同じです。
- GADGET=6、長さ付きの制御メッセージ、キープアライブ、1メッセージ256 KiBの上限、pingとハンドシェイクの20秒も同じです。
- 暗号化の準備中にテキストフレームを受けたら失敗にします。準備が終わった後は無視します。受信できるメッセージは128 KiBまでです。
- `device_family:"gadget"`、`model_id`と`model_name`の検証、guideの上限4096バイトも同じです。
- 登録の応答より前に届いたコマンドも実行します。解除の通知（`link.unpaired`、`node.unpaired`）を受けたら、すぐにペアリングを解除してセッションを閉じます。

### コマンド

- 名前の規則（64文字まで、予約された接頭辞）、既定のタイムアウト30秒、最大600秒は公式と同じです。登録時の`timeout_ms`には、5秒を足した値を書きます。
- 同時に実行するのは4件までです。`device.guide`にはこの枠と関係なくすぐ応答します。`id`のない呼び出しには応答しません。例外の内容はMuseに送りません。
- 引数は型を検証し、宣言した引数だけをハンドラーに渡します。結果は96 KiBまでです。
- コマンドが失敗したときは、Linuxクライアントと同じ`{"ok":false,"error":"<文字列>"}`で応答します。`error`には、`CommandFailure`のメッセージか、`"command failed"`などの決まった文が入ります。結果コードはMuseに送らず、アプリの`onCommandEvent`にだけ渡します。アプリが`CommandFailure`に`payload`を渡した場合は、応答にも`payload`が入ります。
- 名前が48バイト、説明が300バイトを超えるコマンドも、Linuxクライアントと同じく登録します。ただしSkillsの規則には合いません。規則に合うかどうかは`Command.followsSkillRules`で確かめられます。
- `device.skills`には、Skillsの規則どおり`{"v":1,"skills":[...]}`で応答します。

### 再接続（`GadgetService`）

- アクセストークンは、保存から3時間たっていれば、VMを問い合わせる前に更新します。更新に失敗したら5分待ちます。応答がなかった、または読めなかった更新は、急ぐ場合でも5分間は送り直しません。
- `fetch_vms`が401を返したら、トークンを1回だけ更新します。それでも拒否が続くときは15秒以上待ちます。接続が401/403や登録の拒否で終わったときも同じです。
- 登録から30秒以上続いた接続が閉じたときは、待ち時間を初期値に戻して1秒後に再接続します。それ以外のときは、2秒から始めて2倍ずつ増やし、最大60秒待ちます。
- VMに届かないとき（502〜504）は、`POST /vm/wake`でVMを起動します。送るのは全VMを合わせて30秒に1回までです。401/403/404が返ったら、10分待ちます。
- ペアリングがないときは、30秒ごとに確認します。

### 所有者のデータ

ペアリングの解除、Museからの拒否、トークンの失効、新しいペアリングのいずれかが起きたら、前の所有者のファイルを消します。公式のLinuxクライアントの`KEEP_FILES`と同じ考え方です。このSDKでは、消すファイルをアプリが`GadgetStateStore`に渡します。

### 音声通話・映像通話

- 最初の2行（`call.start`と`capability.offer`）は公式と同じです。端末の種類と`screen:true`を送らないこと、準備完了の判定、準備前にマイクの音声を送らないこと、エラーの扱いも同じです。
- 24 kHzの形式と送信の速さ、溜まった音声を3倍速で送ることも同じです。再生、割り込み、`response.cancel`、半二重、遅延の補正も公式に合わせています。遅延はAndroidの`AudioTimestamp`で測ります。
- 既定のタイムアウト（無音45秒、全体300秒）も同じです。ウェイクワードで始めた通話の5秒の`no_speech`、end-callの本文、受信の判定も同じです。
- 映像通話では、media-endpointとJOIN、ICE、consent freshnessの確認、PTとSSRC、キーフレームを要求する頻度、再生後にマイクを止める0.3秒、10秒の`media_lost`も同じです。

### クラッシュレポート

送る項目は、`schema_version`、`kind`、`reason`（`unhandled_exception`か`unclean_exit`）、`consecutive_count`、`version`（31文字まで）、`uptime_seconds`、`fault.cause`です。`fault.cause`には例外のクラス名を入れ、印字可能なASCII文字で47文字までに切り詰めます。例外のメッセージ、パス、引数は送りません。

レポートは登録の応答を受けた後に1回送ります。送れるまでは保存しておきます。

## 選べるもの

次の項目は、`GadgetService`の`ServicePolicy`で変えられます。既定は公式どおりです。

| 項目 | 公式（既定） | 変えたとき |
|---|---|---|
| 届かないVM | VMを起動する | 起動せずに、間隔をあけて確認する（`wakeUnreachableVm = false`） |
| `vm_state: SUSPENDED` | 読まない | そのVMには接続しない（`skipSuspendedVm = true`）。公式の文書とクライアントにはない項目だが、サーバーは送っている。2026-12-27に`fetch_vms`で`vm_state: RUNNING`を確認した。`SUSPENDED`はまだ確認していない |
| ネットワークがないとき | 接続を試して失敗し、待つ | 要求を出さずに待つ（`isNetworkAvailable`） |

このほか、公式にない操作として、待ちを打ち切る`retryNow()`と、接続し直す`reconnect()`があります。

## 名前

クラス名とメソッド名は、公式のLinuxクライアントの名前をKotlinの書き方（キャメルケース）にしたものです。たとえば`VoiceCall`、`VideoCall`、`WakeAnswer`、`Pcm48To24`、`Backoff.nextDelay`、`LinkSession.streamRequest`、`CrashReports.watchRun`です。次の名前だけは公式と違います。

| 公式 | このSDK | 理由 |
|---|---|---|
| `Service` | `GadgetService` | Androidの`Service`とまぎらわしいため |
| `Outcome` | `LinkOutcome` | 何の結果かを名前で分かるようにするため |
| `Reply` | `ChatReply` | 同上 |
| `PairingError`、`HTTPStatusError`などの`…Error` | `PairingException`、`HttpStatusException`などの`…Exception` | Kotlinでは例外の名前を`…Exception`にするため |
| `WavAudio.frames()`、`WakeWordInput.frames()` | `nextFrame()` | Pythonのジェネレーターを、1つずつ取り出す形に変えたため |

## 違うもの

| 内容 | 公式 | このSDK | 理由 |
|---|---|---|---|
| クラッシュレポート | 既定で送る（環境変数で止める） | 既定では送らない | 利用者が選んだときだけ送るため |
| `platform` | `"linux"` | `"android"` | 実際に動いているOSに合わせるため |
| `device.skills` | Skillsの規則では応答する | 応答するが、`commands_v2`には載せない | 登録のサイズが倍にならないようにするため |
| Wi-Fi設定のモード | Wi-Fiにはすでに接続している前提 | `TOKENS_ONLY`と`CONFIGURE_WIFI`もある | Wi-Fiを設定するアプリのため |
| コマンドの`timeout_ms` | Linuxクライアントでは`system.run`だけが使う | 使わない（コマンドごとのタイムアウトを使う） | `system.run`がないため |

## このSDKにないもの

- `system.run`、`file.read`、`file.write`はありません。Museに端末のファイルやシェルを操作させないためです。
- Bluetoothだけで接続するガジェット向けのプロトコル（`mgcommands.h`）は扱いません。
- 公式のCLI、サービスの定義、端末ごとのUIは含みません。

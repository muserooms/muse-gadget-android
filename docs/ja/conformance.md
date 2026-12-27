# 公式仕様との対応

この文書は、このSDKが[公式の仕様](protocol-spec.md)とどこまで一致し、どこが違うかをまとめたものです。公式の仕様は[meta/muse-gadget-sdk](https://github.com/meta/muse-gadget-sdk)のコミット`761f983`を対象にしています。比較の相手は、公式の文書（`protocols/`）と、Wi-Fiで直接接続するLinuxの参照クライアント（`linux/src/musegadget/`）です。比較した日は2026-12-27です。

表の「同じ」は、公式の文書の規則か、Linuxクライアントの実装に合わせてある項目です。「選べる」は、既定では公式どおりに動き、アプリが変更できる項目です。「違う」は、このSDKが公式と別の実装にしている項目を指します。

## まとめ

| 分野 | 状態 |
|---|---|
| Bluetoothのセットアップとペアリングv5 | 同じ |
| トークンの更新とMuse API | 同じ |
| VMの選び方とVMのwake | 同じ。wakeするかどうかは選べる |
| 制御リンク（Noise、分割、登録） | 同じ |
| コマンド | 同じ。失敗の応答はLinuxクライアントと同じ形 |
| 再接続（`GadgetService`） | 同じ。オフライン時と休止中のVMの扱いは選べる |
| クラッシュの報告 | 送る中身は同じ。既定では送らない |
| 所有者のデータの消去 | 同じ（消すファイルはアプリが渡す） |
| 音声通話・映像通話 | 同じ |
| ウェイクワード | 同じ（使うかどうかはアプリが決める） |
| 公式にあってこのSDKにないもの | `system.run`、`file.*`は持たない |

## 同じもの

### セットアップ

次の項目は公式と同じです。

- Bluetoothの分割（`0xFE`のヘッダー、フラグメントの大きさ、組み立ての規則）
- ペアリングv5の手順、transcript、鍵、暗号化、タイムアウト、コマンドの扱い
- アドバタイズの中身（フラグ、セットアップのサービスUUID、製造者データ`FF FF <フラグ>`）。名前はスキャン応答に入れます。
- `wifi_failed`の理由（`reason`）
- `device_info`の項目、node idの規則、サーバーの許可リスト、`preferred_vm_id`の検証
- 保存前の`fetch_vms`による確認、`pairing_confirmed`の`sdk_token`

### トークンとAPI

トークンの更新の送り方は公式と同じです。サーバーに届いた可能性の判断も同じで、要求がAPIまで届かなかったとき、3xx、4xx、503のときだけを「届いていない」とします。送る前の記録、401による失効、`.pairing.held`の扱いも同じです。

リダイレクトは、同じ接続先の中でだけ追います。危険なルート証明書も確認します。危険になった2つのルート証明書を経由する接続は拒否し、引退した2つについては警告だけを出します。

### 制御リンク

- Noiseは`Noise_XX_25519_AESGCM_SHA256`で、プロローグと3番目のメッセージは空です。nonceの作り方と分割の上限も公式と同じです。
- GADGET=6、長さ付きの制御メッセージ、生存確認、1メッセージ256 KBの上限、20秒のpingとhandshakeも同じです。
- 暗号化の準備中にテキストフレームが来たら失敗にし、準備のあとは無視します。受信するメッセージは128 KiBまでです。
- `device_family:"gadget"`、`model_id`と`model_name`の検証、guideの4096バイトの上限も同じです。
- 登録の応答より前に届いたコマンドも実行します。解除の通知（`link.unpaired`、`node.unpaired`）を受けたら、すぐにペアリングを解除してセッションを閉じます。

### コマンド

- 名前の規則（64文字まで、予約された接頭辞）、既定のタイムアウト30秒、最大600秒は公式と同じです。登録する`timeout_ms`には、5秒を足した値を書きます。
- 同時実行は4件までです。`device.guide`は枠の外ですぐに応答し、`id`のない呼び出しには応答しません。例外の中身は送りません。
- 引数は型を検証し、宣言した引数だけをハンドラーに渡します。結果は96 KiBまでです。
- コマンドが失敗したときの応答は、Linuxクライアントと同じ`{"ok":false,"error":"<文字列>"}`です。`error`には、`CommandFailure`のメッセージか、`"command failed"`などの決まった文が入ります。結果コードはMuseに送らず、アプリの`onCommandEvent`にだけ渡します。`CommandFailure`に`payload`を渡した場合は、応答に`payload`も入ります。
- 名前が48バイト、説明が300バイトを超えるコマンドも、Linuxクライアントと同じく登録します。Skillsの規則には合わないので、合うかどうかは`Command.followsSkillRules`で確かめられます。
- `device.skills`には、Skillsの規則どおり`{"v":1,"skills":[...]}`で応答します。

### 再接続（`GadgetService`）

- アクセストークンが3時間たったら、VMを問い合わせる前に更新します。更新に失敗したら5分待ちます。応答が欠けていたり読めなかったりした更新は、急ぎでも5分は再送しません。
- `fetch_vms`が401を返したら、一度だけ更新します。拒否が続くときは15秒以上待ちます。接続が401/403や登録の拒否で終わったときも同じです。
- 登録から30秒以上続いた接続が閉じたら、待ち時間を初期値に戻し、1秒後に再接続します。それ以外のときは、2秒から2倍ずつ増やして60秒まで待ちます。
- VMに届かないとき（502〜504）は、`POST /vm/wake`でVMを起こします。送るのは全VMを通して30秒に1回までで、401/403/404のあとは10分待ちます。
- ペアリングがないときは、30秒おきに確認します。

### 所有者のデータ

ペアリングの解除、Museからの拒否、トークンの失効、新しいペアリングのときに、前の所有者のファイルを消します。これは公式のLinuxクライアントの`KEEP_FILES`と同じ考え方です。このSDKでは、消すファイルをアプリが`GadgetStateStore`に渡します。

### 音声通話・映像通話

- 最初の2行（`call.start`と`capability.offer`）は公式と同じです。端末の種類と`screen:true`を送らないこと、準備完了の判定、準備前にマイクの音声を送らないこと、エラーの扱いも同じです。
- 24 kHzの形式と送信の速さ、溜まった音声を3倍速で送ることも同じです。再生、割り込み、`response.cancel`、半二重と遅延の補正も合わせています。遅延はAndroidの`AudioTimestamp`から測ります。
- 既定のタイムアウト（無音45秒、全体300秒）、ウェイクワードで始めた通話の5秒の`no_speech`、end-callの本文と受信の判定も同じです。
- 映像通話のmedia-endpointとJOIN、ICE、生存確認、PTとSSRC、キーフレームの要求の頻度、0.3秒の余韻、10秒の`media_lost`も同じです。

### クラッシュの報告

送る項目は`schema_version`、`kind`、`reason`（`unhandled_exception`か`unclean_exit`）、`consecutive_count`、`version`（31文字まで）、`uptime_seconds`、`fault.cause`です。`fault.cause`には例外のクラス名を入れ、表示可能なASCIIで47文字までにします。例外の本文、パス、引数は送りません。

報告は登録の応答のあとに1回送り、送れるまで保持します。

## 選べるもの

次の項目は、`GadgetService`の`ServicePolicy`で変更できます。既定は公式どおりです。

| 項目 | 公式（既定） | 変更したとき |
|---|---|---|
| 届かないVM | VMを起こす | 起こさずに、間隔をあけて確認する（`wakeUnreachableVm = false`） |
| `vm_state: SUSPENDED` | 読まない | そのVMには接続しない（`skipSuspendedVm = true`）。公式の文書とクライアントにはない項目だが、サーバーは送っている。2026-12-27に`fetch_vms`で`vm_state: RUNNING`を確認した。`SUSPENDED`はまだ確認していない |
| ネットワークがないとき | 接続を試して失敗し、待つ | 要求を出さずに待つ（`isNetworkAvailable`） |

ほかに、公式にない操作として、待ちを打ち切る`retryNow()`と、再接続する`reconnect()`があります。

## 名前

クラスとメソッドの名前は、公式のLinuxクライアントの名前をKotlinの書き方（キャメルケース）にしたものです。例は`VoiceCall`、`VideoCall`、`WakeAnswer`、`Pcm48To24`、`Backoff.nextDelay`、`LinkSession.streamRequest`、`CrashReports.watchRun`などです。次の名前は公式と違います。

| 公式 | このSDK | 理由 |
|---|---|---|
| `Service` | `GadgetService` | Androidの`Service`と紛らわしいため |
| `Outcome` | `LinkOutcome` | 何の結果かを名前で区別するため |
| `Reply` | `ChatReply` | 同上 |
| `PairingError`、`HTTPStatusError`など`…Error` | `PairingException`、`HttpStatusException`など`…Exception` | Kotlinでは例外を`…Exception`と名付けるため |
| `WavAudio.frames()`、`WakeWordInput.frames()` | `nextFrame()` | Pythonのジェネレーターを、1つずつ取り出す形にしたため |

## 違うもの

| 内容 | 公式 | このSDK | 理由 |
|---|---|---|---|
| クラッシュの報告 | 既定で送る（環境変数で止める） | 既定で送らない | 利用者が選んだときだけ送るため |
| `platform` | `"linux"` | `"android"` | 動いているOSに合わせるため |
| `device.skills` | Skillsの規則では応答する | 応答するが、`commands_v2`には載せない | 登録の大きさを倍にしないため |
| Wi-Fi設定のモード | すでに接続している前提 | `TOKENS_ONLY`と`CONFIGURE_WIFI`もある | Wi-Fiを設定するアプリのため |
| コマンドの`timeout_ms` | Linuxクライアントでは`system.run`だけが使う | 使わない（コマンドごとのタイムアウトを使う） | `system.run`を持たないため |

## 持たないもの

- `system.run`、`file.read`、`file.write`は持ちません。Museから端末のファイルやシェルを操作させないためです。
- Bluetoothだけで接続するガジェット向けのプロトコル（`mgcommands.h`）は扱いません。
- 公式のCLI、サービスの定義、端末ごとのUIは含みません。

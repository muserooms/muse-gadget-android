# 公式仕様との対応

この SDK が、[公式の仕様](protocol-spec.md)（[meta/muse-gadget-sdk](https://github.com/meta/muse-gadget-sdk) の commit `761f983`）とどこまで同じか、どこが違うかをまとめました。比べた相手は、公式の文書（`protocols/`）と、Wi-Fi で直接つなぐLinux の参照クライアント（`linux/src/musegadget/`）です。調べたのは 2026-12-27 です。

「同じ」は、公式の文書の決まり、または Linux クライアントの作りに合わせてあるものです。「選べる」は、既定では公式どおりで、アプリが変えられるものです。「違う」は、この SDK が公式と別の作りにしているものです。

## まとめ

| 分野 | 状態 |
|---|---|
| Bluetooth のセットアップとペアリング v5 | 同じ |
| トークンの更新と Muse API | 同じ |
| VM の選び方と VM を起こすこと | 同じ。起こすかどうかは選べる |
| 制御リンク（Noise、分割、登録） | 同じ |
| コマンド | 同じ。結果の形は Skills の決まりのほう |
| 接続の繰り返し（`GadgetService`） | 同じ。オフライン、休止中の VM の扱いは選べる |
| クラッシュの報告 | 送る中身は同じ。既定では送らない |
| 持ち主のデータの消去 | 同じ（アプリがファイルを渡す） |
| 音声通話・映像通話 | 同じ |
| ウェイクワード | 同じ（使うかどうかはアプリが決める） |
| 公式にないもの | `system.run`、`file.*` は持たない |

## 同じもの

### セットアップ

- Bluetooth の分割（`0xFE` の見出し、かけらの大きさ、組み立ての決まり）、ペアリング v5 の手順・transcript・鍵・暗号・時間切れ・コマンドの扱い。アドバタイズの中身（フラグ、セットアップのサービス UUID、製造者データ `FF FF <フラグ>`。名前はスキャン応答）。`wifi_failed` の理由（`reason`）。
- `device_info` の項目、node id の決まり、サーバーの許可リスト、`preferred_vm_id` の確かめ方、保存前の `fetch_vms` の確認、`pairing_confirmed` の `sdk_token`。

### トークンと API

- 更新の送り方、「届いたかもしれない」の判断（答えなし・3xx・4xx・503 だけを「届いていない」とする）、送る前の記録、401 での失効と `.pairing.held`。
- 同じ相手の中だけのリダイレクト、危険なルート証明書の確認。危険になった2つのルート証明書を通る接続は断り、引退した2つは警告だけ出す。

### 制御リンク

- `Noise_XX_25519_AESGCM_SHA256`、空のプロローグ、空の3番目のメッセージ、nonce の作り、分割の上限、GADGET=6、長さ付きの制御メッセージ、生存確認、1メッセージ 256 KB の上限、20 秒の ping と handshake。
- 暗号の準備の間にテキストのフレームが来たら失敗にし、準備のあとは無視する。受け取るメッセージは 128 KiB まで。
- `device_family:"gadget"`、`model_id` と `model_name` の確かめ方、guide の 4096 バイト。
- 登録の返事より前に届いたコマンドも実行する。解除の知らせ（`link.unpaired`、`node.unpaired`）で、すぐ解除してセッションを閉じる。

### コマンド

- 名前の決まり（64 文字まで、予約された頭の語）、既定の時間切れ 30 秒（登録には 5 秒足す）、最大 600 秒。
- 同時 4 件、`device.guide` は枠の外ですぐ返す、`id` のない呼び出しには答えない、例外の中身は送らない。
- 引数は型を確かめ、宣言したものだけを渡す。結果は 96 KiB まで。
- `device.skills` に `{"v":1,"skills":[...]}` で答える（Skills の決まり）。

### 接続の繰り返し（`GadgetService`）

- アクセストークンが 3 時間たったら、VM を問い合わせる前に更新する。失敗したら 5 分待つ。答えのない更新は急ぎでも 5 分は送り直さない。
- `fetch_vms` の 401 で一度だけ更新し、拒否が続くときや、接続が 401/403 や登録の拒否で終わったときは、15 秒以上待つ。
- 登録から 30 秒以上続いた接続が閉じたら、待ち時間を戻して 1 秒後につなぎ直す。それ以外は 2 秒から倍々で 60 秒まで。
- VM に届かない（502〜504）ときは `POST /vm/wake` で起こす（全 VM で 30 秒に 1 回まで、401/403/404 のあとは 10 分）。
- ペアリングがないときは 30 秒おきに見る。

### 持ち主のデータ

- 解除、Muse からの拒否、トークンの失効、新しいペアリングで、前の持ち主のファイルを消す（公式の Linux クライアントの `KEEP_FILES` の考え方）。この SDK では、アプリが `GadgetStateStore` に消すファイルを渡す。

### 音声通話・映像通話

- 最初の 2 行（`call.start` と `capability.offer`）、端末の種類と `screen:true` を送らないこと、準備完了の確かめ方、準備前にマイクの音を送らないこと、エラーの扱い。
- 24 kHz の形式と送る速さ、溜まった分を 3 倍速で送ること、再生と割り込みと `response.cancel`、半二重と遅れの補正（遅れは Android の `AudioTimestamp` から測る）。
- 無音 45 秒・全体 300 秒の既定、ウェイクワードで始めた通話の 5 秒の `no_speech`、end-call の本文と受け取りの判定。
- 映像通話の media-endpoint と JOIN、ICE、生存確認、PT と SSRC、キーフレームの要求の頻度、0.3 秒の余韻、10 秒の `media_lost`。

### クラッシュの報告

- 送る中身：`schema_version`、`kind`、`reason`（`unhandled_exception` か `unclean_exit`）、`consecutive_count`、`version`（31 文字まで）、`uptime_seconds`、`fault.cause`（例外のクラス名、表示できる ASCII の 47 文字まで）。例外の本文、パス、引数は送らない。
- 登録の返事のあとに 1 回送り、送れるまで持っておく。

## 選べるもの

`GadgetService` の `ServicePolicy` で変えられます。既定は公式どおりです。

| 項目 | 公式（既定） | 変えたとき |
|---|---|---|
| 届かない VM | 起こす | 起こさず、間をあけて見に行く（`wakeUnreachableVm = false`） |
| `vm_state: SUSPENDED` | 読まない | その VM にはつながない（`skipSuspendedVm = true`）。公式の文書とクライアントにはない項目だが、サーバーは送っている（2026-12-27 に `fetch_vms` で `vm_state: RUNNING` を確かめた。`SUSPENDED` はまだ見ていない） |
| ネットワークがないとき | 試して失敗し、待つ | 要求を出さずに待つ（`isNetworkAvailable`） |

ほかに、公式にない操作として、待ちを打ち切る `retryNow()` と、つなぎ直す `reconnect()` があります。

## 名前

クラスとメソッドの名前は、公式の Linux クライアントの名前を Kotlin の書き方（キャメルケース）にしたものにそろえています（`VoiceCall`、`VideoCall`、`WakeAnswer`、`Pcm48To24`、`Backoff.nextDelay`、`LinkSession.streamRequest`、`CrashReports.watchRun` など）。次のものは公式と違う名前のままです。

| 公式 | この SDK | 理由 |
|---|---|---|
| `Service` | `GadgetService` | Android の `Service` と紛らわしいため |
| `Outcome` | `LinkOutcome` | 何の結果かを名前で分けるため |
| `Reply` | `ChatReply` | 同上 |
| `PairingError`、`HTTPStatusError` など `…Error` | `PairingException`、`HttpStatusException` など `…Exception` | Kotlin では例外を `…Exception` と名付けるため |
| `WavAudio.frames()`、`WakeWordInput.frames()` | `nextFrame()` | Python のジェネレーターを、1つずつ取り出す形にしたため |

## 違うもの

| 内容 | 公式 | この SDK | 理由 |
|---|---|---|---|
| コマンドの失敗の形 | Linux クライアントは `{"ok":false,"error":"<文字列>"}` | `error:{code, message}`（Skills の決まりの形） | Muse に理由を機械的に伝えるため。アプリは独自のコードも使える |
| クラッシュの報告 | 既定で送る（環境変数で止める） | 既定で送らない | 利用者が選んだときだけ送るため |
| `platform` | `"linux"` | `"android"` | 動いている OS |
| 名前 48 バイト・説明 300 バイト | Skills の決まり | 合わなくても登録する（`Command.followsSkillRules` で確かめられる） | Linux クライアントも登録を止めない |
| `device.skills` | Skills の決まりでは答える | 答えるが、`commands_v2` には載せない | 登録を倍の大きさにしないため |
| Wi-Fi 設定のモード | すでにつながっている前提 | `TOKENS_ONLY` と `CONFIGURE_WIFI` もある | Wi-Fi を設定するアプリのため |
| コマンドの `timeout_ms` | Linux クライアントは `system.run` だけが使う | 使わない（コマンドごとの時間切れを使う） | `system.run` を持たないため |

## 持たないもの

- `system.run`、`file.read`、`file.write`：端末のファイルやシェルを Muse から触らせないため、持ちません。
- Bluetooth だけでつなぐガジェット向けのプロトコル（`mgcommands.h`）。
- 公式の CLI、サービスの定義、端末ごとの UI。

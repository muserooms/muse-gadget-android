# Muse Gadget SDK の仕様（Meta 公式から）

この SDK が実装している相手の仕様です。この SDK が公式とどこまで同じかは [conformance.md](conformance.md) にあります。

Meta が公開している [meta/muse-gadget-sdk](https://github.com/meta/muse-gadget-sdk)（Apache-2.0）をもとに、ガジェットが Muse とやりとりするときの決まりをまとめました。読んだのは 2026-12-26 時点の commit `761f983` です。

この SDK で作る Android のガジェットは、Linux の参照クライアント（`linux/src/musegadget/`）と同じく、**Wi-Fi で Muse に直接つなぐガジェット**です。この文書はその立場で関わる部分を詳しく書き、Bluetooth だけでつなぐ小型ガジェット向けの部分（`protocols/mgcommands.h`）は最後に概要だけ書きます。

「必須」と書いたものは、公式の文書が MUST としている決まりです。「Linux クライアントでは」と書いたものは、参照クライアントの作り方で、ほかの作り方も許されます。

出典は公式リポジトリの中の場所で書いています。`linux/…` は `linux/src/musegadget/` の下のファイルです。

---

## 1. 全体の流れ

1. **セットアップ**：スマホの Muse アプリが、Bluetooth（Link setup）でガジェットとペアリングし、端末用のトークンを渡す。
2. **VM を探す**：ガジェットは Muse の API に、自分のアカウントの VM（Muse の本体が動く場所）を問い合わせ、つなぐ VM を選ぶ。
3. **制御リンク**：VM に WebSocket で接続し、Noise で暗号化した通路を作る。`link.register` で自分を登録し、Muse から呼べるコマンドを伝える。
4. **コマンド**：Muse が `link.invoke` でコマンドを呼び、ガジェットが `link.result` で答える。
5. **会話**：音声通話は `/voice/realtime`、映像通話は RTC（UDP/TCP）で行う。終わったら必ず `/voice/end-call` を送る。

Muse アプリの「設定 > デバイス」で「コミュニティデバイスを許可」（開発者モード）をオンにすると、`MuseGadget` で始まる名前のガジェットが見えるようになります。ペアリングには SDK トークン（`mgst_…`）が必要です（README.md）。

---

## 2. セットアップ（Bluetooth の Link setup）

### 2.1 通り道

- サービス `7fdd3d1c-38ea-46cf-8b46-314ecf5f240c`
  - RX（スマホが書く）`4d593029-28a2-4a6e-a1f0-3c2d5e8f9b01`：write と write without response
  - TX（ガジェットが通知する）`d75dc4ca-7b2b-4e9c-8f0a-1d2e3f4a5b6c`：read と notify
  - 出典：protocols/README.md:50-57、linux/ble_server.py:54-56
- 分割の仕方：各かけらは `0xFE, 番号, 総数` で始まる。`0xFE` で始まらない packet は、それだけで1つのメッセージ。
  - かけらの大きさは min(MTU−3, 160) − 3。1メッセージ最大 255 かけら、8192 バイト。50 ms おきに送る。
  - 組み立ては番号順のみ。番号 0 か総数の変化でやり直し。総数 0、順番違い、大きすぎはリセット（linux/ble_framing.py:24-83）。
- 暗号化前のエラー（`error_encryption_required`、`error_pairing_invalid_hello`、`error_pairing_unavailable`、`error_pairing_decrypt`）は、分割せずにそのまま送る（linux/ble_setup.py:48-53）。
- アドバタイズ（Linux クライアント）：名前 `MuseGadget` + ランダムな MAC の下 6 桁（大文字、ハイフンなし）、サービス UUID、会社 ID 0xFFFF の製造者データ（フラグ 0x00）（linux/ble_server.py:125-135）。

### 2.2 ペアリング（community pairing v5）

- 定数：version 5、model `hatch_link`、suite `p256-hkdf-sha256-aes-gcm-v1`、`pairing_auth "none"`、epoch 0（linux/pairing.py:45-59）。
- `pairing_client_hello`：`version`、`pairing_auth`、`pairing_policy`、`mobile_pub`（P-256 の非圧縮点 65 バイト）、`mobile_nonce`（16 バイト）。base64url（パディングなし）で 4096 文字まで。違えば `error_pairing_invalid_hello`（linux/pairing.py:263-291）。
- `pairing_ready`：device_id、node_id、mac、model、firmware_version、auth、epoch、policy に、device_pub、device_nonce、transcript_hash、session_id を足して返す（linux/pairing.py:325-340）。
- transcript は `hatch-link-pairing-v5` で始まる 18 行。`confirm_timeout_seconds` を含む（`confirm_press` なら 60、`confirm_app` なら 0）（linux/pairing.py:113-156）。
- 鍵：salt = SHA-256(mobile_nonce‖device_nonce‖transcript_hash)。HKDF（info `hatch-link ble setup v1`）でセッションの秘密、そこから `mobile->device` と `device->mobile` の2本の鍵。session_id = SHA-256("hatch-link session id v1"‖hash‖ecdh) の先頭 16 バイト（linux/pairing.py:159-184）。
- 暗号化したメッセージ（`pairing_encrypted`）：AES-GCM。nonce は `向き,0,0,0‖カウンタ（8 バイト、ビッグエンディアン）`、AAD は `label|sid|m2d か d2m|カウンタ`。カウンタは順番どおりでなければ失敗。失敗したらセッションを消し、`error_pairing_decrypt` を送って 0.3 秒後に切る（linux/pairing.py:187-193、342-373）。
- 確認：最初の暗号メッセージは `{"action":"pairing_client_finished"}` でなければならない。
  - Linux クライアント（Wi-Fi ガジェット）は `confirm_app`：アプリ側の確認だけで成立し、`pairing_confirmed` を返す。
  - Bluetooth ガジェットは必ず `confirm_press`：本体のボタンを1回押して成立（protocols/README.md:307-342）。
  - `pairing_confirmed` には、ガジェットが持っていれば `sdk_token` を入れる（protocols/README.md:371-377）。
- 時間切れ：client_finished まで 60 秒、確認後 120 秒、設定の受け取り 120 秒（受け取り直すたびに延長）（linux/pairing.py:57-59）。
- コマンドの扱い：`get_device_info` はいつでも平文で可。hello に答えたあとは平文のコマンドを無視。大事な操作を平文で送ると `error_encryption_required`、確認前に暗号で送ると `error_pairing_confirm_required`。知らない操作は `error_unknown_action`、JSON が壊れていれば `error_invalid_command`（linux/ble_setup.py:185-223）。

### 2.3 `device_info`

- 項目：`type:"device_info"`、`node_id`（`gadget-` + 16進6桁）、`version`、`device_id`（`hatch-link:<mac>`）、`mac`、`model:"hatch_link"`（必ずこの値）、`pairing_protocol:5`、`pairing_auth`、`pairing_auth_epoch`、`pairing_policy`、`build_sha`、`network_ready`（linux/ble_setup.py:225-234）。
- `wifi`（`"required"`/`"optional"`/`"none"`、ない場合は required）、`mgcommands:1`、`wifi_auth` は、Bluetooth のガジェット用の項目。Linux クライアントは送らない（protocols/README.md:60-69）。

### 2.4 `provision_v2`（トークンなどの受け渡し）

- 必須：`access_token`、`refresh_token`、`token_type:"device"`。Linux クライアントは `ssid` と `password` も文字列であることを求めるが、すでにネットにつながっている前提なので使わない。足りなければ `error_missing_credentials`（linux/ble_setup.py:273-305）。
- サーバーの指定：`api_url`、`api_url_v2`、`noise_host` は、空か、決められた値（`https://api.muse.ai`、`https://hatch-api.meta.ai`、`hatch.metaaivm.com`）のどれかでなければならない。違えば何も適用せず `error_invalid_host`。API の根元に使うのは `api_url_v2` だけ（既定は api.muse.ai）（linux/server_hosts.py:34-58）。
- `preferred_vm_id`：1〜64 文字の表示できる ASCII（空白なし）。違う値は黙って無視（linux/ble_setup.py:88-104）。
- 状態の通知：`wifi_connecting` → `wifi_failed`（同じセッションでやり直せる）か `wifi_connected` → 確認 → `auth_ok`。確認の失敗は `auth_failed` か `error_storage` を送って 0.5 秒後に切る（linux/ble_setup.py:320-345）。
- Linux クライアントは保存する前に確かめる：`fetch_vms` が VM を1つ以上返さなければ `auth_failed`（linux/pair.py:105-111）。
- `wifi_failed` には理由（`reason`）を付けてよい：`not_found`、`wrong_password`、`unsupported_security`、`no_ip`、`timeout`、`muse_unreachable`。なければ普通の失敗として扱う（protocols/README.md:132-148）。
- 保存するもの：トークン、`token_type`、username、各 URL、noise_host、`access_token_saved_at`、`sdk_token_hint`（先頭 12 文字、記録には出さない）、`node_id`（同じ書き込みで）、`preferred_vm_id`（linux/pair.py:113-132）。

### 2.5 やり直し・解除

- Linux クライアントは、ペアリングがないとき、解除されたとき、読めないときだけセットアップを受け付ける。それ以外は `pair --force` が必要（linux/pair.py:163-170）。
- 新しいペアリングの前に、前の持ち主のファイルを消す（linux/config.py:453-458）。
- 解除（手元の操作、リンク上の `link.unpaired`/`node.unpaired`、トークンの失効）では、状態フォルダの中を、残すと決めたもの（識別情報、SDK トークン、実行記録、ロック）以外すべて消す。あとから増えたファイルも消える。解除されたペアリングには印を残し、再起動後に使い直さない（linux/config.py:44-53、569-588）。
- node id は、保存したものを書き換えない。id の記録がないペアリングは使わずにペアリングし直す。読めないときは、読めるまでトークンを送らない（protocols/README.md:239-273）。

---

## 3. トークン

- 更新：`POST {root}/device_token/refresh`、`Authorization: Bearer hatch_refresh:<refresh token>`、本文 `{"device_id": <node_id>, "sdk_token"?}`。答えは `payload` に包まれていることがある。アクセストークンは送らない（linux/muse_api.py:329-402）。
- 時期：アクセストークン（寿命 約 4 時間）が 3 時間たったら更新。`fetch_vms` が 401 を返したらすぐ更新。失敗したら 300 秒待つ（linux/service.py:78-83、420-457）。
- 1回きり：サーバーに届いたかもしれない更新は、送り直さない（受け付けるたびにトークンが替わり、サーバーは1つ前までしか受け付けないため）。届いていないと言えるのは、答えなし・3xx・4xx・503。答えのない更新は、急ぎでも 300 秒は送り直さない（linux/muse_api.py:353-361）。
- 記録：送る前に refresh token のハッシュを書き、替わったトークンは使う前にまとめて保存する（linux/service.py:162-216）。
- 更新で 401 が返ったら、ペアリングは失効。消すか、前の更新が途中で切れていた場合は `.pairing.held` に node id だけ残す（linux/service.py:885-897）。

---

## 4. Muse API

- `GET {root}/fetch_vms`：Bearer、`X-API-Version: 1.0.0`、User-Agent、15 秒で時間切れ。`vm_list[]` の `vm_ws_url`（か `vm_url`）、`vm_auth_token`、`vm_name`、`vm_id`、`default` を読む。本文に `error_title` か `backend_error_code` があれば失敗。休止中などの状態の項目は読んでいない（linux/muse_api.py:202-253）。
- `POST {root}/vm/wake`：本文 `{"vm_id"}`、10 秒で時間切れ（linux/muse_api.py:299-326）。
- リダイレクト：同じスキーム・ホスト・ポートの中だけ。GET はどのリダイレクトでも、POST は 307/308 だけ。最大 5 回。`Proxy-Authorization` は外す（linux/muse_api.py:99-149）。
- TLS：OS の信頼済み証明書を使う。Linux クライアントは、危険になった2つのルート証明書（emSign ECC G3、Comodo AAA）が信頼されていると起動しない。引退した2つは警告だけ（linux/tls.py:33-55）。

---

## 5. つなぐ VM の選び方

最初に当てはまったものを使います（protocols/README.md:170-191）。

1. デバイス鍵が結び付いている VM
2. `device.set_vm` で選ばれた VM
3. `preferred_vm_id`（`fetch_vms` の一覧にある間）
4. `default: true` の VM、なければ一覧の最初

デバイス鍵も `device.set_vm` もない Wi-Fi ガジェットでは、3 と 4 だけが当てはまります。セッションの id は `vm_id`、なければ vm_url のホスト名の最初の部分。VM の名前は id に使いません（linux/service.py:117-135）。

---

## 6. 制御リンク

### 6.1 接続

- 行き先：`wss://<noise_host>/v1/noise?vm_id=<vm_id>`（`&app_id=` を付けることもある）。`fetch_vms` の VM ごとの Bearer を `Authorization` に入れる。既定の noise host は `hatch.metaaivm.com`（linux/AGENTS.md:274-279）。
- 接続の答え：
  - 401/403：同じ Bearer で再試行せず、VM の情報を取り直す。
  - 502/503/504：VM に届かない（休止中）。`POST /vm/wake` を送る。全 VM で 30 秒に1回まで（linux/AGENTS.md:280-302）。
  - VM ごとの待ち：401/403/404 のあとは 10 分。429 か Retry-After 付きの 503 は 30 秒〜1 時間。待ち時間には最大 25 % の揺らぎを足す。
- Noise：`Noise_XX_25519_AESGCM_SHA256`。プロローグは空。毎回新しい静的鍵を作る。3番目のメッセージは空（Bearer で認証済みのため）。AES-GCM の nonce は 0 が 4 バイト + 64 ビットのカウンタ（linux/noise/noise_xx.py）。
- Linux クライアントの選択：handshake は 20 秒、WebSocket の ping は 20 秒おき（20 秒で時間切れ）、受け取るメッセージは 128 KiB まで、テキストのフレームは無視。

### 6.2 中の分け方

- 暗号文1つが `NoiseTransportFrame`（protobuf）1つ。1かけら最大 65489 バイト、256 かけら、組み立て中は 16 個まで、1つ 16 MiB まで、60 秒で破棄（linux/noise/framing.py:38-42）。
- サービス：DAEMON=0、GADGET=6。
- 制御の流れ：GADGET サービスに `POST /api/gadget/control` を開いたままにする。`/chat/stream`、`/voice/end-call` などは DAEMON サービス。
- 制御メッセージ：4 バイトのリトルエンディアンの長さ + JSON。長さ 0 は生存確認なので読み飛ばす。受け取りは 4 MiB まで（超えたら通路の誤り）。壊れた JSON は捨てる。
- **VM が受け付けるのは 1 メッセージ 256 KB まで**。`link.register` もこれに収める（linux/AGENTS.md:351-352）。

---

## 7. `link.register` と端末の説明

### 7.1 登録

- 形：`{"type":"req","id":<uuid4>,"method":"link.register","params":{…}}`。
- params：`node_id`、`display_name`、`platform`、`version`、`device_family`、`model_id`、`metadata.model_name`、`is_wakeup_supported:false`、`commands_v2`（linux/link_client.py:129-147）。
- 決まり（protocols/DEVICE.md）：
  - `device_family` は必ず `"gadget"`。
  - `model_id` は `[a-z0-9-]{1,64}`。機種を表し、変えない。`muse-` と `esp-link` で始まる名前は使えない。
  - `model_name` は 1〜128 文字の表示できる ASCII（`"` と `\` は不可）。
  - これらに合わない値は、クライアント側で断らなければならない。
- 返事：同じ `id` で `method` のないメッセージ。`error` か `ok:false` なら拒否。
- つなぎ直すたびに登録し直す。

### 7.2 コマンドの書き方（`commands_v2`）

- 名前ごとに `{description, required:{名前:{type, description}}, optional:{…}, timeout_ms?}`。type は string、integer、number、boolean、object、array。
- Skills の決まり（protocols/README.md:434-482）：名前は小文字の `<分野>.<動作>` で **48 バイトまで**、説明は **300 バイトまで**、`timeout_ms` の既定は 10000。Muse は説明を読むので、何をするか、値の範囲、何を返すかを書く。
- Linux クライアントの決まり：`system.`、`file.`、`device.`、`link.` で始まる名前は予約。時間切れは既定 30 秒、最大 600 秒。
- 特権のあるコマンドはないので、安全なものだけを載せる。

### 7.3 端末の説明（`device.guide`）

- 引数のない普通のコマンドとして `commands_v2` に載せる。返すのは `{"format":"markdown","guide":…}`、任意で `capabilities`（DEVICE.md:91-130）。
- **UTF-8 で 4096 バイトまで**。利用者や Muse の判断を上書きしない。権限を与えない。秘密を入れない（DEVICE.md:146-152）。
- 中身：何の端末か、何を表示するか、操作、困ったときの戻し方、限界、目的。セットアップやペアリングの話は入れない。
- コマンドごとの決まりはコマンドの説明に、複数のコマンドにまたがる決まりは guide に書く。
- 公式リポジトリに入れる guide はもっと厳しい（2048 バイト、汎用の内容）が、自分のガジェットの guide は 4096 バイトの制限だけ。

---

## 8. コマンドの呼び出し

- Muse から：`{"method":"link.invoke","id","command","params","timeout_ms"?}`。
- ガジェットから：`{"method":"link.result","id", …結果}`。
- 結果の形は、公式の中で2通りある。
  - Linux クライアント：`{"ok":true,"payload":{…}}` か `{"ok":false,"error":"<文字列>"}`（linux/AGENTS.md:544-547）。
  - Skills の決まり：`error:{code, message}`。code は `unknown_skill`、`invalid_params`、`busy`、`unsupported`、`failed`、`timeout`（protocols/README.md:465-469）。
- Linux クライアントの扱い：同時に 4 件まで。`device.guide` は枠の外ですぐ答える。`id` がなければ答えない。例外が出たら `"command failed"` とだけ返し、記録には例外の種類だけ残す。
- Linux クライアントの組み込みコマンド：`system.run`、`file.read`、`file.write`、`device.health`。出力は 1 本 96 KB まで。
- Wi-Fi ガジェットは `device.skills` に `{"v":1,"skills":[…],"manifest":…}` で答える、と Skills の決まりにある（Linux クライアントは未実装）。

---

## 9. 解除・チャット・会話の終了（リンク上）

- `{"event":"link.unpaired"}` か `node.unpaired` が来たら、Muse から外されたので、すぐ解除してセッションを閉じる。
- チャット：`POST /chat/stream`（`message`、`device_id`=node id、`output_modality`、任意で `session_id`）。答えは受け付けの印（`message_id`）だけ。

---

## 10. 再接続と VM の起こし方（Linux クライアント）

- 待ち時間は 2 秒から倍々で 60 秒まで。401/403 か拒否のあとは最低 15 秒。
- **登録してから 30 秒以上続いた**セッションが閉じたら、待ち時間を戻して 1 秒後につなぎ直す。
- ペアリングがないときは 30 秒おきに見る。
- VM に届かない（502/503/504）ときは、VM を起こす（`/vm/wake`）。

---

## 11. エラー報告（`link.error_report`）

- 形：`{"method":"link.error_report","report":{schema_version:1, kind:"crash", reason, consecutive_count(1以上), version?(1〜31文字), build_sha?, uptime_seconds?, fault?{address?, return_address?, cause?(1〜47文字), detail?(1〜95文字)}}}`。`id` なし、返事なし、全体で 512 バイト未満（ERROR_REPORT.md:29-54）。
- Linux クライアントの reason：`unhandled_exception`、`unclean_exit`。
- **必須（プライバシー）**：記録の中身、例外のメッセージ、パス、URL、引数や出力、ネットワークのデータ、識別子を入れない。cause と detail は、プログラム自身のソースにある文字列だけ（ERROR_REPORT.md:70-82）。
- 送り方：落ちた1回につき1回、登録の返事のあと。送れるまで持っておき、新しいものが来たら置き換える。Muse は1台につき1分に1件まで受け付ける。決まりに合わない項目がある報告は、丸ごと捨てられる。
- Linux クライアントは `MUSEGADGET_ERROR_REPORT=0` で止められる。

---

## 12. 音声通話

### 12.1 始め方

- Linux クライアントは通話ごとに、登録しない（`register_device=False`）音声用の Noise の通路を開く（app_id `hatch-web`）。
- 時間切れ：VM の問い合わせ 15 秒、通路の準備 35 秒、通話の準備 35 秒。
- `POST /voice/realtime?call_id=<uuid4>`、`Content-Type: application/x-ndjson; charset=utf-8`。
- 1行目：`{"type":"hatch.voice.call.start","call_id","device_id","call_media_type":"audio","proactive_greeting_enabled":false}`、任意で `thread_id`。
  - **必須**：端末の種類を名乗らない（`mcu-wearable` などは、話し始めの文を落とすため）。
  - **必須**：`screen:true` を送らない。画面のあるガジェットは、この項目を入れない。
- 2行目：`{"type":"hatch.voice.capability.offer","end_call_stop":1}`。ほかの機能を足したり、決まっていないイベントを作ったりしてはいけない。
- 準備完了：HTTP が成功し、`call_id` が一致して `session_id` が空でない `hatch.voice.session` が来たとき。`thread_id` を頼んだなら、返ってきたものと一致しなければならない。
  - **必須**：準備完了まで、マイクの音を送らない。
- エラー：準備完了前の `error`、または `code:"session_dead"` は致命的。それ以外は参考扱い（数えるだけで、文面は記録しない）。

### 12.2 音の形式

- 送る音：PCM16LE、モノラル、24 kHz、1フレーム 1〜960 サンプル（40 ms）。`input_audio_buffer.append`（base64 の `audio` と `send_timestamp_ms`）。
- 区切りは送らない。話の切れ目はサーバー側が判断する。送り終えたあとも、40 ms ごとに無音を送り続ける。
- 受け取る音：`continuous_audio_video.delta`（`audio/pcm`、24000 Hz、モノラル）か、古い形の `response.output_audio.delta`/`response.audio.delta`。1件 4 秒まで。再生待ちと未確定の返事は、それぞれ 5 秒まで。
- 送る速さは実時間に合わせる。ウェイクワードで溜まった分は 3 倍速で送る。

### 12.3 イベント

- `response.created/done/completed`、`response.output_audio_transcript.delta/done`：どれも通話を終わらせない。
- `hatch.voice.switch_input_hold {held}`：音を送るのを止める。
- `hatch.voice.turn_started`/`turn_settled`：会話のターンを追う。`async_handoffs_pending` で「考え中」を表す。
- 割り込み：`input_audio_buffer.speech_started` か、こちらからの割り込みで、再生を止めて古い返事を捨てる。こちらから割り込むときは `response.cancel {response_id}` を送る（1 秒で諦める）。
- `hatch.voice.input_suppressed`：今の発話が抑えられた印。
- 利用者の発話の文字起こし（`conversation.item.input_audio_transcription.completed`）：Linux クライアントは使わない。ESP32 のファームウェアは読む。
- 小声の特別扱いはない。声とみなすのは音量（RMS）が max(300, `mic_threshold`) 以上のとき。

### 12.4 半二重と遅れの補正

- Linux クライアントの既定は半二重（全二重は選択）。
- 再生中（RMS 300 以上の音が残っている間）は、マイクの音を送らない。再生が終わってからも、出力の遅れ + 0.2 秒 + 入力の遅れの間は止めておく。遅れはそれぞれ 2 秒まで。遅れの値は、音声デバイスが報告するものを使う。
- 止めている間の音は、あとで送らずに捨てる。

### 12.5 時間切れ（クライアントの選択）

- 無音：45 秒（ターンが進んでいる間は止まり、聞こえる再生で延びる）。通話全体：300 秒。
- ウェイクワードで始めた音声通話は、pre-roll のあと 5 秒間声がなければ `no_speech` で終える。
- 切る前の秒読みは、Linux クライアントにはない。
- Muse からの終了（`conversation.item.added` の `session_control`、`name:"stop"`）か、送り終えたときは、残りの音を最大 5.2 秒 + 出力の遅れだけ流してから終える。

### 12.6 終わり方

- **必須**：どの終わり方でも、`POST /voice/end-call` を送る。`call_id`、`call_started_at`、`call_ended_at`（ISO 形式、ミリ秒まで、終わりは始まりより後）、受け付けられた `thread_id`。
- 受け取られたとみなすのは、`ok`、`response.ok`、`response.result.ok` がすべて true のとき。後片付けは 10 秒まで。
- 確認できなかったとき：
  - Linux クライアント：後片付けの失敗として扱い、ウェイクワードの待ち受けに戻らない。
  - ESP32 のファームウェア：未確認の終了を1つ持ち、つなぎ直したときに同じ本文を送り直す（新しい通話の前、10 秒まで）。10 分の間に 3 回まで。4xx は送り直さない。それでも駄目なら接続を切る。

---

## 13. ウェイクワード

- **既定はオフ（利用者が選んでオンにする）**。モデルは「試験的」とされている。
- 検出は 16 kHz（24 kHz から変換）。感度は 低/標準/高 = 0/1/2。
- pre-roll：ウェイクワードを含む直前 1 秒（24 kHz）も Muse に送る。通話の準備中に溜められるのは 91 秒分で、溢れたら通話を失敗させる。
- 通話中は検出を止め、待ち受けに戻る前に検出器をリセットする。待ち時間や効果音はない。

---

## 14. 映像通話

- 準備：`GET /voice/calls/media-endpoint`（`host`、`port`、`vip_type`）、続いて `POST /voice/calls/join`（`payload_b64`、`call_id`、`call_media_type:"video"`、`device_id`、`proactive_greeting_enabled:false`、`enable_media_to_cosmos`、任意で `thread_id`）。端末の種類は名乗らない。
- JOIN の中身：Thrift Compact。クライアントが ICE の ufrag と password、SRTP の鍵（AES_CM_128_HMAC_SHA1_80、30 バイト）を作る。DTLS は使わない。
- 接続：ICE-lite。UDP と TCP（RFC 4571）を、知らされたアドレスと DNS のアドレスに同時に試し、最初に答えたものを使う。確認は 0.2 秒おき。生存確認は 4 秒おきで、30 秒なければ切れたとみなす。TCP の接続は 5 秒まで。
- 中身：音は Opus（PT 111、48 kHz、20 ms、VOIP、32 kbit/s）、映像は H.264（PT 127）。キーフレームの要求は 1 秒に 1 回まで。映像が止まっても通話は終わらない。
- 半二重：再生の終わり + 0.3 秒 + 入力の遅れまで、マイクの代わりに無音を送る。
- 10 秒届かなければ `media_lost`。全体 300 秒、無音 45 秒。どの終わり方でも end-call を送る。

---

## 15. Bluetooth だけでつなぐガジェット（概要）

ESP32、Zephyr、Beken の小型ガジェットは、スマホの Muse アプリと Bluetooth の独自プロトコル（`protocols/mgcommands.h`）で話します。この SDK は扱いませんが、仕様には次のものが入っています。

- GATT のサービス（Control と Data）、電池・機器情報・Nordic UART の標準サービス
- 押して話す、音の形式と再生、映像・UI・静止画の流し込み（UI.md、VIDEO.md）、タッチの戻し
- トークンの証明（token proof）、回復モード、デバイスセッション（スマホ経由で自分の VM セッションを持つ）、時計、振動、リンクの種類、オフラインのクリップ、古い形のスキル
- ピクセルのアバター（PIXEL_AVATAR.md）、ミラー（MIRROR.md）
- セットアップは必ず本体のボタンを1回押して確認する。アドバタイズのフラグの bit 1 は「Bluetooth のガジェット」を表す

---

## 16. 公式の Amazon Echo 用スキル

`skills/gadget-amazon-echo/SKILL.md` は、Linux の Home Link から、非公式の `alexa-remote-control` を使って Alexa の Echo スピーカーを操作するためのスキルです。読み上げ、音量、音楽、定型アクション、スマートホームの操作を扱います。決まりとして、機器は一覧の行で指定する、操作ごとにロックする、切り替え・定型アクション・Bluetooth の前に確認する、買い物と Drop In はしない、などがあります。

Android の上でガジェットを動かす話ではないので、この SDK には関係しません。

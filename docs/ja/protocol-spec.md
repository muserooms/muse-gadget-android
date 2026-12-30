# Muse Gadget SDKの仕様（Meta公式）

この文書は、Meta公式のMuse Gadget SDKが定める通信の規則をまとめたものです。このSDKは、この仕様に沿って実装しています。公式とどこまで一致するかは[conformance.md](conformance.md)に書いています。

もとにしたのは、Metaが公開している[meta/muse-gadget-sdk](https://github.com/meta/muse-gadget-sdk)（Apache-2.0）の、2026-12-29時点のコミット`b09e6df`です。ガジェットがMuseと通信するときの規則を中心にまとめました。

このSDKで作るAndroidのガジェットは、Wi-FiでMuseに直接接続します。Linuxの参照クライアント（`linux/src/musegadget/`）と同じ種類のガジェットです。そのため、この文書はこの種類のガジェットに関わる部分を詳しく書きます。Bluetoothだけで接続する小型ガジェット向けの仕様（`protocols/mgcommands.h`）は、最後の章で概要だけを紹介します。

「必須」と書いた項目は、公式の文書がMUSTと定めている規則です。「Linuxクライアントでは」と書いた項目は参照クライアントでの実装例で、ほかの実装も認められています。

出典は、公式リポジトリ内のパスで示します。`linux/…`は`linux/src/musegadget/`の下のファイルを指します。

---

## 1. 全体の流れ

1. セットアップ：スマホのMuseアプリが、Bluetooth（Link setup）でガジェットとペアリングし、端末用のトークンを渡します。
2. VMの検索：ガジェットはMuseのAPIに、自分のアカウントのVMを問い合わせます。VMは、Museの本体が動く場所です。ガジェットは、返ってきたVMの中から接続先を選びます。
3. 制御リンク：ガジェットはVMにWebSocketで接続し、Noiseで暗号化したチャネルを確立します。続いて`link.register`で自分を登録し、Museから呼べるコマンドを伝えます。
4. コマンド：Museが`link.invoke`でコマンドを呼び出し、ガジェットが`link.result`で結果を返します。
5. 会話：音声通話には`/voice/realtime`を、映像通話にはRTC（UDP/TCP）を使います。通話が終わったら、ガジェットは必ず`/voice/end-call`を送ります。

Museアプリの「設定 > デバイス」で「コミュニティデバイスを許可」（開発者モード）をオンにすると、`MuseGadget`で始まる名前のガジェットが表示されます。ペアリングにはSDKトークン（`mgst_…`）が必要です（README.md）。

---

## 2. セットアップ（BluetoothのLink setup）

### 2.1 GATTサービスとフラグメント

セットアップ用のサービスのUUIDは`7fdd3d1c-38ea-46cf-8b46-314ecf5f240c`です（protocols/README.md:50-57、linux/ble_server.py:54-56）。

| キャラクタリスティック | UUID | 方向 | プロパティ |
|---|---|---|---|
| RX | `4d593029-28a2-4a6e-a1f0-3c2d5e8f9b01` | スマホが書き込む | write、write without response |
| TX | `d75dc4ca-7b2b-4e9c-8f0a-1d2e3f4a5b6c` | ガジェットが通知する | read、notify |

長いメッセージは、フラグメントに分けて送ります。各フラグメントは`0xFE, 番号, 総数`で始まります。`0xFE`で始まらないパケットは、それだけで1つのメッセージです。

フラグメントのサイズは、min(MTU−3, 160) − 3です。1つのメッセージは、最大255フラグメント、8192バイトまでです。フラグメントは50 msおきに送ります。受信側は、番号順に届いたフラグメントだけを再構成します。番号0のフラグメントが届くか、総数が変わったら、再構成を最初からやり直します。総数が0のとき、順番が違うとき、サイズを超えたときは、受信の状態をリセットします（linux/ble_framing.py:24-83）。

暗号化を始める前のエラー（`error_encryption_required`、`error_pairing_invalid_hello`、`error_pairing_unavailable`、`error_pairing_decrypt`）は、フラグメントに分けずにそのまま送ります（linux/ble_setup.py:48-53）。

Linuxクライアントのアドバタイズには、名前、サービスUUID、製造者データが入ります。名前は、`MuseGadget`のあとに、ランダムなMACアドレスの下6桁（大文字、ハイフンなし）を付けたものです。製造者データは、会社IDが0xFFFF、フラグが0x00です（linux/ble_server.py:125-135）。

### 2.2 ペアリング（community pairing v5）

- 使う定数は、version 5、model `hatch_link`、suite `p256-hkdf-sha256-aes-gcm-v1`、`pairing_auth "none"`、epoch 0です（linux/pairing.py:45-59）。
- スマホが送る`pairing_client_hello`には、`version`、`pairing_auth`、`pairing_policy`、`mobile_pub`（P-256の非圧縮点、65バイト）、`mobile_nonce`（16バイト）が入ります。鍵とnonceはbase64url（パディングなし）で書き、それぞれ4096文字までです。条件に合わなければ、ガジェットは`error_pairing_invalid_hello`を返します（linux/pairing.py:263-291）。
- ガジェットは`pairing_ready`で応答します。中身は、device_id、node_id、mac、model、firmware_version、auth、epoch、policyと、device_pub、device_nonce、transcript_hash、session_idです（linux/pairing.py:325-340）。
- トランスクリプトは、`hatch-link-pairing-v5`で始まる18行のテキストです。この中に`confirm_timeout_seconds`も入ります。値は、`confirm_press`のとき60、`confirm_app`のとき0です（linux/pairing.py:113-156）。
- 鍵は次の手順で導出します。まず、saltをSHA-256(mobile_nonce‖device_nonce‖transcript_hash)とし、HKDF（info `hatch-link ble setup v1`）でセッションの鍵素材を作ります。そこから、`mobile->device`と`device->mobile`の2本の鍵を導出します。session_idは、SHA-256("hatch-link session id v1"‖hash‖ecdh)の先頭16バイトです（linux/pairing.py:159-184）。
- 暗号化したメッセージ（`pairing_encrypted`）には、AES-GCMを使います。nonceは`向き,0,0,0‖カウンタ（8バイト、ビッグエンディアン）`です。AADは`label|sid|<向き>|カウンタ`で、`<向き>`は`m2d`か`d2m`です。カウンタが順番どおりでないと、復号に失敗します。復号に失敗したら、ガジェットはセッションを消し、`error_pairing_decrypt`を送って0.3秒後に切断します（linux/pairing.py:187-193、342-373）。
- 最初の暗号化メッセージは、`{"action":"pairing_client_finished"}`でなければなりません。そのあとの確認の方法は、ガジェットの種類で決まります（protocols/README.md:307-342）。
  - Linuxクライアント（Wi-Fiガジェット）は`confirm_app`を使います。アプリ側の確認だけで成立し、ガジェットは`pairing_confirmed`を返します。
  - Bluetoothガジェットは、必ず`confirm_press`を使います。本体のボタンを1回押すと成立します。
- ガジェットは、`sdk_token`を持っていれば`pairing_confirmed`に入れます（protocols/README.md:371-377）。
- タイムアウトは3つあります。client_finishedを受け取るまでが60秒、確認のあとが120秒、設定の受信が120秒です。設定の受信のタイムアウトは、受信し直すたびに延長します（linux/pairing.py:57-59）。
- ガジェットは`get_device_info`を、いつでも平文で受け付けます。helloに応答したあとは、`get_device_info`以外の平文のコマンドを無視します。helloの前に重要な操作（`wifi_scan`、`provision_v2`など）が平文で届いたら、`error_encryption_required`を返します。重要な操作が暗号化されて届いても、ペアリングの確認の前なら`error_pairing_confirm_required`を返します。未知の操作には`error_unknown_action`を、壊れたJSONには`error_invalid_command`を返します（linux/ble_setup.py:185-223）。

### 2.3 `device_info`

`device_info`には、次の項目が入ります（linux/ble_setup.py:225-234）。`type:"device_info"`、`node_id`（`gadget-`と16進6桁）、`version`、`device_id`（`hatch-link:<mac>`）、`mac`、`model:"hatch_link"`（必ずこの値）、`pairing_protocol:5`、`pairing_auth`、`pairing_auth_epoch`、`pairing_policy`、`build_sha`、`network_ready`です。

`wifi`、`mgcommands:1`、`wifi_auth`はBluetoothガジェット用の項目なので、Linuxクライアントは送りません。`wifi`の値は`"required"`/`"optional"`/`"none"`のどれかです。この項目がなければ、requiredとして扱います（protocols/README.md:60-69）。

### 2.4 `provision_v2`（トークンなどの受け渡し）

- 必須の項目は、`access_token`、`refresh_token`、`token_type:"device"`です。Linuxクライアントは、`ssid`と`password`も文字列であることを求めます。ただし、すでにネットワークに接続している前提なので、この2つの値は使いません。項目が足りなければ、`error_missing_credentials`を返します（linux/ble_setup.py:273-305）。
- 接続先のサーバーを指定する`api_url`、`api_url_v2`、`noise_host`は、空か、決められた値（`https://api.muse.ai`、`https://hatch-api.meta.ai`、`hatch.metaaivm.com`）のどれかでなければなりません。違う値があれば、ガジェットは何も適用せずに`error_invalid_host`を返します。APIのルートに使うのは`api_url_v2`だけで、既定値はapi.muse.aiです（linux/server_hosts.py:34-58）。
- `preferred_vm_id`は、1〜64文字の印字可能なASCII文字（空白なし）です。条件に合わない値は、何も通知せずに無視します（linux/ble_setup.py:88-104）。
- ガジェットは、進み具合を状態として通知します。まず`wifi_connecting`、次に`wifi_failed`か`wifi_connected`、確認が済んだら`auth_ok`です。`wifi_failed`のあとは、同じセッションのままやり直せます。確認に失敗したら、`auth_failed`か`error_storage`を送り、0.5秒後に切断します（linux/ble_setup.py:320-345）。
- Linuxクライアントは、受け取った内容を保存する前に`fetch_vms`を呼びます。VMが1つも返らなければ、`auth_failed`にします（linux/pair.py:105-111）。
- `wifi_failed`には、理由（`reason`）を付けられます。値は、`not_found`、`wrong_password`、`unsupported_security`、`no_ip`、`timeout`、`muse_unreachable`のどれかです。理由がなければ、通常の失敗として扱います（protocols/README.md:132-148）。
- Linuxクライアントが保存するのは、トークン、`token_type`、username、各URL、noise_host、`access_token_saved_at`、`sdk_token_hint`、`node_id`、`preferred_vm_id`です。`sdk_token_hint`は先頭12文字で、ログには出しません。`node_id`も同じ書き込みで保存します（linux/pair.py:113-132）。

### 2.5 再ペアリングと解除

Linuxクライアントがセットアップを受け付けるのは、ペアリングがないとき、解除されたとき、保存したペアリングを読めないときだけです。それ以外のときにセットアップするには、`pair --force`が必要です（linux/pair.py:163-170）。新しくペアリングする前に、前の所有者のファイルを消します（linux/config.py:453-458）。

ペアリングを解除するきっかけは3つです。ガジェット側での操作、リンク上で受け取る`link.unpaired`/`node.unpaired`、トークンの失効です。解除すると、状態フォルダの中身を、残すと決めたもの以外すべて消します。残すのは識別情報、SDKトークン、実行記録、ロックで、あとから増えたファイルも消します。解除したペアリングには印を付け、再起動したあとに再び使わないようにします（linux/config.py:44-53、569-588）。

ガジェットは、保存したnode idを書き換えません。idが記録されていないペアリングは使わずに、ペアリングし直します。保存したペアリングを読めないときは、読めるようになるまでトークンを送りません（protocols/README.md:239-273）。

---

## 3. トークン

トークンの更新は、`POST {root}/device_token/refresh`で行います。ヘッダーは`Authorization: Bearer hatch_refresh:<refresh token>`、本文は`{"device_id": <node_id>, "sdk_token"?}`です。応答は、`payload`に包まれていることがあります。この要求には、アクセストークンを付けません（linux/muse_api.py:329-402）。

アクセストークンの寿命は約4時間で、ガジェットは3時間たったら更新します。`fetch_vms`が401を返したときは、すぐに更新します。更新に失敗したら、300秒待ちます（linux/service.py:78-83、420-457）。

サーバーに届いた可能性のある更新要求は、再送しません。サーバーは更新を受け付けるたびにトークンを新しくし、1つ前のトークンまでしか受け付けないためです。届いていないと判断できるのは、要求がAPIまで届かなかったときと、応答が3xx、4xx、503のときです。応答が欠けていたり読めなかったりした場合は、急ぎの更新でも300秒は再送しません（linux/muse_api.py:353-361）。

ガジェットは、更新要求を送る前に、リフレッシュトークンのハッシュを記録します。新しいトークンを受け取ったら、使い始める前にまとめて保存します（linux/service.py:162-216）。

更新に401が返ったら、ペアリングは失効しています。ガジェットはペアリングを消します。ただし、前の更新が途中で切れていた場合は、`.pairing.held`にnode idだけを残します（linux/service.py:885-897）。

---

## 4. Muse API

- `GET {root}/fetch_vms`には、Bearer、`X-API-Version: 1.0.0`、User-Agentを付けます。タイムアウトは15秒です。応答の`vm_list[]`からは、`vm_ws_url`（または`vm_url`）、`vm_auth_token`、`vm_name`、`vm_id`、`default`を読みます。本文に`error_title`か`backend_error_code`があれば、失敗として扱います。休止中かどうかなど、VMの状態を示す項目は読みません（linux/muse_api.py:202-253）。
- `POST {root}/vm/wake`の本文は`{"vm_id"}`で、タイムアウトは10秒です（linux/muse_api.py:299-326）。
- リダイレクトをたどるのは、スキーム、ホスト、ポートが同じ場合だけです。GETはどのリダイレクトもたどり、POSTは307/308だけをたどります。たどるのは最大5回までで、そのとき`Proxy-Authorization`を外します（linux/muse_api.py:99-149）。
- TLSの検証には、OSが信頼している証明書を使います。中間証明書の秘密鍵が漏えいした2つのルート証明書（emSign ECC G3、Comodo AAA）のどちらかをOSが信頼していると、Linuxクライアントは起動しません。廃止された2つのルート証明書については、警告を出すだけです（linux/tls.py:33-55）。

---

## 5. 接続するVMの選び方

ガジェットは次の順に調べ、最初に当てはまったVMを使います（protocols/README.md:170-191）。

1. デバイス鍵が結び付いているVM
2. `device.set_vm`で選ばれたVM
3. `preferred_vm_id`で指定したVM（`fetch_vms`の一覧にある場合）
4. `default: true`のVM。なければ一覧の最初のVM

デバイス鍵も`device.set_vm`もないWi-Fiガジェットでは、3と4だけが当てはまります。セッションのidには`vm_id`を使い、`vm_id`がなければvm_urlのホスト名の最初の部分を使います。VMの名前はidに使いません（linux/service.py:117-135）。

---

## 6. 制御リンク

### 6.1 接続

接続先は`wss://<noise_host>/v1/noise?vm_id=<vm_id>`で、`&app_id=`を付けることもあります。`Authorization`には、`fetch_vms`で得たVMごとのBearerを入れます。noise hostの既定値は`hatch.metaaivm.com`です（linux/AGENTS.md:274-279）。

接続時のHTTP応答は、次のように扱います（linux/AGENTS.md:280-302）。

| 応答 | 扱い |
|---|---|
| 401/403 | 同じBearerでは再試行せず、VMの情報を取り直します。 |
| 502/503/504 | VMに届かない状態（休止中）です。`POST /vm/wake`を送ります。送るのは、全VMを合わせて30秒に1回までです。 |

VMごとの待ち時間は、401/403/404のあとは10分、429かRetry-After付きの503のあとは30秒〜1時間です。待ち時間には、最大25%のジッターを加えます。

Noiseのパターンは`Noise_XX_25519_AESGCM_SHA256`です。プロローグは空で、静的鍵は接続のたびに新しく作ります。3番目のメッセージは空です。Bearerですでに認証しているためです。AES-GCMのnonceは、4バイトの0と64ビットのカウンタを並べたものです（linux/noise/noise_xx.py）。

次の値は、Linuxクライアントが独自に決めたものです。ハンドシェイクのタイムアウトは20秒です。WebSocketのpingは20秒おきに送り、20秒でタイムアウトします。受信するメッセージは128 KiBまでで、テキストフレームは無視します。

### 6.2 フレームとサービス

- 暗号文1つが、`NoiseTransportFrame`（protobuf）1つに対応します。フラグメントは1つ最大65489バイトで、1つのメッセージは最大256フラグメントです。再構成中のメッセージは16個まで、1つ16 MiBまでで、60秒たったものは破棄します（linux/noise/framing.py:38-42）。
- サービス番号は、DAEMONが0、GADGETが6です。
- ガジェットは制御用に、GADGETサービスで`POST /api/gadget/control`を開いたままにします。`/chat/stream`や`/voice/end-call`などには、DAEMONサービスを使います。
- 制御メッセージは、4バイトのリトルエンディアンの長さのあとに、JSONを続けたものです。長さ0のメッセージはキープアライブなので、読み飛ばします。受信できるのは4 MiBまでで、超えたらチャネルのエラーとして扱います。壊れたJSONは捨てます。
- VMが受け付けるメッセージは、1つ256 KBまでです。`link.register`もこのサイズに収めます（linux/AGENTS.md:351-352）。

---

## 7. `link.register`と端末のガイド

### 7.1 登録

登録の要求は`{"type":"req","id":<uuid4>,"method":"link.register","params":{…}}`です。paramsには、`node_id`、`display_name`、`platform`、`version`、`device_family`、`model_id`、`metadata.model_name`、`is_wakeup_supported:false`、`commands_v2`が入ります（linux/link_client.py:129-147）。

protocols/DEVICE.mdは、これらの値について次の規則を定めています。

- `device_family`は、必ず`"gadget"`にします。
- `model_id`は`[a-z0-9-]{1,64}`です。機種を表す値なので、あとから変えません。`muse-`と`esp-link`で始まる値は使えません。
- `model_name`は、1〜128文字の印字可能なASCII文字です。ただし、`"`と`\`は使えません。
- クライアントは、これらの規則に合わない値を拒否しなければなりません。

登録の応答は、要求と同じ`id`を持ち、`method`を持たないメッセージです。応答に`error`があるか、`ok:false`なら、登録は拒否されています。ガジェットは、再接続するたびに登録し直します。

### 7.2 コマンドの定義（`commands_v2`）

- コマンドは、コマンド名ごとに`{description, required:{名前:{type, description}}, optional:{…}, timeout_ms?}`の形で定義します。typeは、string、integer、number、boolean、object、arrayのどれかです。
- Skillsの規則（protocols/README.md:434-482）では、コマンド名は小文字の`<分野>.<動作>`で48バイトまで、説明は300バイトまでです。`timeout_ms`の既定値は10000です。説明はMuseが読むので、処理の内容、値の範囲、戻り値を書きます。
- Linuxクライアントの規則では、`system.`、`file.`、`device.`、`link.`で始まる名前は予約済みです。タイムアウトの既定値は30秒、最大値は600秒です。
- コマンドに特権を付ける仕組みはないので、安全なコマンドだけを登録します。

### 7.3 端末のガイド（`device.guide`）

`device.guide`は、引数のない普通のコマンドとして`commands_v2`に登録します。戻り値は`{"format":"markdown","guide":…}`です。`capabilities`を加えることもできます（DEVICE.md:91-130）。

guideは、UTF-8で4096バイトまでです。利用者やMuseの判断を上書きする内容、権限を与える内容、秘密の情報は入れません（DEVICE.md:146-152）。

guideには、どんな端末か、何を表示するか、操作方法、困ったときに元に戻す方法、制限、目的を書きます。セットアップやペアリングの説明は入れません。1つのコマンドだけに関わる規則はそのコマンドの説明に書き、複数のコマンドにまたがる規則はguideに書きます。

公式リポジトリに収録するguideには、さらに厳しい条件（2048バイト、汎用的な内容）があります。自分のガジェットのguideに適用されるのは、4096バイトの制限だけです。

---

## 8. コマンドの呼び出し

Museは、`{"method":"link.invoke","id","command","params","timeout_ms"?}`でコマンドを呼び出します。ガジェットは、`{"method":"link.result","id", …結果}`で結果を返します。

結果の形は、公式の中でも2通りあります。

- Linuxクライアントは、`{"ok":true,"payload":{…}}`か`{"ok":false,"error":"<文字列>"}`を返します（linux/AGENTS.md:544-547）。
- Skillsの規則では、エラーを`error:{code, message}`で返します。codeは、`unknown_skill`、`invalid_params`、`busy`、`unsupported`、`failed`、`timeout`のどれかです（protocols/README.md:465-469）。

Linuxクライアントが同時に実行するコマンドは、4件までです。`device.guide`はこの上限とは別に扱い、すぐに応答します。`id`のない呼び出しには応答しません。コマンドで例外が出たら、`"command failed"`だけを返し、ログには例外の種類だけを残します。

Linuxクライアントの組み込みコマンドは、`system.run`、`file.read`、`file.write`、`device.health`です。標準出力と標準エラー出力は、それぞれ96 KBで切り詰めます。

Skillsの規則では、Wi-Fiガジェットは`device.skills`に`{"v":1,"skills":[…],"manifest":…}`で応答します。Linuxクライアントは、このコマンドを実装していません。

---

## 9. 解除とチャット（リンク上）

`{"event":"link.unpaired"}`か`node.unpaired`を受信したら、そのガジェットはMuseから外されています。ガジェットはすぐにペアリングを解除し、セッションを閉じます。

チャットのメッセージは、`POST /chat/stream`で送ります。本文には`message`、`device_id`（node id）、`output_modality`を入れ、`session_id`を加えることもできます。応答に入るのは、受け付けたことを示す`message_id`だけです。

---

## 10. 再接続とVMのwake（Linuxクライアント）

- 再接続の待ち時間は2秒から始め、2倍ずつ増やして、最大60秒にします。登録が認証エラーか403で拒否されたあとと、更新したトークンも拒否されたあとは、少なくとも15秒待ちます。
- 登録してから30秒以上続いたセッションが閉じたら、待ち時間を初期値に戻し、1秒後に再接続します。
- ペアリングがないときは、30秒おきに確認します。
- VMに届かないとき（502/503/504）は、`/vm/wake`でVMを起動します。

---

## 11. エラー報告（`link.error_report`）

報告の形式は`{"method":"link.error_report","report":{schema_version:1, kind:"crash", reason, consecutive_count(1以上), version?(1〜31文字), build_sha?, uptime_seconds?, fault?{address?, return_address?, cause?(1〜47文字), detail?(1〜95文字)}}}`です。`id`は付けず、応答もありません。報告全体は512バイト未満にします（ERROR_REPORT.md:29-54）。Linuxクライアントが使うreasonは、`unhandled_exception`か`unclean_exit`です。

プライバシーを守るため、報告には、ログの内容、例外のメッセージ、パス、URL、引数や出力、ネットワークのデータ、識別子を入れません（必須）。causeとdetailには、プログラム自身のソースコードにある文字列だけを使います（ERROR_REPORT.md:70-82）。

報告は、クラッシュ1回につき1回、登録の応答を受け取ったあとに送ります。ガジェットは、送れるまで報告を保持し、新しい報告ができたら置き換えます。Museが受け付けるのは、1台につき1分に1件までです。規則に合わない項目が1つでもあると、報告全体が破棄されます。

Linuxクライアントでは、`MUSEGADGET_ERROR_REPORT=0`で送信を止められます。

---

## 12. 音声通話

### 12.1 通話の開始

Linuxクライアントは、通話のたびに音声用のNoiseチャネルを開きます。このチャネルでは登録をしません（`register_device=False`）。app_idは`hatch-web`です。タイムアウトは、VMの問い合わせが15秒、チャネルの準備が35秒、通話の準備が35秒です。

通話は、`POST /voice/realtime?call_id=<uuid4>`で始めます。`Content-Type`は`application/x-ndjson; charset=utf-8`です。

本文の1行目は`{"type":"hatch.voice.call.start","call_id","device_id","call_media_type":"audio","proactive_greeting_enabled":false}`です。`proactive_greeting_enabled`は`true`にもできます（ESP32のSDKでは通話の開始の引数です）。そのときはMuseが先に話します。`thread_id`を加えることもできます。

- 端末の種類は名乗りません（必須）。`mcu-wearable`などを名乗ると、話し始めの言葉が抜け落ちるためです。
- `screen:true`は送りません（必須）。画面のあるガジェットでは、この項目を入れません。画面のないガジェットは`screen:false`を送ります（DEVICE.md:82）。

2行目は`{"type":"hatch.voice.capability.offer","end_call_stop":1}`です。ほかの機能を追加したり、仕様にないイベントを作ったりしてはいけません。

HTTPの要求が成功し、`hatch.voice.session`を受信したら、準備ができたとみなします。このメッセージは、`call_id`が一致し、`session_id`が空でないものでなければなりません。`thread_id`を指定した場合は、返ってきた値も一致しなければなりません。準備ができるまで、マイクの音声は送りません（必須）。

準備ができる前に届いた`error`と、`code:"session_dead"`のエラーは致命的です。それ以外のエラーは参考として件数を数えるだけで、本文はログに残しません。

### 12.2 音声の形式

- 送る音声は、PCM16LE、モノラル、24 kHzです。1フレームは1〜960サンプル（40 ms）です。音声は`input_audio_buffer.append`で送り、base64の`audio`と`send_timestamp_ms`を入れます。
- ガジェットは発話の区切りを送りません。区切りはサーバーが判断します。音声を送り終えたあとも、40 msごとに無音を送り続けます。
- 受け取る音声は、`continuous_audio_video.delta`（`audio/pcm`、24000 Hz、モノラル）です。古い形式の`response.output_audio.delta`/`response.audio.delta`も届きます。1件は4秒までです。再生を待っている音声と、確定していない応答は、それぞれ5秒までです。
- 送る速さは実時間に合わせます。ただし、ウェイクワードの検出中に溜まった音声は、3倍速で送ります。

### 12.3 イベント

- `response.created/done/completed`や`response.output_audio_transcript.delta/done`を受け取っても、通話は終えません。
- `hatch.voice.switch_input_hold {held}`を受け取ったら、音声の送信を止めます。
- `hatch.voice.turn_started`/`turn_settled`で、会話のターンを追います。「考え中」の表示には、`async_handoffs_pending`を使います。
- 割り込みは、`input_audio_buffer.speech_started`を受け取ったときか、ガジェット側の操作で起きます。どちらの場合も、ガジェットは再生を止め、古い応答を捨てます。ガジェット側から割り込むときは、`response.cancel {response_id}`を送ります。送信が1秒たっても終わらなければ、取り消しをあきらめます。
- `hatch.voice.input_suppressed`は、今の発話が抑制されたことを表します。
- 利用者の発話の文字起こし（`conversation.item.input_audio_transcription.completed`）を、Linuxクライアントは使いません。ESP32のファームウェアは読みます。
- 小さな声を特別に扱う処理はありません。音量（RMS）がmax(300, `mic_threshold`)以上なら、声とみなします。

### 12.4 半二重と遅延の補正

Linuxクライアントは、既定では半二重で動きます。全二重も選べます。

再生中は、マイクの音声を送りません。ここでいう再生中とは、RMS 300以上の音が残っている間です。再生が終わったあとも、出力の遅延、0.2秒、入力の遅延を足した時間は、送信を止めます。それぞれの遅延には音声デバイスが報告する値を使い、上限は2秒です。止めている間のマイクの音声は、あとから送らずに捨てます。

### 12.5 タイムアウト（クライアントが決める値）

- 無音のタイムアウトは45秒です。このタイマーは、ターンが進んでいる間は止まり、聞こえる音を再生すると延長されます。通話全体のタイムアウトは300秒です。
- ウェイクワードで始めた音声通話は、プリロールのあと5秒間声がなければ、`no_speech`で終了します。
- Linuxクライアントには、切断前のカウントダウンはありません。
- Museが終了を指示したとき（`conversation.item.added`の`session_control`、`name:"stop"`）と、ガジェットが送信を終えたときは、残りの音声を再生してから通話を終えます。再生するのは、最大5.2秒に出力の遅延を足した時間です。

### 12.6 通話の終了

どの終わり方でも、ガジェットは`POST /voice/end-call`を送ります（必須）。本文は、`call_id`、`call_started_at`、`call_ended_at`と、受け付けられた`thread_id`です。時刻はミリ秒まで含むISO形式で書き、終了時刻は開始時刻より後にします。

応答がHTTP 2xxで、本文の`ok`と`result.ok`がどちらもtrueなら、サーバーが受信したとみなします。終了処理にかける時間は10秒までです。

受信を確認できなかったときの扱いは、次のとおりです。

- Linuxクライアントは、終了処理の失敗として扱います。ウェイクワードの待ち受けには戻りません。
- ESP32のファームウェアは、確認できなかった終了の要求を1つ保持します。再接続したら、新しい通話を始める前に、同じ本文を再送します（10秒まで）。再送は10分間に3回までで、4xxが返ったときは再送しません。それでも確認できなければ、接続を切ります。

---

## 13. ウェイクワード

ウェイクワードは既定でオフで、利用者が選んだときだけオンにします。公式は、このモデルを「試験的」としています。

検出は16 kHzで行います（24 kHzから変換します）。感度は低・標準・高の3段階で、値はそれぞれ0、1、2です。

ガジェットは、ウェイクワードを含む直前1秒（24 kHz）の音声も、プリロールとしてMuseに送ります。通話の準備中に溜めておけるのは91秒分で、溢れたら通話を失敗させます。

通話中は検出を止め、待ち受けに戻る前に検出器をリセットします。待ち時間や効果音はありません。

---

## 14. 映像通話

- 準備では、まず`GET /voice/calls/media-endpoint`を呼び、`host`、`port`、`vip_type`を受け取ります。続いて`POST /voice/calls/join`を送ります。本文は`payload_b64`、`call_id`、`call_media_type:"video"`、`device_id`、`proactive_greeting_enabled:false`、`enable_media_to_cosmos`で、`thread_id`を加えることもできます。ここでも端末の種類は名乗りません。
- JOINの中身はThrift Compactです。ICEのufragとpassword、SRTPの鍵（AES_CM_128_HMAC_SHA1_80、30バイト）は、クライアントが作ります。DTLSは使いません。
- 接続にはICE-liteを使います。通知されたアドレスとDNSで引いたアドレスに、UDPとTCP（RFC 4571）で同時に接続を試し、最初に応答した経路を使います。ICEの接続性チェックは0.2秒おきに送ります。接続後は、consent freshnessの確認（RFC 7675）を4秒おきに送り、30秒応答がなければ切断とみなします。TCPの接続は5秒までです。
- 音声はOpus（PT 111、48 kHz、20 ms、VOIP、32 kbit/s）、映像はH.264（PT 127）です。キーフレームの要求は、1秒に1回までです。映像が止まっても、通話は終えません。
- 半二重のときは、再生が終わってから0.3秒と入力の遅延が過ぎるまで、マイクの音声の代わりに無音を送ります。
- 10秒届かなければ`media_lost`です。タイムアウトは、通話全体が300秒、無音が45秒です。どの終わり方でも、end-callを送ります。

---

## 15. Bluetoothだけで接続するガジェット（概要）

ESP32、Zephyr、Bekenで作る小型ガジェットは、スマホのMuseアプリと、Bluetoothの独自プロトコル（`protocols/mgcommands.h`）で通信します。このSDKは、このプロトコルを扱いません。仕様には、次の内容が含まれます。

- GATTのサービス（ControlとData）と、電池・機器情報・Nordic UARTの標準サービス
- 押して話す操作、音声の形式と再生、映像・UI・静止画の送信（UI.md、VIDEO.md）、タッチ入力の通知
- トークンの証明（token proof）、回復モード、デバイスセッション（スマホ経由で自分のVMセッションを持つ仕組み）、時計、振動、リンクの種類、オフラインのクリップ、古い形式のスキル
- ピクセルのアバター（PIXEL_AVATAR.md）、ミラー（MIRROR.md）
- セットアップの確認は、必ず本体のボタンを1回押して行います。アドバタイズのフラグのbit 1は、Bluetoothのガジェットであることを表します。

---

## 16. 公式のAmazon Echo用スキル

`skills/gadget-amazon-echo/SKILL.md`は、LinuxのHome Linkから、Alexa対応のEchoスピーカーを操作するためのスキルです。操作には、非公式の`alexa-remote-control`を使います。扱うのは、読み上げ、音量、音楽、定型アクション、スマートホームの操作です。

このスキルの規則では、操作する機器を一覧の行で指定し、操作ごとにロックを取ります。切り替え、定型アクション、Bluetoothの操作の前には、確認を取ります。買い物とDrop Inは行いません。

このスキルは、Androidでガジェットを動かす用途とは別のものなので、このSDKとは関係ありません。

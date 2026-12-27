# Muse Gadget SDKの仕様（Meta公式）

この文書は、このSDKが実装する相手側の仕様をまとめたものです。このSDKが公式とどこまで一致するかは[conformance.md](conformance.md)に書いています。

Metaが公開している[meta/muse-gadget-sdk](https://github.com/meta/muse-gadget-sdk)（Apache-2.0）をもとに、ガジェットがMuseと通信するときの規則をまとめました。対象は2026-12-26時点のコミット`761f983`です。

このSDKで作るAndroidのガジェットは、Linuxの参照クライアント（`linux/src/musegadget/`）と同じく、Wi-FiでMuseに直接接続するガジェットです。この文書は、この種類のガジェットに関わる部分を詳しく書きます。Bluetoothだけで接続する小型ガジェット向けの仕様（`protocols/mgcommands.h`）は、最後に概要だけを書きます。

「必須」と書いた項目は、公式の文書がMUSTとしている規則です。「Linuxクライアントでは」と書いた項目は参照クライアントの実装で、別の実装も許されます。

出典は公式リポジトリ内のパスで示します。`linux/…`は`linux/src/musegadget/`の下のファイルです。

---

## 1. 全体の流れ

1. セットアップ。スマホのMuseアプリがBluetooth（Link setup）でガジェットとペアリングし、端末用のトークンを渡します。
2. VMの検索。ガジェットはMuseのAPIに、自分のアカウントのVM（Museの本体が動く場所）を問い合わせます。その中から接続するVMを選びます。
3. 制御リンク。ガジェットはVMにWebSocketで接続し、Noiseで暗号化したチャネルを確立します。`link.register`で自分を登録し、Museから呼べるコマンドを伝えます。
4. コマンド。Museが`link.invoke`でコマンドを呼び、ガジェットが`link.result`で結果を返します。
5. 会話。音声通話は`/voice/realtime`、映像通話はRTC（UDP/TCP）を使います。通話が終わったら、必ず`/voice/end-call`を送ります。

Museアプリの「設定 > デバイス」で「コミュニティデバイスを許可」（開発者モード）をオンにすると、`MuseGadget`で始まる名前のガジェットが表示されます。ペアリングにはSDKトークン（`mgst_…`）が必要です（README.md）。

---

## 2. セットアップ（BluetoothのLink setup）

### 2.1 GATTサービスとフラグメント

セットアップのサービスUUIDは`7fdd3d1c-38ea-46cf-8b46-314ecf5f240c`です（protocols/README.md:50-57、linux/ble_server.py:54-56）。

| 特性 | UUID | 方向 | プロパティ |
|---|---|---|---|
| RX | `4d593029-28a2-4a6e-a1f0-3c2d5e8f9b01` | スマホが書き込む | write、write without response |
| TX | `d75dc4ca-7b2b-4e9c-8f0a-1d2e3f4a5b6c` | ガジェットが通知する | read、notify |

長いメッセージはフラグメントに分けて送ります。各フラグメントは`0xFE, 番号, 総数`で始まります。`0xFE`で始まらないパケットは、それだけで1つのメッセージです。

フラグメントの大きさはmin(MTU−3, 160) − 3です。1つのメッセージは最大255フラグメント、8192バイトで、フラグメントは50 msおきに送ります。受信側が組み立てるのは番号順だけです。番号0のフラグメントか総数の変化で、組み立てをやり直します。総数0、順番違い、サイズ超過のときはリセットします（linux/ble_framing.py:24-83）。

暗号化前のエラー（`error_encryption_required`、`error_pairing_invalid_hello`、`error_pairing_unavailable`、`error_pairing_decrypt`）は、分割せずにそのまま送ります（linux/ble_setup.py:48-53）。

Linuxクライアントのアドバタイズには、名前、サービスUUID、製造者データが入ります。名前は`MuseGadget`に、ランダムなMACの下6桁（大文字、ハイフンなし）を付けたものです。製造者データは会社ID 0xFFFFで、フラグは0x00です（linux/ble_server.py:125-135）。

### 2.2 ペアリング（community pairing v5）

- 定数は、version 5、model `hatch_link`、suite `p256-hkdf-sha256-aes-gcm-v1`、`pairing_auth "none"`、epoch 0です（linux/pairing.py:45-59）。
- `pairing_client_hello`には、`version`、`pairing_auth`、`pairing_policy`、`mobile_pub`（P-256の非圧縮点65バイト）、`mobile_nonce`（16バイト）が入ります。鍵とnonceはbase64url（パディングなし）で、1つ4096文字までです。合わなければ`error_pairing_invalid_hello`を返します（linux/pairing.py:263-291）。
- ガジェットは`pairing_ready`を返します。中身はdevice_id、node_id、mac、model、firmware_version、auth、epoch、policyに、device_pub、device_nonce、transcript_hash、session_idを加えたものです（linux/pairing.py:325-340）。
- transcriptは`hatch-link-pairing-v5`で始まる18行です。`confirm_timeout_seconds`も含み、値は`confirm_press`なら60、`confirm_app`なら0です（linux/pairing.py:113-156）。
- 鍵の導出では、saltをSHA-256(mobile_nonce‖device_nonce‖transcript_hash)とします。HKDF（info `hatch-link ble setup v1`）でセッションの秘密を作り、そこから`mobile->device`と`device->mobile`の2本の鍵を導出します。session_idはSHA-256("hatch-link session id v1"‖hash‖ecdh)の先頭16バイトです（linux/pairing.py:159-184）。
- 暗号化したメッセージ（`pairing_encrypted`）はAES-GCMを使います。nonceは`向き,0,0,0‖カウンタ（8 バイト、ビッグエンディアン）`、AADは`label|sid|m2d か d2m|カウンタ`です。カウンタが順番どおりでなければ、復号は失敗します。失敗したらセッションを消し、`error_pairing_decrypt`を送って0.3秒後に切断します（linux/pairing.py:187-193、342-373）。
- 最初の暗号化メッセージは、`{"action":"pairing_client_finished"}`でなければなりません。そのあとの確認の方式は、ガジェットの種類で決まります（protocols/README.md:307-342）。
  - Linuxクライアント（Wi-Fiガジェット）は`confirm_app`です。アプリ側の確認だけで成立し、`pairing_confirmed`を返します。
  - Bluetoothガジェットは必ず`confirm_press`です。本体のボタンを1回押すと成立します。
- ガジェットが`sdk_token`を持っていれば、`pairing_confirmed`に入れます（protocols/README.md:371-377）。
- タイムアウトは、client_finishedまでが60秒、確認後が120秒、設定の受信が120秒です。設定の受信のタイムアウトは、受信し直すたびに延長します（linux/pairing.py:57-59）。
- `get_device_info`は、いつでも平文で受け付けます。helloに応答したあとは、平文のコマンドを無視します。重要な操作を平文で送ると`error_encryption_required`、確認前に暗号化して送ると`error_pairing_confirm_required`が返ります。未知の操作には`error_unknown_action`、壊れたJSONには`error_invalid_command`を返します（linux/ble_setup.py:185-223）。

### 2.3 `device_info`

`device_info`の項目は、`type:"device_info"`、`node_id`（`gadget-`と16進6桁）、`version`、`device_id`（`hatch-link:<mac>`）、`mac`、`model:"hatch_link"`（必ずこの値）、`pairing_protocol:5`、`pairing_auth`、`pairing_auth_epoch`、`pairing_policy`、`build_sha`、`network_ready`です（linux/ble_setup.py:225-234）。

`wifi`、`mgcommands:1`、`wifi_auth`はBluetoothガジェット用の項目で、Linuxクライアントは送りません。`wifi`の値は`"required"`/`"optional"`/`"none"`で、項目がなければrequiredとして扱います（protocols/README.md:60-69）。

### 2.4 `provision_v2`（トークンなどの受け渡し）

- 必須の項目は`access_token`、`refresh_token`、`token_type:"device"`です。Linuxクライアントは`ssid`と`password`も文字列であることを要求します。ただし、すでにネットワークに接続している前提なので、値は使いません。項目が足りなければ`error_missing_credentials`を返します（linux/ble_setup.py:273-305）。
- サーバーを指定する`api_url`、`api_url_v2`、`noise_host`は、空か、決められた値（`https://api.muse.ai`、`https://hatch-api.meta.ai`、`hatch.metaaivm.com`）のどれかでなければなりません。違えば何も適用せずに`error_invalid_host`を返します。APIのルートに使うのは`api_url_v2`だけで、既定はapi.muse.aiです（linux/server_hosts.py:34-58）。
- `preferred_vm_id`は、1〜64文字の表示可能なASCII（空白なし）です。条件に合わない値は、通知せずに無視します（linux/ble_setup.py:88-104）。
- ガジェットは状態として、まず`wifi_connecting`を通知します。次に`wifi_failed`か`wifi_connected`を通知し、確認が済んだら`auth_ok`を通知します。`wifi_failed`のあとは、同じセッションでやり直せます。確認に失敗したら`auth_failed`か`error_storage`を送り、0.5秒後に切断します（linux/ble_setup.py:320-345）。
- Linuxクライアントは、保存する前に`fetch_vms`を呼びます。VMが1つも返らなければ`auth_failed`にします（linux/pair.py:105-111）。
- `wifi_failed`には理由（`reason`）を付けられます。値は`not_found`、`wrong_password`、`unsupported_security`、`no_ip`、`timeout`、`muse_unreachable`です。理由がなければ、通常の失敗として扱います（protocols/README.md:132-148）。
- 保存するのは、トークン、`token_type`、username、各URL、noise_host、`access_token_saved_at`、`sdk_token_hint`、`node_id`、`preferred_vm_id`です。`sdk_token_hint`は先頭12文字で、ログには出しません。`node_id`は同じ書き込みで保存します（linux/pair.py:113-132）。

### 2.5 再ペアリングと解除

Linuxクライアントがセットアップを受け付けるのは、ペアリングがないとき、解除されたとき、ペアリングを読めないときだけです。それ以外のときは`pair --force`が必要です（linux/pair.py:163-170）。新しくペアリングする前に、前の所有者のファイルを消します（linux/config.py:453-458）。

ペアリングを解除するきっかけは、手元の操作、リンク上の`link.unpaired`/`node.unpaired`、トークンの失効です。解除すると、状態フォルダの中で残すと決めたもの以外をすべて消します。残すのは識別情報、SDKトークン、実行記録、ロックで、あとから増えたファイルも消えます。解除したペアリングには印を残し、再起動後に再び使わないようにします（linux/config.py:44-53、569-588）。

保存したnode idは書き換えません。idの記録がないペアリングは使わずに、ペアリングし直します。保存したペアリングを読めないときは、読めるようになるまでトークンを送りません（protocols/README.md:239-273）。

---

## 3. トークン

更新は`POST {root}/device_token/refresh`で行います。ヘッダーは`Authorization: Bearer hatch_refresh:<refresh token>`、本文は`{"device_id": <node_id>, "sdk_token"?}`です。応答は`payload`に包まれていることがあります。アクセストークンは送りません（linux/muse_api.py:329-402）。

アクセストークンの寿命は約4時間で、3時間たったら更新します。`fetch_vms`が401を返したときは、すぐに更新します。更新に失敗したら300秒待ちます（linux/service.py:78-83、420-457）。

サーバーに届いた可能性のある更新は、再送しません。サーバーは更新を受け付けるたびにトークンを替え、1つ前のトークンまでしか受け付けないためです。届いていないと判断できるのは、要求がAPIまで届かなかったとき、3xx、4xx、503のときです。応答が欠けていたり読めなかったりした更新は、急ぎでも300秒は再送しません（linux/muse_api.py:353-361）。

送る前にrefresh tokenのハッシュを記録します。新しいトークンを受け取ったら、使う前にまとめて保存します（linux/service.py:162-216）。

更新で401が返ったら、ペアリングは失効しています。ガジェットはペアリングを消します。前の更新が途中で切れていた場合は、`.pairing.held`にnode idだけを残します（linux/service.py:885-897）。

---

## 4. Muse API

- `GET {root}/fetch_vms`には、Bearer、`X-API-Version: 1.0.0`、User-Agentを付けます。タイムアウトは15秒です。応答の`vm_list[]`からは、`vm_ws_url`（または`vm_url`）、`vm_auth_token`、`vm_name`、`vm_id`、`default`を読みます。本文に`error_title`か`backend_error_code`があれば失敗です。休止中などの状態を示す項目は読みません（linux/muse_api.py:202-253）。
- `POST {root}/vm/wake`の本文は`{"vm_id"}`で、タイムアウトは10秒です（linux/muse_api.py:299-326）。
- リダイレクトは、スキーム、ホスト、ポートが同じ場合だけ追います。GETはどのリダイレクトも追い、POSTは307/308だけを追います。最大5回までで、`Proxy-Authorization`は外します（linux/muse_api.py:99-149）。
- TLSはOSの信頼済み証明書を使います。Linuxクライアントは、危険になった2つのルート証明書（emSign ECC G3、Comodo AAA）が信頼されていると起動しません。引退した2つのルート証明書については、警告だけを出します（linux/tls.py:33-55）。

---

## 5. 接続するVMの選び方

次の順に調べ、最初に当てはまったVMを使います（protocols/README.md:170-191）。

1. デバイス鍵が結び付いているVM
2. `device.set_vm`で選ばれたVM
3. `preferred_vm_id`のVM（`fetch_vms`の一覧にある間）
4. `default: true`のVM。なければ一覧の最初のVM

デバイス鍵も`device.set_vm`もないWi-Fiガジェットでは、3と4だけが当てはまります。セッションのidは`vm_id`で、なければvm_urlのホスト名の最初の部分を使います。VMの名前はidに使いません（linux/service.py:117-135）。

---

## 6. 制御リンク

### 6.1 接続

接続先は`wss://<noise_host>/v1/noise?vm_id=<vm_id>`で、`&app_id=`を付けることもあります。`Authorization`には、`fetch_vms`で得たVMごとのBearerを入れます。noise hostの既定は`hatch.metaaivm.com`です（linux/AGENTS.md:274-279）。

接続時のHTTP応答は、次のように扱います（linux/AGENTS.md:280-302）。

| 応答 | 扱い |
|---|---|
| 401/403 | 同じBearerで再試行しません。VMの情報を取り直します。 |
| 502/503/504 | VMに届かない状態（休止中）です。`POST /vm/wake`を送ります。送るのは全VMを通して30秒に1回までです。 |

VMごとの待ち時間は、401/403/404のあとが10分、429かRetry-After付きの503のあとが30秒〜1時間です。待ち時間には、最大25%のジッターを加えます。

Noiseのパターンは`Noise_XX_25519_AESGCM_SHA256`です。プロローグは空で、静的鍵は接続のたびに新しく作ります。3番目のメッセージは空です（Bearerで認証済みのため）。AES-GCMのnonceは、4バイトの0と64ビットのカウンタです（linux/noise/noise_xx.py）。

次の値は、Linuxクライアントが独自に決めたものです。handshakeのタイムアウトは20秒です。WebSocketのpingは20秒おきに送り、20秒でタイムアウトします。受信するメッセージは128 KiBまでで、テキストフレームは無視します。

### 6.2 フレームとサービス

- 暗号文1つが、`NoiseTransportFrame`（protobuf）1つに対応します。フラグメントは1つ最大65489バイトで、最大256フラグメントです。組み立て中のメッセージは16個まで、1つ16 MiBまでで、60秒たったら破棄します（linux/noise/framing.py:38-42）。
- サービス番号はDAEMON=0、GADGET=6です。
- 制御用には、GADGETサービスで`POST /api/gadget/control`を開いたままにします。`/chat/stream`、`/voice/end-call`などはDAEMONサービスを使います。
- 制御メッセージは、4バイトのリトルエンディアンの長さとJSONで構成します。長さ0のメッセージは生存確認なので、読み飛ばします。受信は4 MiBまでで、超えたらチャネルのエラーとして扱います。壊れたJSONは捨てます。
- VMが受け付けるメッセージは、1つ256 KBまでです。`link.register`もこの大きさに収めます（linux/AGENTS.md:351-352）。

---

## 7. `link.register`と端末のガイド

### 7.1 登録

登録の要求は`{"type":"req","id":<uuid4>,"method":"link.register","params":{…}}`です。paramsは`node_id`、`display_name`、`platform`、`version`、`device_family`、`model_id`、`metadata.model_name`、`is_wakeup_supported:false`、`commands_v2`です（linux/link_client.py:129-147）。

protocols/DEVICE.mdは、値に次の規則を定めています。

- `device_family`は必ず`"gadget"`にします。
- `model_id`は`[a-z0-9-]{1,64}`です。機種を表す値なので、変更しません。`muse-`と`esp-link`で始まる名前は使えません。
- `model_name`は、1〜128文字の表示可能なASCIIです（`"`と`\`は使えません）。
- これらに合わない値は、クライアント側で拒否しなければなりません。

応答は、同じ`id`を持ち`method`のないメッセージです。`error`があるか`ok:false`なら、登録は拒否されています。再接続するたびに、登録し直します。

### 7.2 コマンドの定義（`commands_v2`）

- コマンド名ごとに、`{description, required:{名前:{type, description}}, optional:{…}, timeout_ms?}`を書きます。typeはstring、integer、number、boolean、object、arrayのどれかです。
- Skillsの規則（protocols/README.md:434-482）では、名前は小文字の`<分野>.<動作>`で48バイトまで、説明は300バイトまでです。`timeout_ms`の既定は10000です。Museは説明を読むので、説明には処理の内容、値の範囲、戻り値を書きます。
- Linuxクライアントの規則では、`system.`、`file.`、`device.`、`link.`で始まる名前は予約されています。タイムアウトの既定は30秒、最大は600秒です。
- 特権のあるコマンドはないので、安全なコマンドだけを登録します。

### 7.3 端末のガイド（`device.guide`）

`device.guide`は、引数のない通常のコマンドとして`commands_v2`に登録します。戻り値は`{"format":"markdown","guide":…}`です。任意で`capabilities`を加えます（DEVICE.md:91-130）。

guideはUTF-8で4096バイトまでです。利用者やMuseの判断を上書きする内容、権限を与える内容、秘密の情報は入れません（DEVICE.md:146-152）。

guideには、何の端末か、何を表示するか、操作方法、困ったときの戻し方、制限、目的を書きます。セットアップやペアリングの話は入れません。1つのコマンドに関わる規則はそのコマンドの説明に書き、複数のコマンドにまたがる規則はguideに書きます。

公式リポジトリに収録するguideには、もっと厳しい条件（2048バイト、汎用の内容）があります。自分のガジェットのguideに適用されるのは、4096バイトの制限だけです。

---

## 8. コマンドの呼び出し

Museは`{"method":"link.invoke","id","command","params","timeout_ms"?}`でコマンドを呼びます。ガジェットは`{"method":"link.result","id", …結果}`で結果を返します。

結果の形は、公式の中に2通りあります。

- Linuxクライアントは`{"ok":true,"payload":{…}}`か`{"ok":false,"error":"<文字列>"}`です（linux/AGENTS.md:544-547）。
- Skillsの規則では`error:{code, message}`です。codeは`unknown_skill`、`invalid_params`、`busy`、`unsupported`、`failed`、`timeout`のどれかです（protocols/README.md:465-469）。

Linuxクライアントは、同時に4件まで実行します。`device.guide`はこの枠とは別に、すぐ応答します。`id`のない呼び出しには応答しません。例外が出たら`"command failed"`だけを返し、ログには例外の種類だけを残します。

Linuxクライアントの組み込みコマンドは、`system.run`、`file.read`、`file.write`、`device.health`です。標準出力と標準エラーは、それぞれ96 KBまでで切ります。

Skillsの規則では、Wi-Fiガジェットは`device.skills`に`{"v":1,"skills":[…],"manifest":…}`で応答します。Linuxクライアントはこれを実装していません。

---

## 9. 解除・チャット・会話の終了（リンク上）

`{"event":"link.unpaired"}`か`node.unpaired`を受信したら、ガジェットはMuseから外されています。すぐにペアリングを解除し、セッションを閉じます。

チャットは`POST /chat/stream`で送ります。本文は`message`、`device_id`（node id）、`output_modality`で、任意で`session_id`を加えます。応答は、受け付けたことを示す`message_id`だけです。

---

## 10. 再接続とVMのwake（Linuxクライアント）

- 再接続の待ち時間は2秒から始め、2倍ずつ増やして60秒までにします。登録が認証エラーか403で拒否されたあとと、更新したトークンも拒否されたあとは、最低15秒待ちます。
- 登録してから30秒以上続いたセッションが閉じたら、待ち時間を初期値に戻し、1秒後に再接続します。
- ペアリングがないときは、30秒おきに確認します。
- VMに届かないとき（502/503/504）は、`/vm/wake`でVMを起こします。

---

## 11. エラー報告（`link.error_report`）

報告の形は`{"method":"link.error_report","report":{schema_version:1, kind:"crash", reason, consecutive_count(1以上), version?(1〜31文字), build_sha?, uptime_seconds?, fault?{address?, return_address?, cause?(1〜47文字), detail?(1〜95文字)}}}`です。`id`はなく、応答もありません。全体で512バイト未満にします（ERROR_REPORT.md:29-54）。Linuxクライアントのreasonは、`unhandled_exception`か`unclean_exit`です。

プライバシーを守るため、報告にはログの内容、例外のメッセージ、パス、URL、引数や出力、ネットワークのデータ、識別子を入れません（必須）。causeとdetailには、プログラム自身のソースにある文字列だけを使います（ERROR_REPORT.md:70-82）。

報告は、1回のクラッシュにつき1回、登録の応答のあとに送ります。送れるまで保持し、新しい報告ができたら置き換えます。Museが受け付けるのは、1台につき1分に1件までです。規則に合わない項目がある報告は、全体が破棄されます。

Linuxクライアントでは、`MUSEGADGET_ERROR_REPORT=0`で送信を止められます。

---

## 12. 音声通話

### 12.1 通話の開始

Linuxクライアントは通話ごとに、音声用のNoiseチャネルを開きます。このチャネルは登録しません（`register_device=False`）。app_idは`hatch-web`です。タイムアウトの値は、VMの問い合わせが15秒、チャネルの準備が35秒、通話の準備が35秒です。

通話は`POST /voice/realtime?call_id=<uuid4>`で始めます。`Content-Type`は`application/x-ndjson; charset=utf-8`です。

1行目は`{"type":"hatch.voice.call.start","call_id","device_id","call_media_type":"audio","proactive_greeting_enabled":false}`で、任意で`thread_id`を加えます。

- 端末の種類を名乗りません（必須）。`mcu-wearable`などを名乗ると、話し始めの文が落ちるためです。
- `screen:true`を送りません（必須）。画面のあるガジェットでも、この項目は入れません。

2行目は`{"type":"hatch.voice.capability.offer","end_call_stop":1}`です。ほかの機能を追加したり、仕様にないイベントを作ったりしてはいけません。

HTTPが成功し、`hatch.voice.session`を受信したら、準備完了とみなします。このメッセージは、`call_id`が一致し、`session_id`が空でない必要があります。`thread_id`を指定した場合は、返ってきた値と一致しなければなりません。準備が完了するまで、マイクの音声は送りません（必須）。

準備完了前の`error`と、`code:"session_dead"`は致命的なエラーです。それ以外のエラーは参考扱いで、件数を数えるだけです。本文はログに残しません。

### 12.2 音声の形式

- 送信する音声は、PCM16LE、モノラル、24 kHzです。1フレームは1〜960サンプル（40 ms）です。`input_audio_buffer.append`に、base64の`audio`と`send_timestamp_ms`を入れて送ります。
- 発話の区切りは送りません。切れ目はサーバー側が判断します。音声を送り終えたあとも、40 msごとに無音を送り続けます。
- 受信する音声は`continuous_audio_video.delta`（`audio/pcm`、24000 Hz、モノラル）です。古い形式の`response.output_audio.delta`/`response.audio.delta`も届きます。1件は4秒までです。再生待ちの音声と未確定の応答は、それぞれ5秒までです。
- 送信の速さは実時間に合わせます。ウェイクワードの検出で溜まった音声は、3倍速で送ります。

### 12.3 イベント

- `response.created/done/completed`と`response.output_audio_transcript.delta/done`を受けても、通話は終えません。
- `hatch.voice.switch_input_hold {held}`を受けたら、音声の送信を止めます。
- `hatch.voice.turn_started`/`turn_settled`で、会話のターンを追います。`async_handoffs_pending`を使って「考え中」を表します。
- 割り込みは、`input_audio_buffer.speech_started`か、ガジェット側の操作で起きます。どちらの場合も再生を止め、古い応答を捨てます。ガジェット側から割り込むときは、`response.cancel {response_id}`を送ります。送信を1秒待っても終わらなければ、取り消しをあきらめます。
- `hatch.voice.input_suppressed`は、今の発話が抑制されたことを示します。
- 利用者の発話の文字起こし（`conversation.item.input_audio_transcription.completed`）を、Linuxクライアントは使いません。ESP32のファームウェアは読みます。
- 小声を特別に扱う処理はありません。音量（RMS）がmax(300, `mic_threshold`)以上のときに、声とみなします。

### 12.4 半二重と遅延の補正

Linuxクライアントの既定は半二重で、全二重も選べます。

再生中は、マイクの音声を送りません。ここでの再生中とは、RMS 300以上の音が残っている間です。再生が終わってからも、出力の遅延と0.2秒と入力の遅延を足した時間は、送信を止めます。遅延はそれぞれ2秒までで、音声デバイスが報告する値を使います。止めている間のマイクの音声は、あとで送らずに捨てます。

### 12.5 タイムアウト（クライアントが決める値）

- 無音のタイムアウトは45秒です。ターンが進んでいる間は止まり、聞こえる音を再生すると延長します。通話全体のタイムアウトは300秒です。
- ウェイクワードで始めた音声通話は、pre-rollのあと5秒間声がなければ、`no_speech`で終えます。
- 切断前のカウントダウンは、Linuxクライアントにはありません。
- Museからの終了（`conversation.item.added`の`session_control`、`name:"stop"`）か、送信を終えたときは、残りの音声を再生してから終えます。再生するのは、最大5.2秒と出力の遅延を足した時間です。

### 12.6 通話の終了

どの終わり方でも、`POST /voice/end-call`を送ります（必須）。本文は`call_id`、`call_started_at`、`call_ended_at`、受け付けられた`thread_id`です。時刻はISO形式でミリ秒まで書き、終了時刻は開始時刻より後にします。

`ok`、`response.ok`、`response.result.ok`がすべてtrueなら、受信されたとみなします。後片付けは10秒までです。

受信を確認できなかったときの扱いは、次のとおりです。

- Linuxクライアントは、後片付けの失敗として扱います。ウェイクワードの待ち受けには戻りません。
- ESP32のファームウェアは、未確認の終了を1つ保持します。再接続したときに、新しい通話の前に同じ本文を再送します（10秒まで）。再送は10分間に3回までで、4xxのときは再送しません。それでも確認できなければ、接続を切ります。

---

## 13. ウェイクワード

ウェイクワードは既定でオフで、利用者が選んだときだけオンにします。モデルは「試験的」とされています。

検出は16 kHzで行います（24 kHzから変換）。感度は低/標準/高 = 0/1/2です。

pre-rollとして、ウェイクワードを含む直前1秒（24 kHz）の音声もMuseに送ります。通話の準備中に溜められるのは91秒分で、溢れたら通話を失敗させます。

通話中は検出を止め、待ち受けに戻る前に検出器をリセットします。待ち時間や効果音はありません。

---

## 14. 映像通話

- 準備では、まず`GET /voice/calls/media-endpoint`（`host`、`port`、`vip_type`）を呼びます。続いて`POST /voice/calls/join`を送ります。本文は`payload_b64`、`call_id`、`call_media_type:"video"`、`device_id`、`proactive_greeting_enabled:false`、`enable_media_to_cosmos`で、任意で`thread_id`を加えます。端末の種類は名乗りません。
- JOINの中身はThrift Compactです。クライアントが、ICEのufragとpassword、SRTPの鍵（AES_CM_128_HMAC_SHA1_80、30バイト）を作ります。DTLSは使いません。
- 接続はICE-liteです。UDPとTCP（RFC 4571）を、通知されたアドレスとDNSのアドレスに同時に試します。最初に応答した経路を使います。接続確認は0.2秒おきに送ります。生存確認は4秒おきで、30秒届かなければ切断とみなします。TCPの接続は5秒までです。
- 音声はOpus（PT 111、48 kHz、20 ms、VOIP、32 kbit/s）、映像はH.264（PT 127）です。キーフレームの要求は1秒に1回までです。映像が止まっても、通話は終わりません。
- 半二重では、再生の終わりから0.3秒と入力の遅延が過ぎるまで、マイクの音声の代わりに無音を送ります。
- 10秒届かなければ`media_lost`です。タイムアウトは全体が300秒、無音が45秒です。どの終わり方でもend-callを送ります。

---

## 15. Bluetoothだけで接続するガジェット（概要）

ESP32、Zephyr、Bekenの小型ガジェットは、スマホのMuseアプリとBluetoothの独自プロトコル（`protocols/mgcommands.h`）で通信します。このSDKはこのプロトコルを扱いません。仕様には次の内容が含まれます。

- GATTのサービス（ControlとData）、電池・機器情報・Nordic UARTの標準サービス
- 押して話す操作、音声の形式と再生、映像・UI・静止画の送信（UI.md、VIDEO.md）、タッチ入力の通知
- トークンの証明（token proof）、回復モード、デバイスセッション（スマホ経由で自分のVMセッションを持つ）、時計、振動、リンクの種類、オフラインのクリップ、古い形式のスキル
- ピクセルのアバター（PIXEL_AVATAR.md）、ミラー（MIRROR.md）
- セットアップの確認は、必ず本体のボタンを1回押して行います。アドバタイズのフラグのbit 1は、Bluetoothのガジェットであることを表します。

---

## 16. 公式のAmazon Echo用スキル

`skills/gadget-amazon-echo/SKILL.md`は、LinuxのHome Linkから、Alexa対応のEchoスピーカーを操作するスキルです。操作には非公式の`alexa-remote-control`を使います。読み上げ、音量、音楽、定型アクション、スマートホームの操作を扱います。

スキルの規則では、機器を一覧の行で指定し、操作ごとにロックします。切り替え、定型アクション、Bluetoothの操作の前には確認します。買い物とDrop Inは行いません。

このスキルはAndroidでガジェットを動かす用途とは別のものなので、このSDKには関係しません。

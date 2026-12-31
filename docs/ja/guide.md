# 使い方

このページでは、[muse-gadget-android](../../README.md)の使い方を説明します。関連する文書は次のとおりです。

- 公式仕様の要約: [protocol-spec.md](protocol-spec.md)
- 公式との違い: [conformance.md](conformance.md)
- フォーク元（nuitsjp/muse-gadget-android）からの変更点: [fork-changes.md](fork-changes.md)
- 検証の手順: [muse-protocol-scope.md](muse-protocol-scope.md)

## 導入

必要なモジュールを[JitPack](https://jitpack.io/#muserooms/muse-gadget-android)から取得します。どのモジュールも同じバージョンにそろえてください。バージョンには、このリポジトリのタグ（`v0.10.2`など）を指定します。

```kotlin
// settings.gradle.kts の dependencyResolutionManagement 内
repositories {
    google()
    mavenCentral()
    maven("https://jitpack.io") {
        content { includeGroup("com.github.muserooms.muse-gadget-android") }
    }
}
```

```kotlin
// アプリの build.gradle.kts
dependencies {
    val version = "v0.10.2"
    implementation("com.github.muserooms.muse-gadget-android:media-rtc:$version")
    implementation("com.github.muserooms.muse-gadget-android:wakeword:$version")
}
```

テキストで対話するだけなら、`com.github.muserooms.muse-gadget-android:core:$version`だけを指定すれば足ります。ソースをgit submoduleとして取り込むこともできます。その場合は、`includeBuild`の`dependencySubstitution`で同じ座標を置き換えてください。

## ペアリングと保存

### 保存先

`GadgetStateStore`には、アプリ専用のディレクトリを渡してください。バックアップの対象にならない場所を選びます。たとえば`GadgetStateStore(File(context.noBackupFilesDir, "muse"))`のように指定します。1つの保存先に対しては、`GadgetStateStore`のインスタンスを1つだけ作り、それを使い続けてください。

`sealer`を指定しない場合、SDKは保存内容を平文で書き込みます（暗号化は次の段落で説明します）。保存先のファイルを利用者の間で共有したり、ログに出力したりしないでください。

SDKトークンとペアリングの情報（デバイスのアクセストークンとリフレッシュトークン）は、暗号化して保存できます。`GadgetStateStore(dir, sealer = AndroidKeystoreSealer())`のように指定してください。これは公式のSDKにない機能です。

`AndroidKeystoreSealer`は、Android Keystoreの外に出ない鍵を使い、AES-256-GCMで暗号化します。鍵はアプリに属するため、ほかのアプリやファイルのコピーからは読めません。ただし、鍵がハードウェア（TEEなど）で守られるかどうかは端末によります。Keystoreがソフトウェアで動く端末では、rootを取られると鍵も読み出されます。鍵の保管場所は、端末テストの`reportsWhereTheKeyIsKept`で確かめられます。結果はlogcatのタグ`MuseKeystore`に出ます。

暗号化を指定する前に平文で保存したファイルは、SDKが保存先を開くときに暗号化し直します。アプリのデータを消すなどして鍵がなくなると、SDKトークンは未登録の状態になり、ペアリングは読めない状態になります。この場合は、登録とペアリングをやり直してください。Keystoreが一時的に失敗したときは、SDKはペアリングが消えたとは判断しません。しばらく待ってから読み直します。

独自の方式で暗号化する場合は、`SecretSealer`を実装します。二度と開けないデータを受け取ったら、`AEADBadTagException`などを投げてください。SDKはそれ以外の例外を一時的な失敗として扱います。

### BLEペアリング

`AndroidBlePairingServer`を使うには、Bluetoothが有効で、BLEペリフェラルとして動作できる端末が必要です。Android 12以降では、アプリが実行時に`BLUETOOTH_CONNECT`と`BLUETOOTH_ADVERTISE`の権限を要求してください。

ペアリングのたびにインスタンスを作成し、`start()`を呼んでください。読み込めるペアリングがすでにある場合、`start()`は`AlreadyPairedException`を投げます。`store.hasUnreadablePairing()`が`true`を返す場合は、以前のペアリングを読み込めないことを画面で利用者に伝えてください。そのうえで、利用者が操作したときに`start()`を呼びます。`start()`を呼んだ時点では、以前のペアリングは消えません。新しいペアリングが保存された時点で置き換わります。ファイルやKeystoreを一時的に読めないだけのときも、`hasUnreadablePairing()`は`true`を返しますが、`start()`は`AlreadyPairedException`を投げます。この場合は、しばらく待ってからやり直してください。`start(force = true)`は、利用者が再設定を選んだときだけ使ってください。

受付中は、SDKが端末のBluetooth名を一時的に変更します。元の名前が空の場合や名前を変更できない場合は、端末名を含めずにアドバタイズします。このとき、Museアプリが端末を検出できるかどうかは、端末とスキャン条件によります。

受付を終えるときは`stop()`を呼んでください。SDKはこのときBluetooth名を元に戻します。Bluetoothがオフの場合は、同じプロセスが次にBluetoothの有効化を受け取った時点で名前を戻します。名前を戻す前にプロセスが終了した場合や、権限が取り消された場合は、元の名前に戻せません。

### SDKトークン

SDKトークンを使う場合は、ペアリングを始める前に`store.saveSdkToken(...)`を呼んでください。SDKは、`confirm_app`の確認後に送る暗号化したステータスにこのトークンを含めます。

### 接続の確認

直接接続で到達を確認するとき、SDKはDNSが返したIPv4とIPv6のアドレスを順に試します。どれかに接続できた時点で確認を終えます。既定の制限時間は5秒で、名前解決と各候補への接続の合計に適用されます。HTTPプロキシを使う場合は、CONNECTの結果で判定します。接続、名前解決、VMの取得、認証の拒否など、どこで失敗したかは端末側の`onStatusUpdate`で確認できます。

既定の`ProvisioningMode.CURRENT_CONNECTION`では、SDKが現在のネットワークでAPIへの到達とVMの一覧を確認します。このモードでは`ssid`と`password`に文字列が必要ですが、その値は接続に使いません。トークンだけを保存する場合は`TOKENS_ONLY`を指定してください。このとき`ssid`と`password`は、両方とも空文字にするか省略します。

新しいネットワークに接続する場合は、`CONFIGURE_WIFI`と`WifiSetup`を渡します。`WifiSetup`は、指定された認証方式で接続できた場合だけ`true`を返してください。失敗したときに`failureReason()`で理由（`WifiFailure.NOT_FOUND`、`WRONG_PASSWORD`など）を返すと、SDKはその理由を`wifi_failed`の理由としてMuseアプリに送ります。必要な権限と利用者の同意は、アプリが取得してください。

### トークンの更新とVMの起動

トークンを更新するには`store.refresh(pairing)`を、VMを起動するには`store.wake(pairing, vmId)`を使います。更新すると、アクセストークンもリフレッシュトークンも新しくなります。更新した後は、ペアリングの情報を読み直してください。別のプロセスや複製した保存先から、同じトークンを同時に更新しないでください。

### 所有者のデータ

ペアリングの所有者に属するアプリのファイルやフォルダは、`GadgetStateStore(dir, ownerData = listOf(...), onOwnerGone = { ... })`で渡してください。Museが作った画面や、保存した設定などがこれにあたります。ペアリングがなくなると、SDKは渡されたファイルを削除し、その後に`onOwnerGone`を呼びます。ペアリングがなくなるのは、次のときです。

- 解除したとき
- Museが拒否したとき
- トークンが失効したとき
- 新しいペアリングで置き換えたとき

公式のLinuxクライアントも、前の所有者のファイルを次の所有者に残しません。

SDKは`onOwnerGone`を保存先のロックの中で呼びます。処理は短く終えてください。保存先のフォルダそのものや、保存先を含むフォルダは`ownerData`に渡せません。

## Linkでの対話例

次の例では、ペアリング済みの端末からサイドチャットにメッセージを1件送ります。`thread`には、アプリが用意した空でないスレッドIDを渡します。接続を維持するアプリでは、`run`が返す終了結果（`LinkOutcome`）に応じて、再接続や再認証をしてください。

```kotlin
import io.github.muserooms.muse.protocol.*
import kotlinx.coroutines.*
import org.json.JSONObject

suspend fun ask(store: GadgetStateStore, thread: String, message: String): String =
    withContext(Dispatchers.IO) {
        val pairing = checkNotNull(store.loadPairing())
        val owner = pairing.pairingId
        val (vms, status) = MuseApi.fetchVmsWithStatus(
            pairing.accessToken, ServerHosts.apiRoot(pairing.apiUrlV2)
        )
        check(status == 200)
        val vm = checkNotNull(MuseApi.selectVm(vms, pairing.preferredVmId))
        val device = DeviceDescription(
            nodeId = pairing.nodeId,
            displayName = "Desk",
            version = "1.0",
            guide = "Use desk.read to read a label.",
        )
        val read = Command("desk.read", "Read a label",
            required = mapOf("key" to Parameter(JsonType.STRING, "Label key")),
        ) { args ->
            JSONObject().put("label", args.getString("key"))
        }
        val link = LinkSession(
            noiseHost = ServerHosts.noiseHost(pairing.noiseHost),
            vmId = MuseApi.vmSessionId(vm),
            vmAuthToken = vm.vmAuthToken,
            device = device,
            ownerGuard = { store.pairingMatchesOwner(owner) },
            commands = { listOf(read) },
        )
        val stop = CompletableDeferred<Unit>()
        val connection = launch { link.run(stop) }
        try {
            link.waitRegistered()
            link.chat(message, sessionId = thread).joinToString("\n") { it.text }
        } finally {
            stop.complete(Unit)
            connection.join()
        }
    }
```

### コマンドのハンドラー

`Command`のハンドラーは、成功したときのペイロードを返します。Museに失敗の理由を伝えるときは、`throw CommandFailure("busy", "Wait for playback to finish", JSONObject().put("retry_ms", 500))`のように例外を投げてください。SDKはMuseに`{"ok":false,"error":"<メッセージ>"}`と応答します。これは公式のLinuxクライアントと同じ形です。`payload`を渡した場合は、応答に`payload`も含めます。

結果コード（この例では`busy`）はMuseに送りません。SDKはアプリの`onCommandEvent`にだけ渡します。Museに届くのはメッセージだけです。そのため、理由と次にすべきことがメッセージだけで分かるように書いてください。メッセージと`payload`には、公開してよい情報だけを入れてください。`CommandFailure`以外の例外では、SDKは例外の本文を送りません。

ハンドラーでは、キャンセルできる処理を使ってください。ブロッキング処理は、適切なディスパッチャーで実行してください。

### コマンドの名前と制限

コマンド名は、2つ以上の部分をドットでつないだものです。各部分には小文字の英数字と下線を使い、英字で始めます。名前全体は64文字以内にします。`system.`、`file.`、`device.`、`link.`で始まる名前は予約されています。SDKは`device.health`を自動で登録します。`guide`がある場合は、`device.guide`も登録します。

公式のSkillsの規則では、名前は48バイトまで、説明は300バイトまでです。コマンドがこの規則に合うかどうかは、`Command.followsSkillRules`で確認できます。規則に合わないコマンドも、SDKはそのまま登録します。公式のLinuxクライアントも、この場合に登録を止めません。ただし、Museが説明を切り詰めるおそれがあります。

Museが`device.skills`を呼ぶと、SDKは登録済みのコマンドの一覧（`{"v":1,"skills":[...]}`）で応答します。この応答は`device.guide`と同じく、同時に4件まで実行する枠を使わず、すぐに返ります。

`CommandCodes`には、公式の結果コード`unknown_skill`、`invalid_params`、`busy`、`unsupported`、`failed`、`timeout`をまとめています。登録していないコマンドを受け取ると、SDKはMuseに`"unknown command"`と応答し、`onCommandEvent`には`unknown_skill`を渡します。`CommandFailure`のコードには、英小文字で始まる32文字以内の文字列を使います。使える文字は小文字、数字、下線だけです。それ以外のコードを渡すと、`CommandFailure`を作成できません。

コマンドの制限時間は1〜600,000 msで、既定は30,000 msです。Museに登録する制限時間には、この値に5,000 msを足した値を使います。登録の全体が256 KiBに収まらない場合、SDKは収まらないコマンドを登録せず、実行もしません。外したコマンドは`onCommandsOmitted`で通知します。応答の全体が96 KiBを超えた場合は、エラーとして応答します。SDKは必須と任意の引数の型を検査し、宣言した引数だけをハンドラーに渡します。

### LinkSessionの扱い

`LinkSession.run`は、1つのインスタンスにつき1回だけ呼んでください。送信に失敗すると、SDKは接続を破棄します。そのため、再接続するときは新しいインスタンスを作成してください。

`LinkSession`の任意の引数`onCommandEvent`を使うと、コマンドの名前と結果を確認できます。通知する値は次のとおりです。

| 値 | 通知するとき |
|---|---|
| `received` | 要求を受信したとき |
| `started` | 引数を検査した後、アプリの処理を呼ぶとき |
| `ok` | 処理が終わったとき |
| `dropped` | 応答を破棄したとき |
| エラーコード | 要求を拒否したとき |

登録されていないコマンドの名前は、`unknown`として通知します。引数と応答の本文は通知しません。独自のエラーコードには、個人情報を含めないでください。コールバックの処理は短く終えてください。

接続を常に維持する場合は、`GadgetService(store, device, commands = { owner -> listOf(read) })`をアプリのコルーチンで`run()`します。終了するときは`stop()`を呼んでください。`commands`には、その時点の登録のペアリング（`SavedPairing`）が渡されます。登録済みの現在の接続は、`session`で参照できます。

`LinkSession`を自分で作り直す場合は、同じ`CommandSlots`を渡してください。そうすると、切断前から実行中のコマンドも含めて、同時実行を4件までに制限できます。詳しくは[常時接続](#常時接続gadgetservice)を参照してください。

### クラッシュレポート

クラッシュレポートは任意の機能です。既定では、SDKは何も記録せず、何も送信しません。使う場合は、常駐サービスの実行全体を`store.crashReports.trackService { ... }`で囲み、同じ`crashReports`をLinkに渡してください。`GadgetService`を使う場合は、`reportCrashes = true`を指定します。

サービスの処理が1つのコルーチンにまとまらないアプリでは、`val run = store.crashReports.watchRun()`で記録を始めます。正常に停止するときは`run.close()`を呼んでください。`store.crashReports.installUncaughtHandler()`を呼ぶと、SDKは捕捉されなかった例外も記録し、その後で元のハンドラーに渡します。

SDKが送信するのは、次の項目だけです。

- 理由
- 回数
- バージョン（31文字まで）
- 稼働秒数
- 例外のクラス名（印字可能なASCII文字で47文字まで）

例外の本文やスタックトレースは送信しません。端末を再起動していないのに、前回の実行が正常終了の記録を残していない場合は、`unclean_exit`として扱います。

## 常時接続（GadgetService）

`GadgetService`は、公式のLinuxクライアントの`service.py`と同じ手順で接続を維持します。トークンを保存してから3時間が経つと、VMを問い合わせる前にトークンを更新します。更新に失敗した場合は、5分待ってから再試行します。`fetch_vms`が401を返した場合は、一度だけトークンを更新します。それでも拒否される場合は、15秒以上待ちます。

登録から30秒以上続いた接続が閉じた場合は、1秒後に再接続します。それ以外の場合は、2秒から始めて倍々に待ち時間を延ばします。上限は60秒です。VMに到達できない場合（502〜504）は、`POST /vm/wake`でVMを起動します。

公式と異なる動作が必要なアプリは、`policy = ServicePolicy(...)`で設定してください。

| 項目 | 既定値（公式と同じ） | 変更した場合 |
|---|---|---|
| `wakeUnreachableVm` | `true`。到達できないVMを起動する | `false`。VMを起動せず、`restingPollMs`から倍々に延ばした間隔で確認する。間隔の上限は`restingPollMaxMs` |
| `skipSuspendedVm` | `false`。`fetch_vms`の状態を見ない | `true`。`vm_state: SUSPENDED`のVMには接続せず、上と同じ間隔で確認する |
| `isNetworkAvailable` | 常に`true` | `false`の間は要求を送らず、`offlinePollMs`ごとに確認し直す |

`vm_state`は公式の文書にない項目ですが、サーバーは送っています。

`retryNow()`は、待機中のときだけ待ちを打ち切ります。ネットワークが戻ったときや、ペアリングが済んだときなどに使ってください。接続中や接続処理の途中に呼んでも、何も起きません。待機中かどうかは`isWaiting`で確認できます。`reconnect()`は、現在の接続を閉じて、待たずに再接続します。

`onEvent`に届く`ServiceEvent`を使うと、状態を画面に表示できます。各イベントの内容は次のとおりです。

| イベント | 内容 |
|---|---|
| `Waiting` | 待機の理由（`WaitReason`の`RETRY`、`UNPAIRED`、`OFFLINE`、`TOKEN`、`NO_VM`、`VM_RESTING`） |
| `VmChosen` | 選んだVMと、`fetch_vms`がそのVMを休止中としているかどうか |
| `Registered` | `connection`（`ServiceConnection`）に、その登録のペアリング、VM、接続先、`LinkSession`が入る。同じVMに通話用の接続を開くときに使える |
| `TokenRefused`、`Disconnected`の`LinkOutcome.UNPAIRED` | ペアリングがなくなったことを示す。SDKはすでにペアリングに印を付けて削除している |

`GadgetService`の`onCommandEvent`も、`LinkSession`と同じ値でコマンドの受信、開始、結果を通知します。

## チャットと添付

`link.sendAndWait(ChatMessage.Text("こんにちは"), sessionId = thread)`は、`ChatResult`を返します。`ChatResult`には、送信の状態、送信確認、途中までの回答、タスクの結果が入ります。`ChatMessage.Image`と`ChatMessage.Voice`も送信できます。`sent == ChatSendState.UNKNOWN`の場合は、すでに送信された可能性があります。アプリは自動で再送しないでください。

別の端末からの会話も表示する場合は、購読ごとに`LiveUsers`と`LiveReplies`を作成し、`subscribeChat`のイベントを`feed`に渡します。アプリから送信する前に、`LiveUsers.beginSend()`を呼んでください。送信に成功したら`finishSend(receipt)`を、失敗したら`finishSend(null)`を呼びます。戻り値の投稿を画面に表示してください。

### chat()の動作

`link.chat("こんにちは")`は、メインチャットの返信のうち、次の2種類を返します。

- 自分の`message.user`に続く返信
- 送信確認IDから親子関係をたどれる返信

受信中の返信は、ほかの利用者が送信した後も、最後まで追跡します。表示できる文がないままタスクが完了した場合は、空のリストを返します。

次の場合、`chat()`は`IOException`を投げます。

- ウィジェットやcommentaryだけを受け取り、タスクが完了する前に購読が切れた場合
- タスクが失敗した場合

全体の期限が切れた場合は、`TimeoutCancellationException`を投げます。同じ接続の同じチャットに対する`chat()`は、1つずつ順番に処理します。順番を待つ時間も`timeoutMs`に含まれます。待っている間に期限が切れた要求は送信しません。

`sessionId`にはサイドチャットのIDも指定できます。この場合、最初の購読がHTTP 404になったときだけ、SDKは1回送信してスレッドを作成し、購読し直します。`link.openSideChat(id).exists`を使うと、スレッドを作成せずに存在を確認できます。

サイドチャットでは、SDKが`chatHistory`で履歴を取得し、返信を照合します。照合に使うのは、セッション、端末、送信確認ID、`root_message_execution_id`です。照合の途中で新しい返信が届いた場合は、履歴を取り直します。返信が落ち着いてから5秒以内に履歴がそろわない場合は、`IOException`を投げます。

### 送信と添付

返信を待たずに送信だけする場合は、`sendChat`を使ってください。WAVの音声メモは`sendVoice(wavBytes, message = "要約して")`で、画像は`sendImage(bytes, "image/png", message = "説明して")`で送信できます。添付のサイズは1バイトから2 MiBまでです。画像の形式は、JPEG、PNG、GIF、WebPに対応しています。音声メモで`voice`を省略した場合は、Museが返信の形式を決めます。

返信を音声で受け取る場合は、`voice = true`を指定してください。返信の`messageId`を`streamTts`に渡すと、MP3の断片を受け取れます。SDKは`/api/voice/tts-stream`を使い、これがHTTP 404を返した場合だけ`/voice/tts-stream`を使います。

### 複数ターンの購読

専用のサイドチャットを複数のターンにわたって購読する場合は、同じ接続の同じスレッドで、1つの`ReplayScope`を共有します。購読が始まったことは、`subscribeChat`の`onOpen`で確認します。その後は、同じコルーチンで次の順に処理してください。

1. ターンごとに`val turn = MuseTurn(id, ownsChat = true, replayScope = scope)`を作成し、受信したイベントを`turn.feed(event)`に渡します。送信後に`turn.acknowledge(receipt)`を呼ぶと、送信確認より前に届いたイベントもターンに反映されます。
2. 同じターンで追加の質問をするときは、送信前に`turn.expectFollowUp()`を呼んでください。追加の質問の送信確認は、`turn.acknowledge(receipt, followUp = true)`に渡します。応答が完了したかどうかは`complete()`で判定できます。空応答の猶予時間が過ぎたかどうかは`settled()`で判定できます。
3. ターンを終えるときは`turn.retire()`を呼んでください。待機中に受け取ったイベントは`scope.observeIdle(event, id)`で記録します。応答を待たない送信は`scope.retireRequest(receipt)`で記録します。SDKは、記録したIDを持つ再送イベントを次のターンから除外します。

## 音声・映像・ウェイクワード

`VoiceCall`と`VideoCall`の`run`は、`VoicePcmSource`と`VoicePcmSink`を受け取ります。アプリは`AndroidMic24kCapture`と`AndroidPcm24kTrack`を用意してください。この2つのクラスは、Androidの音声の時刻情報（`AudioTimestamp`）から入力と出力の遅延を測って報告します。SDKは報告された遅延を2つの用途に使います。1つは、半二重でマイクを止める時間です。もう1つは、通話の終わりに再生の終了を待つ時間です。公式のクライアントも、音声デバイスが報告する遅延を同じように使います。

遅延を測定できない間は、遅延を0として扱います。固定の値を使う場合は、`fixedInputLatencyMs`と`fixedOutputLatencyMs`で渡してください。

`AndroidPcm24kTrack`は、Museの声を`USAGE_ASSISTANT`の音として再生します。Android 11までは、この音の音量は音楽の音量と共通です。通話中に音楽の音量を下げるアプリは、`usage`に別の種類（`AudioAttributes.USAGE_VOICE_COMMUNICATION`など）を渡してください。そうすると、Museの声の大きさを保てます。

WAVファイルを使う場合は、`WavAudio(input, output)`を入力と出力の両方に指定します。音声の形式は、24 kHz、モノラル、PCM16LEです。

録音するアプリは、アプリの`AndroidManifest.xml`で`<uses-permission android:name="android.permission.RECORD_AUDIO" />`を宣言してください。録音しないアプリには不要です。録音の前に、実行時の権限を取得してください。通話が終わったら、入力と出力を閉じてください。

映像を受け取るには、`VideoH264Sink`を実装するか、`AndroidH264SurfaceDecoder.attachSurface`を使います。終了時は`release()`を呼んでください。

`AvatarSync.sync`は、アバターの静止画と状態別のMP4を、アプリ専用の保存先に同期します。静止画の希望サイズは`stillEdge`で指定します。明るい配色を優先するかどうかは`preferLight`で指定します。

`soundPlayCommand`は、同じVMからMP3（最大512 KiB）を取得し、最大30秒再生するコマンドです。このコマンドは、再生が始まった時点で成功を返します。`AndroidSoundPlayer`は、音の再生中も存続するオブジェクト（サービスなど）に持たせてください。登録には`commands = { listOf(soundPlayCommand(player)) }`を使います。ダウンロード中や再生中に次の要求が届いた場合、SDKは`busy`で応答します。通話を始めるときは、`interrupt()`を呼んで、取得中の要求と再生を止めます。`close()`は準備中の処理と再生を止めます。プレーヤーを使い終えるときに呼んでください。

`WakeWordDetector`には、24 kHzのモノラル音声を`ShortArray`で渡してください。使い終えたら`close()`を呼んでください。

## サイドチャットで通話する

`vmId`には、接続先のVMのIDを渡します。`threadId`には、アプリが選んだサイドチャットのIDを渡します。メインチャットで通話するときは`null`にします。空文字や空白だけの値は受け付けません。通話の`callId`や、準備応答の`sessionId`を、チャットのIDとして使わないでください。

```kotlin
import io.github.muserooms.muse.audio.AndroidMic24kCapture
import io.github.muserooms.muse.audio.AndroidPcm24kTrack
import io.github.muserooms.muse.protocol.GadgetStateStore
import io.github.muserooms.muse.protocol.VoiceCall
import io.github.muserooms.muse.protocol.withCallSession

// アプリで録音の許可を取得してから呼ぶ。
suspend fun talk(store: GadgetStateStore, vmId: String, threadId: String?): String =
    store.withCallSession(vmId) { link ->
        AndroidMic24kCapture().use { mic ->
            AndroidPcm24kTrack().use { speaker ->
                val call = VoiceCall(
                    session = link,
                    deviceId = link.device.nodeId,
                    threadId = threadId,
                    screen = true,
                )
                call.run(mic, speaker)
            }
        }
    }
```

`withCallSession`は、現在のペアリングを読み直します。指定したVMが1件だけ見つかったときに、通話用の接続を開きます。この接続では、通常のデバイス登録は行いません。通話用の`appId`の既定値は`hatch-web`です。数値を指定するときは、正の符号付き64ビット整数を10進数で書いてください。

音声通話では、指定したチャットと準備応答の`thread_id`が一致してから、`VoiceCallEvent.Ready`が通知されます。チャットを指定しない場合は、Muse側が割り当てた`thread_id`が`call.threadId`と終了本文に入ります。指定したチャットと違う場合、通話は失敗し、別のチャットには発信しません。

映像通話には、`VideoCall(session = link, deviceId = link.device.nodeId, videoSink = decoder, threadId = threadId)`を使います。JOINの中身、HTTPの本文、終了要求には、同じチャットの指定が使われます。画面に表示するには`AndroidH264SurfaceDecoder`を、Annex B形式で保存するには`VideoStream`を使います。両方に同時に出力するときは`VideoOutputs`を使います。保存が完了したかどうかと、`error`、`dropped`を確認してください。デコーダーやファイルは、アプリが解放します。

## 通話の入力と既定値

| 項目 | 説明 |
|---|---|
| 画面と無音終了 | 音声通話の`screen`の既定値は`false`です。画面のある端末では、`true`を明示してください。アプリ独自の短いカウントダウンを使う場合は、`silenceTimer`を渡します。 |
| 期限 | 既定値は、無音45秒、全体300秒、準備35秒、終了処理10秒です。映像通話には、メディアが届かないときの期限もあり、既定値は10秒です。引数名は順に`idleTimeoutSec`、`overallTimeoutSec`、`readyTimeoutSec`、`cleanupTimeoutSec`、`mediaTimeoutSec`です。 |
| PCM入力 | 24 kHz、モノラル、PCM16LEです。自作のマイク入力では、`VoicePcmSource.realtime = true`を明示してください。SDKは、ライブ入力では保留中の音声を捨て、有限の入力では待機します。入力をキューで渡す場合は、残量がゼロのときも`backlogBytes()`で報告してください。`null`は、キューがないことを表します。入出力の遅延は、`VoicePcmSource.inputLatencyMs`と`VoicePcmSink.outputLatencyMs`で報告します（最大2000 ms）。SDKはこの値を、半二重での入力の抑止と、通話終了時の再生待ちに使います。マイクは、`AndroidMic24kCapture(deviceRate = ...)`で、16000、24000、48000 Hzのどれかで開きます。マイクが実際に動いているサンプリング周波数で開くと、Androidの線形補間によるリサンプリングを通らずに済みます。その周波数は`AndroidMic24kCapture.nativeInputRate()`で調べられます。`captureRateFor()`を使うと、開くときの周波数に変換できます。 |
| ペアリング状態 | `GadgetStateStore.pairingState()`で、`GONE`、`VALID`、`INVALID`、`UNCLEAR`、`REJECTED`を区別できます。Muse側で削除または失効したペアリングは、`reject()`で`rejected.json`に記録されます。記録されたペアリングでは、再起動後も再接続しません。解除の通知を受けた直後に処理するには、`LinkSession`の`onUnpaired`を使います。 |
| マイク | 既定は半二重です。ヘッドホンなどで全二重にする場合は、`halfDuplex = false`にします。Museの返事の途中の間でもマイクを閉じておくには、`holdMicDuringReply = true`にします（音声通話のみ）。`micThreshold`は0〜32767で、0にすると無効です。閾値を設定すると、送信した発話を収録した時点から400ミリ秒の間は、小さな声も通します。保留などで送信前に捨てた発話では、この期間は延びません。音声通話で`collectMicStats = true`にすると、`micStats`を参照できます。送信前に捨てた音声は、`sentSamples`ではなく`gatedSamples`と`gatedSeconds`に入ります。 |
| WAV入力 | `data`の長さが`0xffffffff`か`0x7fffffff`のとき、`WavAudio`は入力の終わりまで読みます。このとき最後のサンプルが1バイトしかないと、`nextFrame()`が`IllegalArgumentException`を投げます。長さが確定している入力で、必要なサンプルが足りない場合も同じです。通話中の読み取りエラーにも備えてください。 |
| イベント | `ResponseStarted`、`ResponseDone`、`AudioChunk`を処理してください。`PlaybackFlushed.responseIds`は、破棄された応答を表します。`AudioChunk.offset`の単位はサンプル数です。コールバックの中で、録音や再生を待たないでください。 |

ウェイクワードで待ち受ける場合は、アプリが`WakeWordDetector`の`listenForCalls`を明示的に呼びます。感度は`WakeSensitivity`で、モデルは`model`で指定します。使う前に`selfCheck()`を、終わるときに`close()`を呼んでください。指定したモデルで起きたエラーは、そのまま呼び出し元に返ります。

ウェイクワードで通話を始めると、誤検出だった場合でも、通話が終わるまでマイクの音声が送信されます。そのため、待ち受けを無効にしたときは、発信の準備と通話も止められるようにしてください。それには、`onWake`から同じコルーチンの中で通話を実行します。待ち受けを止めるときは、`listenForCalls`のジョブをキャンセルし、終了を待ちます。

`onWake`の中では、VMと所有者をもう一度確認してください。通話の入力には、`WakeWordInput.nextFrame()`と`backlogBytes()`を渡します。`wakePreRollBytes`には`preRollBytes`を指定します。ウェイクワードの部分を送らない場合も、`null`ではなく0を指定します。音声通話は、プリロールのあとに送る音声で5秒間発話がないと、`no_speech`で終了します。手動で発信する場合は、`wakePreRollBytes = null`にします。ライブ音声の開始を待つバッファが上限を超えると、`WakeWordBacklogException`が発生します。検出器を待ち受けに戻す前に、通話が終わったことを確認してください。

## 終了と接続の扱い

音声通話と映像通話に共通する操作は、`RealtimeCall`で扱えます。`bargeIn()`はsuspend関数なので、通話に結びついたコルーチンの中で呼んでください。映像に固有の`requestKeyframe()`は、`VideoCall`で呼びます。

通話のインスタンスは1回しか使えません。利用者が通話の終了を選んだら、アプリは`requestHangup()`を呼びます。`run`は終了理由を返します。準備に失敗した場合や、終了を確認できない場合は、例外を投げます。外側からキャンセルされた場合は、そのキャンセルをそのまま伝えてください。

`admissionSent`は、開始要求の送信を試みたかどうかを表します。準備の通知を受け取れなかった場合でも、アプリは新しい通話を自動で発信しないでください。`endCallAcknowledged`と、音声通話の`mediaDrainIncomplete`は、別々に確認します。処理中に例外が起き、終了処理も失敗した場合は、元の例外が投げられます。終了処理の失敗の内容は、`cleanupError`で確認できます。

`onRemoteCleanupFailed`で受け取った終了本文を再送するときは、同じ所有者の同じVMにだけ送ってください。バイト列は変更せずに送ります。終了を確認できたとみなせるのは、`LinkSession.sendEndCall(body, timeoutMs)`が`EndCallResult.ACKNOWLEDGED`を返したときだけです。`REJECTED`はHTTP 4xxを表し、`UNCONFIRMED`はそれ以外の確認できない応答を表します。通信の失敗やキャンセルは、例外として伝わります。本文や認証情報は、ログに残さないでください。

登録用の接続を何度も張り直すアプリでは、`GadgetService`を使うか、接続の間で`CommandSlots`を共有してください。`device.health`はSDKに組み込まれています。ガイドを提供しない場合は、`guide = null`にし、`capabilities`も省略します。クラッシュレポートは任意です。

`streamHttp`は、応答の順序と上限を検査します。ストリームのHTTP要求が拒否されたときは、`HttpStatusException`の状態コードと、長さを制限した本文を確認してください。送信したチャットが成功したかどうかを区別するには、`sendAndWait`を使います。結果の`ChatResult.problem`と`partial`を確認してください。

## 設定のやり直しと独自のプレーヤー

`start(force = true)`は、BLEで設定をやり直すときだけ使います。既定のモードでは、端末の今のネットワーク接続でVMへの接続を確認します。Wi-Fiの設定をアプリに任せる場合は、`mode = ProvisioningMode.CONFIGURE_WIFI`と`wifiSetup`を一緒に渡してください。`TOKENS_ONLY`では接続を確認しないため、`SavedPairing.vmVerifiedAtSetup`が`false`になります。

独自の`SoundPlayer`には`interruptions: Long`を持たせます。通話の開始、ミュート、停止のたびに、この値を増やしてください。`play(mp3, limitMs, beforeStart)`では、準備が終わったあと、再生の直前に`beforeStart()`を呼びます。ミュート中は、状態として`State.MUTED`を返します。上限は、MP3が512 KiB、ダウンロードが45秒、再生が30秒です。取得が終わる前に中断された場合も、古い音を再生しないでください。

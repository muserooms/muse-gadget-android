# 使い方

[muse-gadget-android](../../README.md)の使い方をまとめます。公式仕様の要約は[protocol-spec.md](protocol-spec.md)、公式との違いは[conformance.md](conformance.md)にあります。フォーク元（nuitsjp/muse-gadget-android）からの変更点は[fork-changes.md](fork-changes.md)を参照してください。v0.1.0以降のAPIの変更と通話の例は[migration.md](migration.md)、検証の手順は[muse-protocol-scope.md](muse-protocol-scope.md)にあります。

## 導入

必要なモジュールを、[JitPack](https://jitpack.io/#muserooms/muse-gadget-android)から同じバージョンで取得してください。バージョンには、このリポジトリのタグ（`v0.4.0`など）を指定します。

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
    val version = "v0.4.0"
    implementation("com.github.muserooms.muse-gadget-android:media-rtc:$version")
    implementation("com.github.muserooms.muse-gadget-android:wakeword:$version")
}
```

テキストでの対話だけなら、`com.github.muserooms.muse-gadget-android:core:$version`の指定で足ります。ソースをgit submoduleとして取り込み、`includeBuild`の`dependencySubstitution`で同じ座標を置き換えることもできます。

## ペアリングと保存

### 保存先

`GadgetStateStore`には、アプリ専用でバックアップの対象外になるディレクトリを渡してください。たとえば`GadgetStateStore(File(context.noBackupFilesDir, "muse"))`のように指定します。`sealer`を指定しなければ、保存内容は平文です（暗号化については次の段落を参照）。利用者間で共有したり、ログに出力したりしないでください。

SDKトークンとペアリングの情報（デバイスのアクセストークンとリフレッシュトークン）は、暗号化して保存できます。`GadgetStateStore(dir, sealer = AndroidKeystoreSealer())`のように指定してください。`AndroidKeystoreSealer`は、Android Keystoreの中から出ない鍵でAES-256-GCMの暗号化をします。鍵はアプリのものなので、ほかのアプリやファイルのコピーからは読めません。ただし、鍵がハードウェア（TEEなど）で守られるかは端末によります。ソフトウェアのKeystoreの端末では、rootを取られると鍵も読み出せます。端末テストの`reportsWhereTheKeyIsKept`を実行すると、logcatのタグ`MuseKeystore`で確かめられます。暗号化を指定する前に平文で保存したファイルは、保存先を開いたときに暗号化し直します。鍵がなくなった場合（アプリのデータを消したときなど）、トークンは未登録、ペアリングは読めない状態になるので、登録とペアリングをやり直してください。Keystoreが一時的に失敗したときは、ペアリングを消えたものとは扱わず、しばらく待ってから読み直します。独自の暗号化を使う場合は、`SecretSealer`を実装します。二度と開けないデータには`AEADBadTagException`などを投げてください。それ以外の例外は、一時的な失敗として扱います。これは公式のSDKにない機能です。1つの保存先には、同じインスタンスを使い続けます。

### BLEペアリング

`AndroidBlePairingServer`を使うには、Bluetoothが有効で、BLE Peripheralとして動作できる端末が必要です。Android 12以降では、アプリが`BLUETOOTH_CONNECT`と`BLUETOOTH_ADVERTISE`を実行時に要求してください。

ペアリングのたびにインスタンスを作成し、`start()`を呼んでください。読み込める登録が既にある場合は、`AlreadyPairedException`が発生します。`store.hasUnreadablePairing()`が真の場合は、以前の登録を読み込めないことを画面に表示してください。そのうえで、利用者の操作を受けてから`start()`を呼びます。以前の登録は、`start()`を呼んだ時点では消えず、新しい登録が保存された時点で置き換わります。`start(force = true)`は、利用者が再設定を選んだときだけ使ってください。

受付中は、端末のBluetooth名を一時的に変更します。元の名前が空の場合や変更できない場合は、端末名を含めずにアドバタイズします。このときアプリから検出できるかどうかは、端末とスキャン条件次第です。

受付を終えるときは`stop()`を呼んでください。Bluetoothがオフの場合は、同じプロセスが次にBluetoothの有効化を受け取った時点で名前を戻します。名前を戻す前にプロセスが終了した場合や、権限が取り消された場合は、元の名前に戻せません。

### SDKトークン

SDKトークンを使う場合は、ペアリングを開始する前に`store.saveSdkToken(...)`を実行してください。トークンは、`confirm_app`の確認後に送る暗号化ステータスに含まれます。

### 接続の確認

直接接続の到達確認では、DNSが返したIPv4とIPv6のアドレスを順に試し、成功した時点で終了します。既定の制限時間5秒は、名前解決と各候補への接続の合計です。HTTPプロキシを使う場合の判定基準は、CONNECTの結果です。端末側では、接続や名前解決、VM取得、認証拒否などの失敗箇所を`onStatusUpdate`で確認できます。

既定の`ProvisioningMode.CURRENT_CONNECTION`では、現在のネットワークでAPIへの到達とVM一覧を確認します。このとき`ssid`と`password`には文字列が必須ですが、値は接続に使いません。トークンだけを保存する場合は`TOKENS_ONLY`を指定し、`ssid`と`password`は両方とも空文字にするか省略してください。

新しいネットワークに接続する場合は、`CONFIGURE_WIFI`と`WifiSetup`を渡します。`WifiSetup`は、指定された認証方式で接続できた場合だけ`true`を返してください。失敗したときに`failureReason()`で理由（`WifiFailure.NOT_FOUND`、`WRONG_PASSWORD`など）を返すと、その理由が`wifi_failed`の理由としてMuseアプリに届きます。必要な権限と利用者の同意は、アプリ側で取得してください。

### トークンの更新とVMの起動

単回使用トークンの更新には`store.refresh(pairing)`を、VMの起動には`store.wake(pairing, vmId)`を使います。トークンを更新した後は、ペアリング情報を読み直してください。別プロセスや複製した保存先から、同じトークンを同時に更新しないでください。

### 持ち主のデータ

ペアリングの持ち主に属するアプリのファイルやフォルダは、`GadgetStateStore(dir, ownerData = listOf(...), onOwnerGone = { ... })`で渡してください。Museが作った画面や保存した設定などが該当します。ペアリングがなくなると、渡したファイルが削除され、その後に`onOwnerGone`が呼ばれます。ペアリングがなくなるのは、解除、Museからの拒否、トークンの失効、新しいペアリングによる置き換えのときです。公式のLinuxクライアントも、前の持ち主のファイルを次の持ち主に残しません。

`onOwnerGone`は保存先のロックの中で呼ばれるため、処理は短く終えてください。保存先のフォルダ自体や、保存先を含むフォルダは`ownerData`に渡せません。

## Linkでの対話例

ペアリング済みの端末から、サイドチャットに1件送信する例です。`thread`には、アプリが用意した空でないスレッドIDを渡します。接続を維持するアプリでは、`run`の終了結果（`LinkOutcome`）に応じて再接続や再認証を行ってください。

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

`Command`のハンドラーは、成功時のペイロードを返します。Museに失敗の理由を伝える場合は、`throw CommandFailure("busy", "Wait for playback to finish", JSONObject().put("retry_ms", 500))`のように例外を投げてください。このとき、Museには`{"ok":false,"error":"<メッセージ>"}`と応答します。公式のLinuxクライアントと同じ形です。`payload`を渡した場合は、応答に`payload`も入ります。結果コード（この例では`busy`）はMuseに送らず、アプリの`onCommandEvent`にだけ渡します。Museに届くのはメッセージだけなので、理由と次にすべきことがメッセージだけで分かるように書いてください。メッセージと`payload`には、公開してよい情報だけを入れてください。それ以外の例外では、本文を送信しません。ハンドラーではキャンセル可能な処理を使い、ブロッキング処理は適切なディスパッチャーで実行してください。

### コマンドの名前と制限

コマンド名は、小文字の英数字と下線をドットで区切ったものです。各部分は英字で始め、全体を64文字以内にします。`system.`、`file.`、`device.`、`link.`は予約済みです。SDKは`device.health`を登録し、`guide`がある場合は`device.guide`も登録します。

公式のSkillsの規則では、名前は48バイト、説明は300バイトまでです。規則に合うかどうかは`Command.followsSkillRules`で確認できます。規則に合わないコマンドも登録されます。公式のLinuxクライアントも、この場合に登録を止めません。ただし、Museが説明を切り詰めるおそれがあります。

`device.skills`には、SDKが登録済みコマンドの一覧（`{"v":1,"skills":[...]}`）で応答します。この応答は`device.guide`と同じく同時4件の実行枠の対象外で、すぐに返ります。

結果コードは、公式の`unknown_skill`、`invalid_params`、`busy`、`unsupported`、`failed`、`timeout`を`CommandCodes`にまとめています。登録していないコマンドを受け取ると、Museには`"unknown command"`と応答し、`onCommandEvent`には`unknown_skill`を渡します。`CommandFailure`のコードに使えるのは、英小文字で始まる32文字以内の小文字・数字・下線だけです。それ以外のコードでは`CommandFailure`を作成できません。

実行の制限時間は1〜600,000 msで、既定は30,000 msです。登録時だけは5,000 msが加わります。登録全体が256 KiBに収まらないコマンドの定義は、実行の対象からも外し、`onCommandsOmitted`で通知します。応答全体が96 KiBを超えた場合はエラーです。引数は必須と任意の型を検査し、宣言した項目だけをハンドラーに渡します。

### LinkSessionの扱い

`LinkSession.run`は、1つのインスタンスにつき1回だけ呼んでください。送信に失敗すると接続を破棄するため、再接続するときは新しいインスタンスを作成します。

`LinkSession`の任意の引数`onCommandEvent`で、操作名と結果を確認できます。通知される値は次のとおりです。

| 値 | 通知するとき |
|---|---|
| `received` | 要求を受信したとき |
| `started` | 引数を検査した後、アプリの処理を呼ぶとき |
| `ok` | 処理が終わったとき |
| `dropped` | 応答を破棄したとき |
| エラーコード | 要求を拒否したとき |

登録されていない操作名は`unknown`になります。引数と応答の本文は通知の対象外です。独自のエラーコードには、個人情報を含めないでください。コールバックは短時間で終了してください。

接続を常に維持する場合は、`GadgetService(store, device, commands = { owner -> listOf(read) })`をアプリのコルーチンで`run()`し、終了時に`stop()`を呼んでください。`commands`には、その登録のペアリング（`SavedPairing`）が渡されます。現在の登録済みの接続は、`session`で参照できます。`LinkSession`を直接作り直す場合は、同じ`CommandSlots`を渡してください。切断前から実行中のコマンドも含めて、同時実行を4件に制限できます。詳しくは[常時接続](#常時接続gadgetservice)を参照してください。

### 障害報告

障害報告は任意の機能で、既定では記録も送信もしません。使う場合は、常駐サービスの実行全体を`store.crashReports.trackService { ... }`で囲み、同じ`crashReports`をLinkに渡してください。`GadgetService`では、`reportCrashes = true`を指定してください。

サービスの処理が1つのコルーチンにまとまらないアプリでは、`val run = store.crashReports.watchRun()`で記録を始めます。正常に停止するときは`run.close()`を呼んでください。`store.crashReports.installUncaughtHandler()`を呼ぶと、捕捉されなかった例外も記録してから元のハンドラーに渡します。

送信するのは、理由、回数、バージョン（31文字まで）、稼働秒数、例外のクラス名（表示可能なASCIIで47文字まで）だけです。例外の本文やスタックトレースは送信しません。同じ起動中に終了の記録を残せなかった場合は、`unclean_exit`として扱います。

## 常時接続（GadgetService）

`GadgetService`は、公式のLinuxクライアントの`service.py`と同じ手順で接続を維持します。トークンが3時間経過したら、VMを問い合わせる前にトークンを更新します。更新に失敗した場合の待ち時間は5分です。`fetch_vms`が401を返した場合は一度だけ更新し、拒否が続くときは15秒以上待ちます。

登録から30秒以上続いた接続が閉じた場合は、1秒後に再接続します。それ以外の場合の待ち時間は、2秒から倍々に延びて最大60秒です。VMに到達できない場合（502〜504）は、`POST /vm/wake`でVMを起動します。

公式と異なる動作が必要なアプリは、`policy = ServicePolicy(...)`で設定してください。

| 項目 | 既定値（公式と同じ） | 変更した場合 |
|---|---|---|
| `wakeUnreachableVm` | `true`。到達できないVMを起動する | `false`。VMを起動せず、`restingPollMs`から倍々に延ばした間隔で確認する。間隔の上限は`restingPollMaxMs` |
| `skipSuspendedVm` | `false`。`fetch_vms`の状態を見ない | `true`。`vm_state: SUSPENDED`のVMには接続せず、上と同じ間隔で確認する |
| `isNetworkAvailable` | 常に`true` | `false`の間は要求を送らず、`offlinePollMs`ごとに確認し直す |

`vm_state`は公式の文書にない項目ですが、サーバーは送信しています。

`retryNow()`は、待機中に限り待ちを打ち切ります。ネットワークが戻ったときや、ペアリングが済んだときなどに使ってください。接続中や接続処理の途中に呼んでも効果はありません。待機中かどうかは`isWaiting`で確認できます。`reconnect()`は現在の接続を閉じ、待たずに再接続します。

`onEvent`に届く`ServiceEvent`を使うと、状態を画面に表示できます。各イベントの内容は次のとおりです。

| イベント | 内容 |
|---|---|
| `Waiting` | 待機の理由（`WaitReason`の`RETRY`、`UNPAIRED`、`OFFLINE`、`TOKEN`、`NO_VM`、`VM_RESTING`） |
| `VmChosen` | 選んだVMと、`fetch_vms`がそのVMを休止中としているかどうか |
| `Registered` | `connection`（`ServiceConnection`）に、その登録のペアリング、VM、接続先、`LinkSession`が入る。同じVMに通話用の接続を開くときに使える |
| `TokenRefused`、`Disconnected`の`LinkOutcome.UNPAIRED` | ペアリングがなくなったことを示す。SDKは、ペアリングに印を付けて削除済み |

`onCommandEvent`は、`LinkSession`と同じくコマンドの受信、開始、結果を通知します。

## チャットと添付

`link.sendAndWait(ChatMessage.Text("こんにちは"), sessionId = thread)`は、送信状態、送信確認、途中までの回答、タスクの結果を`ChatResult`で返します。`ChatMessage.Image`と`ChatMessage.Voice`の送信にも対応しています。`sent == ChatSendState.UNKNOWN`の場合は、送信済みの可能性があるため、自動で再送しないでください。

別の端末からの会話も表示する場合は、購読ごとに`LiveUsers`と`LiveReplies`を作成し、`subscribeChat`のイベントを`feed`に渡します。自分で送信する前に`LiveUsers.beginSend()`を呼んでください。送信後は`finishSend(receipt)`を、失敗時は`finishSend(null)`を呼び、戻り値の投稿を画面に表示します。

### chat()の動作

`link.chat("こんにちは")`は、メインチャットで自分の`message.user`に続く返信と、送信確認IDから親子関係をたどれる返信を返します。受信中の返信は、他の利用者が送信した後も最後まで追跡の対象です。表示できる文がないままタスクが完了した場合は、空のリストを返します。

ウィジェットやcommentaryだけを受け取ってタスク完了前に購読が切れた場合と、タスクが失敗した場合は`IOException`になります。全体の期限が切れた場合は`TimeoutCancellationException`です。同じ接続の同じチャットでの`chat()`は、順番に処理されます。順番待ちの時間も`timeoutMs`に含まれ、待機中に期限が切れた要求は送信しません。

`sessionId`にサイドチャットIDを指定した場合、最初の購読がHTTP 404になったときだけ、1回の送信でスレッドを作成して購読し直します。`link.openSideChat(id).exists`を使うと、スレッドを作成せずに存在を確認できます。

サイドチャットでは、`chatHistory`でセッション、端末、送信確認ID、`root_message_execution_id`を照合します。照合中に新しい返信が届いた場合は、履歴の取り直しが発生します。返信が落ち着いてから5秒以内に履歴が揃わない場合は、`IOException`を返します。

### 送信と添付

送信だけを行う場合は`sendChat`を使ってください。WAVの音声ノートは`sendVoice(wavBytes, message = "要約して")`で、画像は`sendImage(bytes, "image/png", message = "説明して")`で送信できます。添付のサイズは1バイトから2 MiBまでです。画像の形式は、JPEG、PNG、GIF、WebPに対応しています。音声ノートで`voice`を省略した場合は、返信の形式をMuseが決めます。

音声で返信を受け取る場合は、`voice = true`を指定してください。返信の`messageId`を`streamTts`に渡すと、MP3の断片を受け取れます。`/api/voice/tts-stream`がHTTP 404を返した場合だけ、`/voice/tts-stream`を使います。

### 複数ターンの購読

専用のサイドチャットを複数ターンにわたって購読する場合は、同じ接続の同じスレッドで1つの`ReplayScope`を共有します。`subscribeChat`の`onOpen`で購読の開始を確認し、同じコルーチンで次の順に処理してください。

1. ターンごとに`val turn = MuseTurn(id, ownsChat = true, replayScope = scope)`を作成し、受信したイベントを`turn.feed(event)`に渡します。送信後に`turn.acknowledge(receipt)`を呼ぶと、送信確認より前に届いたイベントが反映されます。
2. 同じターンで追加の質問をするときは、送信前に`turn.expectFollowUp()`を呼んでください。受信した追加の送信確認は、`turn.acknowledge(receipt, followUp = true)`に渡します。応答の完了は`complete()`で、空応答の猶予時間が過ぎたかどうかは`settled()`で判定できます。
3. ターンを終えるときは`turn.retire()`を呼んでください。待機中のイベントは`scope.observeIdle(event, id)`で、応答を待たない送信は`scope.retireRequest(receipt)`で記録します。記録したIDを持つ再送イベントは、次のターンでは除外されます。

## 音声・映像・ウェイクワード

`VoiceCall`と`VideoCall`の`run`は、`VoicePcmSource`と`VoicePcmSink`を受け取ります。アプリ側で`AndroidMic24kCapture`と`AndroidPcm24kTrack`を用意してください。この2つは、Androidの音声の時刻情報（`AudioTimestamp`）から入力と出力の遅延を測って報告します。報告した遅延は、半二重でマイクを止める時間と、通話の終わりに再生を待つ時間に使われます。これは、公式のクライアントが音声デバイスの報告する遅延を使うのと同じ方式です。

遅延を測定できない間の値は0です。固定の値を使う場合は、`fixedInputLatencyMs`と`fixedOutputLatencyMs`で渡してください。

`AndroidPcm24kTrack`は、Museの声を`USAGE_ASSISTANT`の音として流します。Android 11までは、この音は音楽と同じ音量で鳴ります。通話の間に音楽の音量を下げるアプリは、`usage`で別の種類（`AudioAttributes.USAGE_VOICE_COMMUNICATION`など）を渡すと、Museの声の大きさを保てます。WAVファイルを使う場合は、`WavAudio(input, output)`を入力と出力の両方に指定します。音声の形式は24 kHz、モノラル、PCM16LEです。

録音するアプリだけが、アプリ側の`AndroidManifest.xml`で`<uses-permission android:name="android.permission.RECORD_AUDIO" />`を宣言してください。録音の前に、実行時の権限を取得してください。通話が終わったら、入力と出力を閉じてください。映像には、`VideoH264Sink`の実装か`AndroidH264SurfaceDecoder.attachSurface`を使い、終了時に`release()`を呼んでください。

`AvatarSync.sync`は、アプリ専用の保存先に静止画と状態別のMP4を同期します。静止画の希望サイズは`stillEdge`で、明るい配色を優先するかどうかは`preferLight`で指定できます。

`soundPlayCommand`は、同じVMからMP3（最大512 KiB）を取得し、最大30秒再生します。このコマンドの成功は、再生が始まったことを表します。`AndroidSoundPlayer`は、サービスなど音の再生中も存続するオブジェクトが保持してください。登録には`commands = { listOf(soundPlayCommand(player)) }`を使ってください。ダウンロード中や再生中に届いた要求への応答は`busy`です。通話を開始するときは、`interrupt()`で取得中の要求と再生を止めます。`close()`は準備や再生を停止するため、プレーヤーを使い終えるときに呼んでください。

`WakeWordDetector`には、24 kHzのモノラル音声を`ShortArray`で渡してください。終了時は`close()`を呼んでください。

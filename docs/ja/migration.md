# v0.1.0からの移行

このブランチのAPIと既定値をまとめます。取得するのは、このリポジトリのタグ（`v0.4.0`など）です。使うモジュールは、すべて同じバージョンにそろえてください。フォークで追加したAPIは[fork-changes.md](fork-changes.md)にあります。

v0.4.0では、クラス名とメソッド名を公式に合わせて変更しました。前の名前との対応は、[fork-changes.mdの「名前を公式に合わせた」](fork-changes.md#名前を公式に合わせた)を参照してください。

## サイドチャットで通話する

`vmId`には接続先のVMを、`threadId`にはアプリが選んだサイドチャットのIDを渡します。メインチャットの場合は`null`にします。空文字や空白だけの値は受け付けません。通話の`callId`や準備応答の`sessionId`は、チャットのIDとして使わないでください。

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

`withCallSession`は現在のペアリングを読み直し、VMが1件だけ一致した場合に通話用の接続を開きます。通常のデバイス登録は行いません。通話用の`appId`は、既定で`hatch-web`です。指定する数値は、正の符号付き64ビット整数を10進数で表記してください。

音声通話では、指定先と準備応答の`thread_id`が一致してから`VoiceCallEvent.Ready`を通知します。指定しない場合は、相手が割り当てた`thread_id`を`call.threadId`と終了本文に反映します。指定先と異なる場合は失敗し、別のチャットには発信しません。

映像通話には、`VideoCall(session = link, deviceId = link.device.nodeId, videoSink = decoder, threadId = threadId)`を使います。JOINの内部、HTTPの本文、終了要求には同じ指定を使います。表示には`AndroidH264SurfaceDecoder`を、Annex B形式での保存には`VideoStream`を使います。同時に出力する場合は`VideoOutputs`を使います。保存の完了と`error`、`dropped`を確認してください。デコーダーやファイルは、アプリ側で解放します。

## 入力と既定値

| 項目 | 移行時に確認すること |
|---|---|
| 画面と無音終了 | 音声通話の`screen`は、既定で`false`です。画面付きの端末では`true`を明示してください。アプリ独自の短いカウントダウンを使う場合は、`silenceTimer`を渡します。 |
| 期限 | 無音45秒、全体300秒、準備35秒、終了10秒です。映像通話では、メディアが届かない場合の期限が10秒です。引数名は順に`idleTimeoutSec`、`overallTimeoutSec`、`readyTimeoutSec`、`cleanupTimeoutSec`、`mediaTimeoutSec`です。 |
| PCM入力 | 24 kHz、モノラル、PCM16LEです。自作のマイクでは、`VoicePcmSource.realtime = true`を明示してください。保留中のライブ音声は捨て、有限の入力では待機します。入力をキューで渡す場合は、残量がゼロのときも`backlogBytes()`で報告してください。`null`はキューがないことを表します。入出力の遅延は、`VoicePcmSource.inputLatencyMs`と`VoicePcmSink.outputLatencyMs`で報告します（最大2000 ms）。報告した値は、半二重の抑止と通話終了時の再生待ちに使われます。`AndroidPcm24kTrack`と`AndroidMic24kCapture`は、`AudioTimestamp`から測った値を報告します。測定できない間は0です。固定の値は、`AndroidPcm24kTrack(fixedOutputLatencyMs = ...)`と`AndroidMic24kCapture(fixedInputLatencyMs = ...)`で渡します。この引数名はv0.4.0で変わりました。Museの声は、既定で`USAGE_ASSISTANT`の音として流れます。`AndroidPcm24kTrack(usage = ...)`で別の種類にできます。マイクは`AndroidMic24kCapture(deviceRate = ...)`で、16000、24000、48000 Hzのどれかで開きます。マイクが実際に動いている周波数で開くと、Androidの直線補間による変換を通らずに済みます。その周波数は`AndroidMic24kCapture.nativeInputRate()`で調べられ、`captureRateFor()`で開く周波数に直せます。 |
| ペアリング状態 | `GadgetStateStore.pairingState()`で、`GONE`、`VALID`、`INVALID`、`UNCLEAR`、`REJECTED`を区別できます。Muse側で削除または失効されたペアリングは、`reject()`によって`rejected.json`に記録されます。記録されたペアリングでは、再起動後も再接続しません。`LinkSession`の`onUnpaired`を使うと、解除の通知を受けた直後に処理できます。 |
| マイク | 既定は半二重です。ヘッドホンなどで全二重を使う場合は、`halfDuplex = false`にします。`micThreshold`は0〜32767で、0で無効になります。閾値を設定した場合、送信した発話の収録時点から400ミリ秒は小さな声も通します。保留などで送信前に破棄した発話では、この期間は延びません。音声通話で`collectMicStats = true`にすると、`micStats`を参照できます。 |
| WAV入力 | `WavAudio`は、`data`の長さが`0xffffffff`または`0x7fffffff`の場合、入力の終端まで読み取ります。このとき最後のサンプルが1バイトしかない場合は、`nextFrame()`が`IllegalArgumentException`を送出します。長さが確定している入力で、必要なサンプルが不足する場合も同じです。通話中の読み取りエラーにも対応してください。 |
| イベント | `ResponseStarted`、`ResponseDone`、`AudioChunk`を処理してください。`PlaybackFlushed.responseIds`は、破棄した応答を表します。`AudioChunk.offset`の単位はサンプルです。コールバックの中で、録音や再生を待たないでください。 |

ウェイクワードでの待機を使う場合は、`WakeWordDetector`の`listenForCalls`を明示的に実行してください。感度は`WakeSensitivity`で、モデルは`model`で指定します。使用前に`selfCheck()`を、終了時に`close()`を呼びます。指定したモデルで起きたエラーは、そのまま呼び出し元に返ってきます。

ウェイクワードで通話を開始すると、誤検出の場合でも、通話が終わるまでマイクの入力が送信されます。待機を無効にしたときに、発信の準備と通話も中止できるようにしてください。そのためには、`onWake`から同じコルーチンで通話を実行します。待機を止めるときは、`listenForCalls`のジョブをキャンセルして終了を待ちます。

`onWake`の中で、VMと所有者を確認し直してください。入力には`WakeWordInput.nextFrame()`と`backlogBytes()`を渡し、`wakePreRollBytes`には`preRollBytes`を指定します。ウェイクワードを除いた場合も、値は0とします。音声通話では、プリロール後に送信する音声で5秒間発話がなければ、`no_speech`で終了します。手動で発信する場合は、`wakePreRollBytes = null`にします。ライブ音声の開始待ちバッファが上限を超えた場合は、`WakeWordBacklogException`が発生します。検出器を再び待機させる前に、通話が終了したことを確認してください。

## 終了と接続の扱い

音声通話と映像通話に共通する操作は、`RealtimeCall`で扱えます。`VideoCall.bargeIn()`は、音声通話と同じsuspend関数になりました。従来の同期呼び出しは、通話に紐づくコルーチンの中へ移してください。映像固有の`requestKeyframe()`は、引き続き`VideoCall`で呼び出します。

通話のインスタンスは1回しか使えません。利用者が終了を選んだら、`requestHangup()`を呼びます。`run`の戻り値は終了理由です。準備の失敗や、終了を確認できない場合は例外になります。外側からキャンセルされた場合は、キャンセルをそのまま伝播させてください。

`admissionSent`は、開始要求の送信を試みたことを表します。準備の通知を受け取れなかった場合も、新しい通話を自動で発信しないでください。`endCallAcknowledged`と、音声通話の`mediaDrainIncomplete`は別々に確認します。処理中の例外に加えて終了も失敗した場合は、元の例外が送出されます。終了の失敗の内容は`cleanupError`で確認できます。

`onRemoteCleanupFailed`で受け取った終了本文を再送する場合は、同じ所有者の同じVMにだけ送ってください。元のバイト列は変更しません。終了を確認できたと判断できるのは、`LinkSession.sendEndCall(body, timeoutMs)`の戻り値が`EndCallResult.ACKNOWLEDGED`のときだけです。`REJECTED`はHTTP 4xxを、`UNCONFIRMED`はそれ以外の確認できない応答を表します。通信の失敗やキャンセルは、例外として伝わります。本文や認証情報は、ログに残さないでください。

v0.8.0から、コマンドが失敗したときの応答は、公式のLinuxクライアントと同じ`{"ok":false,"error":"<文字列>"}`になりました。v0.7.0までは`error:{code, message}`でした。`CommandFailure(code, message)`の書き方は変わりませんが、Museに届くのはメッセージだけになります。結果コードで理由を伝えていた場合は、メッセージだけで理由が分かるように書き直してください。結果コードは、これまでどおり`onCommandEvent`で受け取れます。

登録用の接続を何度も張るアプリでは、`GadgetService`を使うか、`CommandSlots`を接続間で共有してください。`device.health`は組み込みです。ガイドを出さない場合は`guide = null`にし、`capabilities`も省略します。障害報告は任意です。

`streamHttp`は、応答の順序と上限を検査します。ストリームのHTTP拒否では、`HttpStatusException`の状態コードと、長さを制限した本文を確認してください。送信したチャットの成否を区別するには、`sendAndWait`を使います。`ChatResult.problem`と`partial`を確認してください。

## 再設定と効果音

BLEの再設定のときだけ、`start(force = true)`を使います。既定では、現在の接続で確認します。Wi-Fiの設定をアプリに任せる場合は、`mode = ProvisioningMode.CONFIGURE_WIFI`と`wifiSetup`を一緒に渡してください。`TOKENS_ONLY`は接続を確認しないため、`SavedPairing.vmVerifiedAtSetup`が`false`になります。

独自の`SoundPlayer`には`interruptions: Long`を持たせ、通話の開始、消音、停止のたびに値を増やしてください。`play(mp3, limitMs, beforeStart)`では、準備が終わった後、再生の直前に`beforeStart()`を呼びます。消音中は`State.MUTED`を返します。上限は、MP3が512 KiB、ダウンロードが45秒、再生が30秒です。取得が終わる前に中断された場合も、古い音を再生しないでください。

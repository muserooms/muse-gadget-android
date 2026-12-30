# v0.1.0からの移行

この文書では、このブランチのAPIと既定値をまとめます。アプリが取得するのは、このリポジトリのタグ（`v0.10.0`など）です。使うモジュールは、すべて同じバージョンにそろえてください。このフォークで追加したAPIは、[fork-changes.md](fork-changes.md)で説明しています。

v0.4.0で、クラス名とメソッド名を公式に合わせて変えました。前の名前との対応は、[fork-changes.mdの「名前を公式に合わせた」](fork-changes.md#名前を公式に合わせた)を参照してください。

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

## 入力と既定値

| 項目 | 移行時に確認すること |
|---|---|
| 画面と無音終了 | 音声通話の`screen`の既定値は`false`です。画面のある端末では、`true`を明示してください。アプリ独自の短いカウントダウンを使う場合は、`silenceTimer`を渡します。 |
| 期限 | 既定値は、無音45秒、全体300秒、準備35秒、終了処理10秒です。映像通話には、メディアが届かないときの期限もあり、既定値は10秒です。引数名は順に`idleTimeoutSec`、`overallTimeoutSec`、`readyTimeoutSec`、`cleanupTimeoutSec`、`mediaTimeoutSec`です。 |
| PCM入力 | 24 kHz、モノラル、PCM16LEです。自作のマイク入力では、`VoicePcmSource.realtime = true`を明示してください。SDKは、ライブ入力では保留中の音声を捨て、有限の入力では待機します。入力をキューで渡す場合は、残量がゼロのときも`backlogBytes()`で報告してください。`null`は、キューがないことを表します。入出力の遅延は、`VoicePcmSource.inputLatencyMs`と`VoicePcmSink.outputLatencyMs`で報告します（最大2000 ms）。SDKはこの値を、半二重での入力の抑止と、通話終了時の再生待ちに使います。`AndroidPcm24kTrack`と`AndroidMic24kCapture`は、`AudioTimestamp`で測った値を報告します。測定できない間は0を報告します。固定の値を使うときは、`AndroidPcm24kTrack(fixedOutputLatencyMs = ...)`と`AndroidMic24kCapture(fixedInputLatencyMs = ...)`で渡します。この引数名はv0.4.0で変わりました。Museの声は、既定では`USAGE_ASSISTANT`の音声として再生されます。`AndroidPcm24kTrack(usage = ...)`で別の種類に変えられます。マイクは、`AndroidMic24kCapture(deviceRate = ...)`で、16000、24000、48000 Hzのどれかで開きます。マイクが実際に動いているサンプリング周波数で開くと、Androidの線形補間によるリサンプリングを通らずに済みます。その周波数は`AndroidMic24kCapture.nativeInputRate()`で調べられます。`captureRateFor()`を使うと、開くときの周波数に変換できます。 |
| ペアリング状態 | `GadgetStateStore.pairingState()`で、`GONE`、`VALID`、`INVALID`、`UNCLEAR`、`REJECTED`を区別できます。Muse側で削除または失効したペアリングは、`reject()`で`rejected.json`に記録されます。記録されたペアリングでは、再起動後も再接続しません。解除の通知を受けた直後に処理するには、`LinkSession`の`onUnpaired`を使います。 |
| マイク | 既定は半二重です。ヘッドホンなどで全二重にする場合は、`halfDuplex = false`にします。Museの返事の途中の間でもマイクを閉じておくには、`holdMicDuringReply = true`にします（音声通話のみ）。`micThreshold`は0〜32767で、0にすると無効です。閾値を設定すると、送信した発話を収録した時点から400ミリ秒の間は、小さな声も通します。保留などで送信前に捨てた発話では、この期間は延びません。音声通話で`collectMicStats = true`にすると、`micStats`を参照できます。送信前に捨てた音声は、`sentSamples`ではなく`gatedSamples`と`gatedSeconds`に入ります。 |
| WAV入力 | `data`の長さが`0xffffffff`か`0x7fffffff`のとき、`WavAudio`は入力の終わりまで読みます。このとき最後のサンプルが1バイトしかないと、`nextFrame()`が`IllegalArgumentException`を投げます。長さが確定している入力で、必要なサンプルが足りない場合も同じです。通話中の読み取りエラーにも備えてください。 |
| イベント | `ResponseStarted`、`ResponseDone`、`AudioChunk`を処理してください。`PlaybackFlushed.responseIds`は、破棄された応答を表します。`AudioChunk.offset`の単位はサンプル数です。コールバックの中で、録音や再生を待たないでください。 |

ウェイクワードで待ち受ける場合は、アプリが`WakeWordDetector`の`listenForCalls`を明示的に呼びます。感度は`WakeSensitivity`で、モデルは`model`で指定します。使う前に`selfCheck()`を、終わるときに`close()`を呼んでください。指定したモデルで起きたエラーは、そのまま呼び出し元に返ります。

ウェイクワードで通話を始めると、誤検出だった場合でも、通話が終わるまでマイクの音声が送信されます。そのため、待ち受けを無効にしたときは、発信の準備と通話も止められるようにしてください。それには、`onWake`から同じコルーチンの中で通話を実行します。待ち受けを止めるときは、`listenForCalls`のジョブをキャンセルし、終了を待ちます。

`onWake`の中では、VMと所有者をもう一度確認してください。通話の入力には、`WakeWordInput.nextFrame()`と`backlogBytes()`を渡します。`wakePreRollBytes`には`preRollBytes`を指定します。ウェイクワードの部分を送らない場合も、`null`ではなく0を指定します。音声通話は、プリロールのあとに送る音声で5秒間発話がないと、`no_speech`で終了します。手動で発信する場合は、`wakePreRollBytes = null`にします。ライブ音声の開始を待つバッファが上限を超えると、`WakeWordBacklogException`が発生します。検出器を待ち受けに戻す前に、通話が終わったことを確認してください。

## 終了と接続の扱い

音声通話と映像通話に共通する操作は、`RealtimeCall`で扱えます。`VideoCall.bargeIn()`は、音声通話と同じくsuspend関数になりました。これまで同期的に呼んでいた箇所は、通話に結びついたコルーチンの中へ移してください。映像に固有の`requestKeyframe()`は、これまでどおり`VideoCall`で呼びます。

通話のインスタンスは1回しか使えません。利用者が通話の終了を選んだら、アプリは`requestHangup()`を呼びます。`run`は終了理由を返します。準備に失敗した場合や、終了を確認できない場合は、例外を投げます。外側からキャンセルされた場合は、そのキャンセルをそのまま伝えてください。

`admissionSent`は、開始要求の送信を試みたかどうかを表します。準備の通知を受け取れなかった場合でも、アプリは新しい通話を自動で発信しないでください。`endCallAcknowledged`と、音声通話の`mediaDrainIncomplete`は、別々に確認します。処理中に例外が起き、終了処理も失敗した場合は、元の例外が投げられます。終了処理の失敗の内容は、`cleanupError`で確認できます。

`onRemoteCleanupFailed`で受け取った終了本文を再送するときは、同じ所有者の同じVMにだけ送ってください。バイト列は変更せずに送ります。終了を確認できたとみなせるのは、`LinkSession.sendEndCall(body, timeoutMs)`が`EndCallResult.ACKNOWLEDGED`を返したときだけです。`REJECTED`はHTTP 4xxを表し、`UNCONFIRMED`はそれ以外の確認できない応答を表します。通信の失敗やキャンセルは、例外として伝わります。本文や認証情報は、ログに残さないでください。

v0.8.0から、コマンドが失敗したときの応答は、公式のLinuxクライアントと同じ`{"ok":false,"error":"<文字列>"}`になりました。v0.7.0までは`error:{code, message}`でした。`CommandFailure(code, message)`の書き方は変わりませんが、Museに届くのはメッセージだけです。結果コードで理由を伝えていた場合は、メッセージだけで理由が分かるように書き直してください。結果コードは、これまでどおり`onCommandEvent`で受け取れます。

登録用の接続を何度も張り直すアプリでは、`GadgetService`を使うか、接続の間で`CommandSlots`を共有してください。`device.health`はSDKに組み込まれています。ガイドを提供しない場合は、`guide = null`にし、`capabilities`も省略します。クラッシュレポートは任意です。

`streamHttp`は、応答の順序と上限を検査します。ストリームのHTTP要求が拒否されたときは、`HttpStatusException`の状態コードと、長さを制限した本文を確認してください。送信したチャットが成功したかどうかを区別するには、`sendAndWait`を使います。結果の`ChatResult.problem`と`partial`を確認してください。

## 再設定と効果音

`start(force = true)`は、BLEで設定をやり直すときだけ使います。既定のモードでは、端末の今のネットワーク接続でVMへの接続を確認します。Wi-Fiの設定をアプリに任せる場合は、`mode = ProvisioningMode.CONFIGURE_WIFI`と`wifiSetup`を一緒に渡してください。`TOKENS_ONLY`では接続を確認しないため、`SavedPairing.vmVerifiedAtSetup`が`false`になります。

独自の`SoundPlayer`には`interruptions: Long`を持たせます。通話の開始、ミュート、停止のたびに、この値を増やしてください。`play(mp3, limitMs, beforeStart)`では、準備が終わったあと、再生の直前に`beforeStart()`を呼びます。ミュート中は、状態として`State.MUTED`を返します。上限は、MP3が512 KiB、ダウンロードが45秒、再生が30秒です。取得が終わる前に中断された場合も、古い音を再生しないでください。

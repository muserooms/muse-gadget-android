# フォーク元からの変更

[muserooms/muse-gadget-android](https://github.com/muserooms/muse-gadget-android)は、[nuitsjp/muse-gadget-android](https://github.com/nuitsjp/muse-gadget-android)のフォークです。

作業用のブランチは`main`です。フォーク元の`main`は、そのままブランチ`upstream`に置いています。このリポジトリは、フォーク元のv0.3.0候補から作りました（[PR #2](https://github.com/nuitsjp/muse-gadget-android/pull/2)、ブランチ`sdk-release/v0.3.0`、コミット`6f72bfc`）。PR #2は、フォーク元ではまだマージされていません。

フォーク元にない変更は次のとおりです。

## 公式仕様に合わせた修正

[conformance.md](conformance.md)を書く中で、公式との違いが見つかりました。次の表は、その違いを直した修正です。

| 内容 | 場所 |
|---|---|
| `device.skills`に応答する。公式の結果コードを使う（未知のコマンドには`unknown_skill`、取り消しには`failed`）。失敗時の応答はLinuxクライアントと同じ`{"ok":false,"error":"<文字列>"}`にし、結果コードは`onCommandEvent`にだけ渡す。`CommandCodes`を追加。`CommandFailure`のコードを検査する。`Command.followsSkillRules`を追加 | `core/.../Commands.kt` |
| 暗号化の準備が終わった後のテキストフレームは無視する。128 KiBを超えるメッセージを受けたら接続を閉じる。登録の応答より前に届いたコマンドも実行する | `core/.../LinkSession.kt` |
| `fault.cause`を印字可能なASCII文字で47文字以内に、`version`を31文字以内に収める。`watchRun()`と`installUncaughtHandler()`を追加 | `core/.../CrashReports.kt` |
| ペアリングがなくなったら、所有者のものとしてアプリが指定したデータを消す（`ownerData`、`onOwnerGone`） | `core/.../GadgetStateStore.kt` |
| 入力と出力の遅延を`AudioTimestamp`で測る。`fixedInputLatencyMs`と`fixedOutputLatencyMs`で固定値も指定できる | `media-rtc/.../AndroidAudioEngine.kt` |
| アドバタイズにサービスUUIDと製造者データを入れ、名前はスキャン応答に入れる。以前は逆だった | `core/.../ble/AndroidBleGattServer.kt` |
| `wifi_failed`に理由（`reason`）を付ける。`WifiSetup.failureReason()`と`WifiFailure`を追加 | `core/.../BlePairing.kt` |
| 廃止されたルート証明書（emSign Root CA - C1、emSign ECC Root CA - C3）を経由する接続では警告を出す | `core/.../MuseTrustManager.kt` |
| Opusのエンコードとデコードに、AndroidのMediaCodecを使う。`libmuse_opus.so`を削除し、`media-rtc`にネイティブコードはなくなった。libopusは、PCのJVMで動かすテストでだけ使う | `media-rtc/.../MediaCodecOpus.kt` |

## 名前を公式に合わせた

v0.4.0で、クラス名とメソッド名を公式のLinuxクライアントに合わせました。古い名前は残していません。

| 前の名前 | 新しい名前 | 公式の名前 |
|---|---|---|
| `RealtimeVoiceCall` | `VoiceCall` | `voice_call.VoiceCall` |
| `RealtimeVideoCall` | `VideoCall` | `video_call.VideoCall` |
| `WakeVmAnswer` | `WakeAnswer` | `muse_api.WakeAnswer` |
| `MuseApi.parseRetryAfterSeconds` | `MuseApi.retryAfterSeconds` | `muse_api.retry_after_s` |
| `LinkSession.openStreamRequest` | `LinkSession.streamRequest` | `LinkSession.stream_request` |
| `CrashReports.startRun` | `CrashReports.watchRun` | `error_report.watch_run` |
| `PairingSession.deviceInfoFields` | `PairingSession.deviceInfo` | `PairingSession.device_info` |
| `Pcm48To24Downsampler`、`Pcm24To48Upsampler` | `Pcm48To24`、`Pcm24To48` | `voice_audio.Pcm48To24` |
| `VoicePcmSink.writePcm`、`flushPcm` | `write`、`flush` | `LiveAudio.write`、`flush` |
| `WakeDetector.feed24k` | `feed` | `WakeWordDetector.feed` |
| `ReconnectDelay.take`（内部） | `Backoff.nextDelay` | `service.Backoff.next_delay` |

公式と違う名前のまま残したものと、その理由は[conformance.md](conformance.md#名前)に書いています。

## アプリ向けに追加した機能

| 内容 | 場所 |
|---|---|
| `GadgetService`に次を追加：`ServicePolicy`（休止中のVMを起動しない、`SUSPENDED`のVMに接続しない、オフラインの間は待つ）、`retryNow()`、`reconnect()`、`isWaiting`、待っている理由（`WaitReason`）、`VmChosen`、登録した接続（`ServiceConnection`）、`onCommandEvent`。`commands`には、その登録のペアリングを渡す | `core/.../GadgetService.kt` |
| SDKトークンとペアリングの情報を、暗号化して保存できる（`SecretSealer`、`AndroidKeystoreSealer`）。指定しなければ、公式と同じく平文で保存する | `core/.../SecretSealer.kt`、`core/.../GadgetStateStore.kt` |
| 音声通話中に利用者が話した内容の文字起こしを、`VoiceCallEvent.UserTranscript`でアプリに渡す | `media-rtc/.../VoiceCall.kt` |
| Museの声を流すときのオーディオの用途（usage）を、`AndroidPcm24kTrack(usage = ...)`で選べる。指定しなければ`USAGE_ASSISTANT`で、公式と同じ | `media-rtc/.../AndroidAudioEngine.kt` |
| 無音が続いたら通話を終えるまでの時間を、アプリから指定できる。指定できるのは、最初の発話までの時間、発話の後の時間、Museが質問した後の時間（次の返事まで）の3つ。既定は7秒、15秒、30秒 | `media-rtc/.../CallSilenceTimer.kt` |
| `VoiceCall(holdMicDuringReply = true)`にすると、半二重のとき、ESP32版と同じく、途中の間も含めてMuseの返事が終わるまでマイクを閉じておく。既定はLinux版と同じ`false` | `media-rtc/.../VoicePlayback.kt`、`VoiceTurns.kt` |

## 不具合と性能の修正

| 内容 | 場所 |
|---|---|
| 暗号化して送るたびに`pairing.json`を読み直していた（通話中は1秒に25回以上）。「有効」と読めた結果だけを覚えておき、`pairing.json`か`rejected.json`のサイズか更新時刻が変わったときだけ読み直す | `core/.../GadgetStateStore.kt` |
| 映像通話のDNSの問い合わせを取り消すと、共有のスレッドに割り込みステータスが残り、次の処理が失敗するおそれがあった。問い合わせは使い捨てのスレッドで行う | `media-rtc/.../RtcVideoCall.kt` |
| 16kHzでしか動かないマイクでは、Androidが24kHzへの変換を線形補間で行う。そのためウェイクワードのスコアが下がり、日本語の発音の「Hey Muse」を検出できないことがあった。マイクを16kHzで開き、音の劣化が少ない方法（ブラックマン型のウィンドウ関数を使ったsincフィルター）で24kHzに変換する（`Pcm16To24`、`AndroidMic24kCapture.nativeInputRate()`） | `media-rtc/.../Pcm16To24.kt`、`media-rtc/.../AndroidAudioEngine.kt` |
| 端末がAudioTrackのバッファを要求より小さく作ると（`USAGE_VOICE_COMMUNICATION`で起きた）、一部しか書き込めず、通話が「Incomplete AudioTrack write」で終わっていた。実際のバッファサイズを`queueCapacityBytes`にする。満杯のときは40ミリ秒まで待ち、書けなかった分は捨てて通話を続ける | `media-rtc/.../AndroidAudioEngine.kt` |
| 無音のタイマーは、Museの返事を最後まで流し終えてから動かし始める。以前は、聞こえる大きさの音が出ていないだけで数え始めていた。そのため長い返事の途中（文の切れ目や、確定待ちの間、端末のバッファに音声が残っている間）で数え始め、話の途中で通話が終わることがあった（`VoicePlayback.replying`。最後に聞こえる音が出てから10秒まで） | `media-rtc/.../VoicePlayback.kt`、`VoiceCall.kt` |
| マイクに音が入るだけで無音のタイマーのカウントダウンが止まり、騒がしい部屋では通話が終わらないことがあった。サーバーが発話と認めた音だけを、発話が続いている間だけ数える（`CallerSpeech`） | `media-rtc/.../CallerSpeech.kt`、`VoiceCall.kt` |
| 映像通話では、サーバーが何を発話と認めたかを知らせない。そのため、約0.3秒続いた音だけを発話として数える。それより短い音ではカウントダウンを取り消さず、言葉が続くかを3秒待つ（`RoomSound`） | `media-rtc/.../RoomSound.kt`、`VideoCall.kt` |
| 通話全体の上限（`overallTimeoutSec`）に達したとき、Museがまだ話しているか処理中、または利用者が話している間は、最大2分待ってから通話を終える（`overallDue`、`OVERALL_GRACE_MS`）。公式は話の途中でも切る | `media-rtc/.../OverallLimit.kt`、`VoiceCall.kt`、`VideoCall.kt` |
| macOSでは127.0.0.2に到達できないため、`ApiReachabilityTest`のその組み合わせを飛ばす | `core/src/test/.../ApiReachabilityTest.kt` |
| 映像のデコーダーに空きがなくフレームを渡せなかったとき、後のフレームをそのまま続けてデコードし、画面が乱れることがあった。次のキーフレームを要求し、届くまで待つ | `media-rtc/.../AndroidH264SurfaceDecoder.kt` |
| 制御ストリームが403で拒否されたとき、接続が切れた場合と同じ扱いをしていた。Linux版と同じく15秒以上待つ | `core/.../LinkSession.kt` |
| JSONの値が`null`のとき、Androidの`optString`が「null」という文字として返していた。値がないものとして扱う | `core/.../MuseTurn.kt`（`text`）と、その呼び出し元 |
| Museが完了を個別に知らせない質問や、サーバーが取り消した発話があると、全体の上限まで音声通話が終わらず、マイクも開いたままだった。ESP32版と同じ数え方にした。Linux版では開いたままになる | `media-rtc/.../VoiceTurns.kt` |
| 前に頼んだ作業の結果が次の質問の後に届くと捨てていた。また、話し終えた返事の最後が、次の返事で切れていた。ESP32版の規則に合わせ、どちらも最後まで流す。Linux版では捨てる | `media-rtc/.../VoiceCall.kt`（`ReplyGate`） |
| 再生待ちの返事が5秒分を超えると、通話が終わっていた。ESP32版と同じく、残りはストリームで待たせる。Linux版では通話が終わる | `media-rtc/.../VoiceCall.kt`、`VoicePlayback.kt` |
| 返事の最初の音が届くとすぐに流していたので、続きが少し遅れるだけで途切れ、短い雑音のように聞こえた。ESP32版と同じく、60ミリ秒分がたまってから流し始め、途切れた後もためてから流す。Linux版ではすぐに流す | `media-rtc/.../VoicePlayback.kt` |
| 映像の通話も同じ。音はUDPで届き、端末は映像の復号も同時に行うため、100ミリ秒分がたまってから流し始め、途切れた後もためてから流す | `media-rtc/.../VideoPlayback.kt` |
| UDPで通信エラーが1回起きると、映像通話が終わっていた。Linux版と同じく、一時的なエラーでは終わらない | `media-rtc/.../RtcVideoCall.kt` |
| AndroidのOpusデコーダーが一度失敗すると、映像通話が終わるまで音が出なかった。新しいデコーダーに作り直す | `media-rtc/.../RestartingOpusDecoder.kt` |

## 公開の設定

JitPackのグループは`com.github.muserooms.muse-gadget-android`です。フォーク元のグループは`com.github.nuitsjp.muse-gadget-android`です。バージョンには、このリポジトリのタグ（`v0.10.3`など）を指定します。以前の形式のタグ（`v0.3.0-echo.1`、`v0.3.0-echo.2`、`echo-muse-v0.2.0`）は削除しました。

## フォーク元の新しいバージョンを取り込むとき

フォーク元をリモート`upstream`として追加し、ブランチ`upstream`をフォーク元の`main`まで進めます。その後、それを`main`にマージしてください。

```sh
git remote add upstream https://github.com/nuitsjp/muse-gadget-android
git fetch upstream --tags
git push origin upstream/main:refs/heads/upstream
git switch main
git merge <新しいタグ>
```

フォーク元にも同じ修正が入っていた場合は、コンフリクトした箇所をフォーク元の書き方に合わせてください。その後、`./gradlew test`が通ることを確かめてから、タグを付けます。

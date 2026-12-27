# フォーク元からの変更

[muserooms/muse-gadget-android](https://github.com/muserooms/muse-gadget-android)は、[nuitsjp/muse-gadget-android](https://github.com/nuitsjp/muse-gadget-android)のフォークです。

作業用のブランチは`main`です。フォーク元の`main`は、ブランチ`upstream`にそのまま置いています。このリポジトリは、フォーク元のv0.3.0候補（[PR #2](https://github.com/nuitsjp/muse-gadget-android/pull/2)、ブランチ`sdk-release/v0.3.0`、コミット`6f72bfc`）から作りました。PR #2は、フォーク元ではまだマージされていません。

フォーク元にない変更は次のとおりです。

## 公式仕様に合わせた修正

[conformance.md](conformance.md)の作成中に見つかった、公式との違いを修正しました。

| 内容 | 場所 |
|---|---|
| `device.skills`に応答する。公式の結果コードを使う（未知のコマンドには`unknown_skill`、取り消しには`failed`）。結果コードは`onCommandEvent`にだけ渡し、Museへの失敗の結果はLinuxクライアントと同じ`{"ok":false,"error":"<文字列>"}`にする。`CommandCodes`を追加。`CommandFailure`のコードを検査する。`Command.followsSkillRules`を追加 | `core/.../Commands.kt` |
| 暗号の準備が終わった後のテキストフレームを無視する。128 KiBを超えるメッセージを受けたら接続を閉じる。登録の応答より前に届いたコマンドも実行する | `core/.../LinkSession.kt` |
| `fault.cause`を表示可能なASCIIの47文字以内に、`version`を31文字以内に収める。`watchRun()`と`installUncaughtHandler()`を追加 | `core/.../CrashReports.kt` |
| ペアリングがなくなったときに、持ち主に属するアプリのデータを削除する（`ownerData`、`onOwnerGone`） | `core/.../GadgetStateStore.kt` |
| 入力と出力の遅延を`AudioTimestamp`から測る。`fixedInputLatencyMs`と`fixedOutputLatencyMs`で固定値も指定できる | `media-rtc/.../AndroidAudioEngine.kt` |
| アドバタイズにサービスUUIDと製造者データを入れ、名前はスキャン応答に入れる。以前は逆だった | `core/.../ble/AndroidBleGattServer.kt` |
| `wifi_failed`に理由（`reason`）を付ける。`WifiSetup.failureReason()`と`WifiFailure`を追加 | `core/.../BlePairing.kt` |
| 引退したルート証明書（emSign Root CA - C1、emSign ECC Root CA - C3）を経由する接続で警告を出す | `core/.../MuseTrustManager.kt` |
| Opusのエンコードとデコードに、AndroidのMediaCodecを使う。`libmuse_opus.so`を削除し、`media-rtc`はネイティブコードを含まなくなった。libopusを使うのは、PCのJVMで実行するテストだけ | `media-rtc/.../MediaCodecOpus.kt` |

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

公式と異なる名前のまま残したものと、その理由は[conformance.md](conformance.md#名前)にあります。

## アプリ向けに追加した機能

| 内容 | 場所 |
|---|---|
| `GadgetService`に、`ServicePolicy`（スリープ中のVMを起こさない、`SUSPENDED`を確認する、オフライン中は待つ）、`retryNow()`、`reconnect()`、`isWaiting`、待機の理由（`WaitReason`）、`VmChosen`、登録した接続（`ServiceConnection`）、`onCommandEvent`を追加。`commands`にその登録のペアリングを渡す | `core/.../GadgetService.kt` |
| SDKトークンとペアリングの情報を暗号化して保存できる（`SecretSealer`、`AndroidKeystoreSealer`）。指定しなければ公式と同じ平文 | `core/.../SecretSealer.kt`、`core/.../GadgetStateStore.kt` |
| 音声通話中の利用者の発話の文字起こしを、`VoiceCallEvent.UserTranscript`でアプリに渡す | `media-rtc/.../VoiceCall.kt` |
| Museの声を流す音の種類を、`AndroidPcm24kTrack(usage = ...)`で選べる。指定しなければ`USAGE_ASSISTANT`で、公式と同じ | `media-rtc/.../AndroidAudioEngine.kt` |
| 無音で通話を終えるまでの時間を、外部から指定できる。対象は、最初の発話まで、発話の後、Museが質問した後の時間。指定しない場合は7秒、15秒、30秒 | `media-rtc/.../CallSilenceTimer.kt` |

## 不具合と性能の修正

| 内容 | 場所 |
|---|---|
| 暗号化して送信するたびに`pairing.json`を読み直していた（通話中は1秒に25回以上）。「有効」と読めた結果だけを保持し、`pairing.json`か`rejected.json`のサイズか更新時刻が変わったときに読み直す | `core/.../GadgetStateStore.kt` |
| 映像通話のDNS問い合わせを取り消すと、共有のスレッドに中断の印が残り、次の処理が失敗するおそれがあった。問い合わせを使い捨てのスレッドで実行する | `media-rtc/.../RtcVideoCall.kt` |
| 16kHzでしか動かないマイクでは、Androidが24kHzへの変換を直線補間で行うため、ウェイクワードの点数が下がり、日本語の発音の「Hey Muse」を逃していた。マイクを16kHzで開き、窓付きsincで24kHzに変換する（`Pcm16To24`、`AndroidMic24kCapture.nativeInputRate()`） | `media-rtc/.../Pcm16To24.kt`、`media-rtc/.../AndroidAudioEngine.kt` |
| 端末がAudioTrackのバッファを頼んだより小さく作ると（`USAGE_VOICE_COMMUNICATION`で起きた）、書き込みが一部だけになり、通話が「Incomplete AudioTrack write」で終わっていた。実際のバッファの大きさを`queueCapacityBytes`にし、満杯のときは40ミリ秒まで待ってから、残りを捨てて通話を続ける | `media-rtc/.../AndroidAudioEngine.kt` |
| 無音のタイマーは、Museの返事を最後まで流し終えてから始める。以前は、聞こえる大きさの音が流れていないと数え始めたため、長い返事の途中（文の間や、確定待ち・端末のバッファに残った音声）で数えて、話の途中で通話が終わることがあった（`VoicePlayback.replying`。最後の聞こえる音から10秒まで） | `media-rtc/.../VoicePlayback.kt`、`VoiceCall.kt` |
| 通話全体の上限（`overallTimeoutSec`）に来たとき、Museがまだ話しているか考えているなら、話し終わるまで最大2分待ってから終える（`overallDue`、`OVERALL_GRACE_MS`）。公式は話の途中でも切る | `media-rtc/.../OverallLimit.kt`、`VoiceCall.kt`、`VideoCall.kt` |
| macOSでは127.0.0.2に到達できないため、`ApiReachabilityTest`のその組み合わせをスキップする | `core/src/test/.../ApiReachabilityTest.kt` |

## 公開の設定

JitPackのグループは`com.github.muserooms.muse-gadget-android`です。フォーク元のグループは`com.github.nuitsjp.muse-gadget-android`です。バージョンには、このリポジトリのタグ（`v0.4.0`など）を使います。以前の形式のタグ（`v0.3.0-echo.1`、`v0.3.0-echo.2`、`echo-muse-v0.2.0`）は削除しました。

## フォーク元の新しいバージョンを取り込むとき

フォーク元をリモート`upstream`として追加し、ブランチ`upstream`をフォーク元の`main`まで進めます。その後、`main`にマージしてください。

```sh
git remote add upstream https://github.com/nuitsjp/muse-gadget-android
git fetch upstream --tags
git push origin upstream/main:refs/heads/upstream
git switch main
git merge <新しいタグ>
```

フォーク元に同じ修正が入っていた場合は、コンフリクトした箇所をフォーク元の形に合わせてください。その後、`./gradlew test`が通ることを確認してからタグを付けます。

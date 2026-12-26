# 本家からの変更

この repo（[ttsuru/muse-gadget-android](https://github.com/ttsuru/muse-gadget-android)）は、[nuitsjp/muse-gadget-android](https://github.com/nuitsjp/muse-gadget-android) の fork です。

- 作業するブランチは `main` です。本家の `main` は、ブランチ `upstream` にそのまま置いています。
- 本家の v0.3.0 候補（[PR #2](https://github.com/nuitsjp/muse-gadget-android/pull/2)、ブランチ `sdk-release/v0.3.0`、commit `6f72bfc`）から作りました。PR #2 は本家ではまだマージされていません。
- v0.2.0 に直しを載せていた前のバージョンは、タグ `echo-muse-v0.2.0` に残しています。

本家にない変更は次のとおりです。

## 公式の仕様に合わせた直し

[conformance.md](conformance.md) を作るときに見つけた、公式との違いを直しました。

| 内容 | 場所 |
|---|---|
| `device.skills` に答える。公式の結果コードを使う（知らないコマンドには `unknown_skill`、取り消しは `failed`）。`CommandCodes` を足した。`CommandFailure` のコードを確かめる。`Command.followsSkillRules` を足した | `core/.../Commands.kt` |
| 暗号の準備のあとのテキストのフレームを無視する。128 KiB を超えるメッセージで閉じる。登録の返事より前のコマンドも実行する | `core/.../LinkSession.kt` |
| `fault.cause` を表示できる ASCII の 47 文字に、`version` を 31 文字に収める。`watchRun()`、`installUncaughtHandler()` を足した | `core/.../CrashReports.kt` |
| ペアリングがなくなったときに、アプリの持ち主のデータを消す（`ownerData`、`onOwnerGone`） | `core/.../GadgetStateStore.kt` |
| 入力と出力の遅れを `AudioTimestamp` から測る（`fixedInputLatencyMs` / `fixedOutputLatencyMs` で固定もできる） | `media-rtc/.../AndroidAudioEngine.kt` |
| アドバタイズにサービス UUID と製造者データを入れ、名前はスキャン応答に入れる（前は逆だった） | `core/.../ble/AndroidBleGattServer.kt` |
| `wifi_failed` に理由（`reason`）を付ける。`WifiSetup.failureReason()` と `WifiFailure` を足した | `core/.../BlePairing.kt` |
| 引退したルート証明書（emSign Root CA - C1、emSign ECC Root CA - C3）を通る接続で警告を出す | `core/.../MuseTrustManager.kt` |
| Opus を Android の MediaCodec で圧縮・展開する。`libmuse_opus.so` をなくし、`media-rtc` にネイティブのコードがなくなった。パソコンの JVM での試験だけ libopus を使う | `media-rtc/.../MediaCodecOpus.kt` |

## 名前を公式に合わせた

v0.4.0 で、クラスとメソッドの名前を公式の Linux クライアントにそろえました。古い名前は残していません。

| 前の名前 | 新しい名前 | 公式 |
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

公式と違う名前のままのものと、その理由は [conformance.md](conformance.md#名前) にあります。

## アプリに合わせて足したもの

| 内容 | 場所 |
|---|---|
| `GadgetService` に `ServicePolicy`（眠った VM を起こさない、`SUSPENDED` を見る、オフラインで待つ）、`retryNow()`、`reconnect()`、`isWaiting`、待つ理由（`WaitReason`）、`VmChosen`、登録した接続（`ServiceConnection`）、`onCommandEvent` を足した。`commands` にその登録のペアリングを渡す | `core/.../GadgetService.kt` |
| 音声通話の中の利用者の発話の文字起こしを、`VoiceCallEvent.UserTranscript` でアプリに渡す | `media-rtc/.../VoiceCall.kt` |
| 無音で終わるまでの時間（最初の言葉まで、話したあと、Muse が質問したあと）を外から渡せる。渡さなければ 7・15・30 秒 | `media-rtc/.../CallSilenceTimer.kt` |

## 不具合と速さの直し

| 内容 | 場所 |
|---|---|
| 暗号化して送るたびに `pairing.json` を読み直していた（通話中は 1 秒に 25 回以上）。「有効」と読めた結果だけを持ち、`pairing.json` か `rejected.json` の大きさか更新時刻が変わったら読み直す | `core/.../GadgetStateStore.kt` |
| 映像通話の DNS の問い合わせを取り消すと、共有のスレッドに中断の印が残り、次の処理を失敗させるおそれがあった。問い合わせを使い捨てのスレッドで走らせる | `media-rtc/.../RtcVideoCall.kt` |
| macOS では 127.0.0.2 に届かないので、`ApiReachabilityTest` のその組み合わせを飛ばす | `core/src/test/.../ApiReachabilityTest.kt` |

## 公開の設定

- JitPack のグループは `com.github.ttsuru.muse-gadget-android` です（本家は `com.github.nuitsjp.muse-gadget-android`）。
- バージョンはこの repo のタグ（`v0.4.0` など）です。`v0.3.0-echo.1` と `v0.3.0-echo.2` は前の付け方のタグで、そのまま残しています。

## 本家の新しいバージョンを取り込むとき

本家を remote の `upstream` として足し、ブランチ `upstream` を本家の `main` に進めてから、`main` に取り込みます。

```sh
git remote add upstream https://github.com/nuitsjp/muse-gadget-android
git fetch upstream --tags
git push origin upstream/main:refs/heads/upstream
git switch main
git merge <新しいタグ>
```

本家に同じ直しが入っていたら、ぶつかったところで本家の形に合わせます。そのあと、テスト（`./gradlew test`）を通してからタグを打ちます。

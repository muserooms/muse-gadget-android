package io.github.muserooms.muse.ble

/** Why the VMs could not be listed, in words for the phone that sets the device up. */
internal fun vmFailureDetail(status: Int?, failure: Exception?): String = when {
    failure is javax.net.ssl.SSLException -> "VM 取得時に TLS 接続に失敗しました"
    failure is java.net.UnknownHostException -> "VM 取得先の名前解決に失敗しました"
    failure is java.io.InterruptedIOException -> "VM 取得がタイムアウトしました"
    failure is java.net.ConnectException -> "VM 取得先への TCP 接続に失敗しました"
    status == 401 || status == 403 -> "認証またはアクセスが拒否されました（HTTP $status）"
    status == 429 -> "要求が多すぎます。時間を置いて再試行してください（HTTP 429）"
    status == null -> "VM 一覧を受信できないか、応答を読み取れませんでした"
    status in 200..299 -> "利用できる VM が見つかりませんでした"
    else -> "VM 一覧を取得できませんでした（HTTP $status）"
}

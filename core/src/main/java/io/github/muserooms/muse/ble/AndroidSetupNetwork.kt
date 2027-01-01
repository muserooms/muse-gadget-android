package io.github.muserooms.muse.ble

import android.annotation.SuppressLint
import android.content.Context
import android.net.ConnectivityManager
import android.net.wifi.WifiManager
import io.github.muserooms.muse.protocol.BleSetupNetwork
import io.github.muserooms.muse.protocol.ApiReachability
import java.util.concurrent.atomic.AtomicBoolean

/** The network of this device while it is set up: whether Muse can be reached, and which Wi-Fi it is on. */
class AndroidSetupNetwork(private val context: Context) : BleSetupNetwork {
    @Volatile
    private var onlineCached = false
    private val running = AtomicBoolean(false)
    private var probeThread: Thread? = null

    fun start() {
        if (!running.compareAndSet(false, true)) return
        probeThread = Thread({
            onlineCached = checkTcpReachable()
            while (running.get()) {
                try {
                    Thread.sleep(10_000L)
                } catch (_: InterruptedException) {
                    break
                }
                if (!running.get()) break
                onlineCached = checkTcpReachable()
            }
        }, "setup-net-probe").apply {
            isDaemon = true
            start()
        }
    }

    fun stop() {
        running.set(false)
        probeThread?.interrupt()
    }

    override fun isOnlineNow(): Boolean {
        val ok = checkTcpReachable()
        onlineCached = ok
        return ok
    }

    override fun cachedOnline(): Boolean = onlineCached

    @Suppress("DEPRECATION")
    @SuppressLint("MissingPermission")
    override fun currentSsid(): String? {
        return try {
            val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            val raw = wm?.connectionInfo?.ssid ?: return null
            val cleaned = raw.removeSurrounding("\"")
            if (cleaned.isBlank() || cleaned == "<unknown ssid>") null else cleaned
        } catch (_: Exception) {
            null
        }
    }

    @Volatile private var failure: String? = null

    override fun failureDetail(): String? = failure

    private fun checkTcpReachable(): Boolean {
        val result = ApiReachability.probe()
        val online = result == ApiReachability.Result.ONLINE
        failure = when {
            online -> null
            runCatching { context.getSystemService(ConnectivityManager::class.java)?.activeNetwork == null }
                .getOrDefault(false) -> "ネットワーク未接続です。Wi-Fi の接続を確認してください"
            else -> result.detail
        }
        return online
    }
}

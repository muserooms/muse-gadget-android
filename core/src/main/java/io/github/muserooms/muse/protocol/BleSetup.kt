package io.github.muserooms.muse.protocol

data class BleProvisionCredentials(
    val accessToken: String,
    val refreshToken: String,
    val username: String,
    val apiUrl: String,
    val apiUrlV2: String,
    val noiseHost: String,
    val preferredVmId: String,
    val tokenOnly: Boolean,
)

class ProvisionFailedException(val status: String, val detail: String = status) : Exception(status)

interface BleSetupTransport {
    fun mtu(): Int
    fun sendPackets(packets: List<ByteArray>)
    fun disconnect(delayMs: Long)
}

/** Current connection is the Linux setup flow. Other modes must be explicitly selected. */
enum class ProvisioningMode { CURRENT_CONNECTION, CONFIGURE_WIFI, TOKENS_ONLY }

/** Called on the provisioning worker after encrypted pairing confirmation. */
fun interface WifiSetup {
    fun connect(ssid: String, password: String, auth: String?): Boolean

    /**
     * Why the last [connect] failed, as `wifi_failed` reports it: a [WifiFailure] value such as
     * [WifiFailure.NOT_FOUND] or [WifiFailure.WRONG_PASSWORD]. Null when unknown.
     */
    fun failureReason(): String? = null
}

/** The `reason` values of a `wifi_failed` status (protocols/README.md). */
object WifiFailure {
    const val NOT_FOUND = "not_found"
    const val WRONG_PASSWORD = "wrong_password"
    const val UNSUPPORTED_SECURITY = "unsupported_security"
    const val NO_IP = "no_ip"
    const val TIMEOUT = "timeout"
    const val MUSE_UNREACHABLE = "muse_unreachable"
}

interface BleSetupNetwork {
    fun failureDetail(): String? = null
    fun isOnlineNow(): Boolean
    fun cachedOnline(): Boolean
    fun currentSsid(): String?
}

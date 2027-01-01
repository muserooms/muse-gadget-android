package io.github.muserooms.muse.protocol

import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.Executors
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

class BleSetupController(
    private val pairing: PairingSession,
    private val identity: GadgetIdentity,
    private val version: String,
    private val transport: BleSetupTransport,
    private val network: BleSetupNetwork,
    private val wifiSetup: WifiSetup? = null,
    private val mode: ProvisioningMode = ProvisioningMode.CURRENT_CONNECTION,
    private val onStatusLog: (String) -> Unit = {},
    private val provision: (BleProvisionCredentials, ((() -> Boolean) -> Boolean)) -> Unit,
    private val onComplete: () -> Unit,
) {
    init { require((mode == ProvisioningMode.CONFIGURE_WIFI) == (wifiSetup != null)) }

    private val assembler = BleFraming.ChunkAssembler()
    private val connection = Any()
    private var connectionId = 0L
    private val worker = Executors.newSingleThreadExecutor { r ->
        Thread(r, "ble-setup-worker").apply { isDaemon = true }
    }
    private val txLock = ReentrantLock()
    private val stateLock = ReentrantLock()
    private var plaintextBlocked = false
    private var provisioning = false

    fun onWrite(packet: ByteArray) {
        val (id, complete) = synchronized(connection) { connectionId to assembler.feed(packet) }
        if (complete != null) {
            worker.execute {
                try {
                    synchronized(connection) {
                        if (id == connectionId) handleMessage(complete, decrypted = false)
                    }
                } catch (_: Exception) {
                }
            }
        }
    }

    fun onDisconnect() = synchronized(connection) {
        connectionId++
        assembler.reset()
        stateLock.withLock { plaintextBlocked = false }
        pairing.reset()
    }

    fun close() {
        onDisconnect()
        worker.shutdownNow()
    }

    private fun handleMessage(raw: ByteArray, decrypted: Boolean = false) {
        val command = try {
            strictObject(raw.decodeToString(throwOnInvalidSequence = true))
        } catch (_: Exception) {
            sendStatus("error_invalid_command")
            return
        }
        val action = command.text("action", "")
        val blocked = stateLock.withLock { plaintextBlocked }

        when {
            !decrypted && action == "pairing_client_hello" -> handleHello(command)
            !decrypted && action == "pairing_encrypted" -> handleEncryptedRecord(command)
            action == "get_device_info" -> sendJson(buildDeviceInfo())
            !decrypted && blocked -> Unit
            !decrypted && action in SENSITIVE_ACTIONS -> sendStatus("error_encryption_required")
            decrypted && action == "pairing_client_finished" -> handleClientFinished(command)
            decrypted && action in SENSITIVE_ACTIONS && !pairing.confirmed ->
                sendStatus("error_pairing_confirm_required")
            decrypted && action == "wifi_scan" -> handleWifiScan()
            decrypted && action == "provision_v2" -> handleProvision(command)
            else -> sendStatus("error_unknown_action")
        }
    }

    private fun buildDeviceInfo(): JSONObject = JSONObject().apply {
        put("type", "device_info")
        put("node_id", identity.setupNodeId)
        put("version", version)
        for ((k, v) in pairing.deviceInfo()) {
            put(k, v)
        }
        put("build_sha", "")
        if (mode == ProvisioningMode.TOKENS_ONLY) put("wifi", "optional")
        put("network_ready", network.cachedOnline())
    }

    private fun handleHello(command: JSONObject) {
        val ready = try {
            pairing.handleHello(command)
        } catch (err: PairingException) {
            sendStatus(err.status)
            return
        }
        stateLock.withLock { plaintextBlocked = true }
        onStatusLog("スマホと暗号化ハンドシェイク中...")
        sendJson(ready)
    }

    private fun handleEncryptedRecord(envelope: JSONObject) {
        val plaintext = try {
            pairing.decrypt(envelope)
        } catch (err: PairingException) {
            sendStatus(err.status)
            transport.disconnect(300L)
            return
        }
        handleMessage(plaintext.toByteArray(Charsets.UTF_8), decrypted = true)
    }

    private fun handleClientFinished(command: JSONObject) {
        val gen = pairing.handleClientFinished(command)
        if (gen == 0) {
            sendStatus("error_pairing_decrypt")
            transport.disconnect(300L)
            return
        }
        onStatusLog("Museアプリの接続確認が完了しました。認証情報を待機中...")
        sendStatus("pairing_confirmed", gen)
    }

    private fun handleWifiScan() {
        val arr = JSONArray()
        val current = network.currentSsid()
        if (!network.cachedOnline()) {
            network.failureDetail()?.let(onStatusLog)
        } else {
            arr.put(
                JSONObject().apply {
                    put("ssid", current?.takeIf { it.isNotBlank() } ?: "Use current connection")
                    put("rssi", -40)
                    put("secure", false)
                }
            )
        }
        sendEncryptedJson(JSONObject().put("type", "wifi_scan_result").put("networks", arr))
    }

    private fun handleProvision(command: JSONObject) {
        val tokenOnly = mode == ProvisioningMode.TOKENS_ONLY
        val ssid = command.opt("ssid") ?: if (tokenOnly) "" else null
        val password = command.opt("password") ?: if (tokenOnly) "" else null
        val access = command.opt("access_token") as? String
        val refresh = command.opt("refresh_token") as? String
        if (ssid !is String || password !is String ||
            tokenOnly && (ssid.isNotEmpty() || password.isNotEmpty()) ||
            mode == ProvisioningMode.CONFIGURE_WIFI && ssid.isEmpty() ||
            access.isNullOrBlank() || refresh.isNullOrBlank() || command.opt("token_type") != "device") {
            sendStatus("error_missing_credentials")
            return
        }
        val apiUrl = command.text("api_url", "")
        val apiUrlV2 = command.text("api_url_v2", "")
        val noiseHost = command.text("noise_host", "")
        if (!ServerHosts.apiAllowed(apiUrl) || !ServerHosts.apiAllowed(apiUrlV2) || !ServerHosts.noiseAllowed(noiseHost)) {
            sendStatus("error_invalid_host")
            return
        }
        var gen = 0
        val refusal: String? = stateLock.withLock {
            if (provisioning) {
                "error_operation_in_progress"
            } else {
                gen = pairing.markProvisioning()
                provisioning = gen != 0
                if (gen != 0) null else "error_pairing_confirm_required"
            }
        }
        if (refusal != null) {
            sendStatus(refusal)
            return
        }
        val rawPref = command.opt("preferred_vm_id") as? String ?: ""
        val prefVm = if (rawPref.length in 1..64 && rawPref.all { it in '!'..'~' }) rawPref else ""
        val creds = BleProvisionCredentials(
            accessToken = access,
            refreshToken = refresh,
            username = command.text("username", ""),
            apiUrl = apiUrl,
            apiUrlV2 = apiUrlV2,
            noiseHost = noiseHost,
            preferredVmId = prefVm,
            tokenOnly = tokenOnly,
        )
        Thread({
            try {
                if (!pairing.extendProvisioning(gen)) return@Thread
                if (!creds.tokenOnly) {
                    sendStatus("wifi_connecting", gen)
                    var reason: String? = null
                    val joined = mode == ProvisioningMode.CURRENT_CONNECTION || try {
                        val auth = command.opt("auth")
                        val compatible = when (auth) {
                            null, JSONObject.NULL -> true
                            "open", "owe" -> password.isEmpty()
                            "psk", "sae" -> password.isNotEmpty()
                            else -> false
                        }
                        if (!compatible) reason = WifiFailure.UNSUPPORTED_SECURITY
                        compatible && wifiSetup!!.connect(ssid, password, auth as? String).also { ok ->
                            if (!ok) reason = runCatching { wifiSetup?.failureReason() }.getOrNull()
                        }
                    } catch (_: Exception) {
                        false
                    }
                    if (!joined || !runCatching { network.isOnlineNow() }.getOrDefault(false)) {
                        if (!pairing.extendProvisioning(gen)) return@Thread
                        if (joined) network.failureDetail()?.let(onStatusLog)
                        // Joined the network the app sent, but nothing answers over it (a captive portal's).
                        if (joined && mode == ProvisioningMode.CONFIGURE_WIFI) reason = WifiFailure.MUSE_UNREACHABLE
                        sendStatus("wifi_failed", gen, reason)
                        return@Thread
                    }
                    sendStatus("wifi_connected", gen)
                }
                if (!pairing.extendProvisioning(gen)) return@Thread
                val commitFn: (() -> Boolean) -> Boolean = { save -> pairing.commitProvisioning(gen, save) }
                try {
                    provision(creds, commitFn)
                } catch (err: ProvisionFailedException) {
                    if (!pairing.extendProvisioning(gen)) return@Thread
                    onStatusLog("設定に失敗しました。${err.detail}")
                    sendStatus(err.status, gen)
                    transport.disconnect(500L)
                    return@Thread
                }
                sendStatus("auth_ok", gen)
                onStatusLog("ペアリング完了！")
                onComplete()
            } finally {
                stateLock.withLock { provisioning = false }
            }
        }, "ble-provision").apply {
            isDaemon = true
            start()
        }
    }

    fun sendStatus(status: String, gen: Int = 0, reason: String? = null) {
        txLock.withLock {
            val env = pairing.encryptStatus(status, gen, reason)
            if (env != null) {
                sendLocked(env.toString())
                return
            }
            val blocked = stateLock.withLock { plaintextBlocked }
            if (gen != 0 || blocked || status !in PLAINTEXT_STATUSES) {
                return
            }
            transport.sendPackets(listOf(status.toByteArray(Charsets.UTF_8)))
        }
    }

    private fun sendJson(obj: JSONObject) {
        txLock.withLock {
            sendLocked(obj.toString())
        }
    }

    private fun sendEncryptedJson(obj: JSONObject, gen: Int = 0) {
        txLock.withLock {
            val env = pairing.encryptJson(obj.toString(), gen) ?: return
            sendLocked(env.toString())
        }
    }

    private fun sendLocked(text: String) {
        val packets = BleFraming.encodeChunks(text.toByteArray(Charsets.UTF_8), transport.mtu())
        transport.sendPackets(packets)
    }

    companion object {
        const val SERVICE_UUID = "7fdd3d1c-38ea-46cf-8b46-314ecf5f240c"
        const val RX_UUID = "4d593029-28a2-4a6e-a1f0-3c2d5e8f9b01"
        const val TX_UUID = "d75dc4ca-7b2b-4e9c-8f0a-1d2e3f4a5b6c"
        const val CCCD_UUID = "00002902-0000-1000-8000-00805f9b34fb"
        const val PAIRED_FLAG_COMPANY_ID = 0xFFFF

        private val SENSITIVE_ACTIONS = setOf(
            "provision", "provision_v2", "wifi_scan", "ota", "device.ota",
            "unpair", "set_wifi", "set_auth",
        )
        private val PLAINTEXT_STATUSES = setOf(
            "error_encryption_required",
            "error_pairing_invalid_hello",
            "error_pairing_unavailable",
            "error_pairing_decrypt",
        )
    }
}

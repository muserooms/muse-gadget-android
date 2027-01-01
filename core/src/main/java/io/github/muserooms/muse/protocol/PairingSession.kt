package io.github.muserooms.muse.protocol

import org.json.JSONObject
import java.security.KeyPair
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

enum class PairingState {
    IDLE,
    WAIT_CLIENT_FINISHED,
    READY,
    PROVISIONING,
}

class PairingSession(
    private val nodeId: String,
    private val deviceId: String,
    private val mac: String,
    private val firmwareVersion: String,
    private val sdkToken: String?,
    private val clockMs: () -> Long = { System.nanoTime() / 1_000_000 },
    private val keyGenerator: () -> KeyPair = { PairingV5.generateP256KeyPair() },
    private val randomBytes: (Int) -> ByteArray = { n -> ByteArray(n).also { SecureRandom().nextBytes(it) } },
) {
    private val lock = ReentrantLock()
    private var generation = 0
    private var state = PairingState.IDLE
    private var deadlineMs = 0L
    private var rxKey: ByteArray? = null
    private var txKey: ByteArray? = null
    private var sessionIdB64 = ""
    private var rxCounter = 0L
    private var txCounter = 0L

    init {
        resetLocked()
    }

    fun deviceInfo(): Map<String, Any> = mapOf(
        "device_id" to deviceId,
        "mac" to mac,
        "model" to PairingV5.PAIRING_MODEL,
        "pairing_protocol" to PairingV5.PAIRING_VERSION,
        "pairing_auth" to PairingV5.AUTH_COMMUNITY,
        "pairing_auth_epoch" to 0,
        "pairing_policy" to PairingV5.POLICY_APP,
    )

    val confirmed: Boolean
        get() = lock.withLock {
            expireLocked()
            state == PairingState.READY || state == PairingState.PROVISIONING
        }

    fun reset() = lock.withLock { resetLocked() }

    fun handleHello(message: JSONObject): JSONObject {
        if (!asksForThisPairing(message)) throw PairingException(PairingV5.ERROR_INVALID_HELLO)
        return lock.withLock {
            resetLocked()
            val mobile = try {
                MobileKey.of(message)
            } catch (_: Exception) {
                resetLocked()
                throw PairingException(PairingV5.ERROR_INVALID_HELLO)
            }

            val deviceKp = keyGenerator()
            val devicePub = PairingV5.b64UrlEncode(PairingV5.encodeUncompressedP256PublicKey(deviceKp.public))
            val deviceNonce = randomBytes(PairingV5.NONCE_BYTES)
            val transcriptHash = transcriptHash(mobile, devicePub, deviceNonce)
            val ecdhSecret = PairingV5.computeP256Ecdh(deviceKp.private, mobile.pub)
            val derived = PairingV5.deriveSessionKeys(ecdhSecret, mobile.nonce, deviceNonce, transcriptHash)

            rxKey = derived.mobileTxKey
            txKey = derived.mobileRxKey
            sessionIdB64 = PairingV5.b64UrlEncode(derived.sessionId)
            rxCounter = 0L
            txCounter = 0L
            state = PairingState.WAIT_CLIENT_FINISHED
            deadlineMs = clockMs() + 60_000L
            pairingReady(devicePub, deviceNonce, transcriptHash)
        }
    }

    private fun asksForThisPairing(message: JSONObject): Boolean {
        val version = message.opt("version")
        return version is Number && version.toDouble() == PairingV5.PAIRING_VERSION.toDouble() &&
            message.text("pairing_auth", "") == PairingV5.AUTH_COMMUNITY &&
            message.text("pairing_policy", "") == PairingV5.POLICY_APP
    }

    /** What the phone brings for the key both sides work out. */
    private class MobileKey(val pub: ByteArray, val nonce: ByteArray) {
        companion object {
            /** Fails when it is no usable key. */
            fun of(hello: JSONObject): MobileKey {
                val pub = PairingV5.b64UrlDecode(hello.opt("mobile_pub") as? String)
                val nonce = PairingV5.b64UrlDecode(hello.opt("mobile_nonce") as? String)
                require(pub.size == 65 && pub[0] == 0x04.toByte() && nonce.size == PairingV5.NONCE_BYTES) { "Invalid hello key material" }
                PairingV5.decodeUncompressedP256PublicKey(pub)
                return MobileKey(pub, nonce)
            }
        }
    }

    /** Both sides work it out from what was said, so that nobody in between can change any of it. */
    private fun transcriptHash(mobile: MobileKey, devicePub: String, deviceNonce: ByteArray): ByteArray {
        val transcript = PairingV5.buildTranscript(
            community = true,
            authEpoch = 0,
            policy = PairingV5.POLICY_APP,
            deviceId = deviceId,
            nodeId = nodeId,
            mac = mac,
            firmwareVersion = firmwareVersion.ifEmpty { "unknown" },
            mobilePub = PairingV5.b64UrlEncode(mobile.pub),
            devicePub = devicePub,
            mobileNonce = PairingV5.b64UrlEncode(mobile.nonce),
            deviceNonce = PairingV5.b64UrlEncode(deviceNonce),
        )
        return MessageDigest.getInstance("SHA-256").digest(transcript.toByteArray(Charsets.UTF_8))
    }

    private fun pairingReady(devicePub: String, deviceNonce: ByteArray, transcriptHash: ByteArray) = JSONObject().apply {
        put("type", "pairing_ready")
        put("version", PairingV5.PAIRING_VERSION)
        put("device_id", deviceId)
        put("node_id", nodeId)
        put("mac", mac)
        put("model", PairingV5.PAIRING_MODEL)
        put("firmware_version", firmwareVersion.ifEmpty { "unknown" })
        put("pairing_auth", PairingV5.AUTH_COMMUNITY)
        put("pairing_auth_epoch", 0)
        put("pairing_policy", PairingV5.POLICY_APP)
        put("device_pub", devicePub)
        put("device_nonce", PairingV5.b64UrlEncode(deviceNonce))
        put("transcript_hash", PairingV5.b64UrlEncode(transcriptHash))
        put("session_id", sessionIdB64)
    }

    fun decrypt(envelope: JSONObject): String = lock.withLock {
        if (expireLocked() || state == PairingState.IDLE || rxKey == null) {
            resetLocked()
            throw PairingException(PairingV5.ERROR_DECRYPT)
        }
        val plaintext: ByteArray
        try {
            if (envelope.text("session_id", "") != sessionIdB64) {
                throw IllegalArgumentException("Wrong session")
            }
            val counter = PairingV5.parseCounter(envelope.opt("counter") as? String)
            if (counter != rxCounter) {
                throw IllegalArgumentException("Unexpected counter")
            }
            val ct = PairingV5.b64UrlDecode(envelope.opt("ciphertext") as? String, PairingV5.MAX_CIPHERTEXT_B64_CHARS)
            val tag = PairingV5.b64UrlDecode(envelope.opt("tag") as? String)
            plaintext = PairingV5.aesGcmDecrypt(
                rxKey!!,
                PairingV5.recordNonce(PairingV5.DIRECTION_TO_DEVICE, counter),
                ct,
                tag,
                PairingV5.recordAad(sessionIdB64, PairingV5.DIRECTION_TO_DEVICE, counter),
            )
        } catch (_: Exception) {
            resetLocked()
            throw PairingException(PairingV5.ERROR_DECRYPT)
        }
        rxCounter += 1L
        try {
            plaintext.decodeToString(throwOnInvalidSequence = true)
        } catch (_: java.nio.charset.CharacterCodingException) {
            resetLocked()
            throw PairingException(PairingV5.ERROR_DECRYPT)
        }
    }

    fun handleClientFinished(command: JSONObject): Int = lock.withLock {
        val exactKeys = command.length() == 1 && command.text("action", "") == "pairing_client_finished"
        val ok = exactKeys && !expireLocked() && state == PairingState.WAIT_CLIENT_FINISHED && rxCounter == 1L
        if (!ok) {
            resetLocked()
            return 0
        }
        generation += 1
        state = PairingState.READY
        deadlineMs = clockMs() + 120_000L
        generation
    }

    fun markProvisioning(): Int = lock.withLock {
        if (!expireLocked() && state == PairingState.READY) {
            generation += 1
            state = PairingState.PROVISIONING
            deadlineMs = clockMs() + 120_000L
        }
        if (state == PairingState.PROVISIONING) generation else 0
    }

    fun extendProvisioning(gen: Int): Boolean = lock.withLock {
        val valid = provisioningLocked(gen)
        if (valid) deadlineMs = clockMs() + 120_000L
        valid
    }

    fun commitProvisioning(gen: Int, commit: () -> Boolean): Boolean = lock.withLock {
        provisioningLocked(gen) && commit()
    }

    fun encryptJson(plaintext: String, gen: Int = 0): JSONObject? = lock.withLock {
        if ((gen != 0 && gen != generation) || expireLocked() || state == PairingState.IDLE || txKey == null) {
            return null
        }
        val counter = txCounter
        val (ct, tag) = PairingV5.aesGcmEncrypt(
            txKey!!,
            PairingV5.recordNonce(PairingV5.DIRECTION_FROM_DEVICE, counter),
            plaintext.toByteArray(Charsets.UTF_8),
            PairingV5.recordAad(sessionIdB64, PairingV5.DIRECTION_FROM_DEVICE, counter),
        )
        txCounter += 1L
        JSONObject().apply {
            put("type", "pairing_encrypted")
            put("session_id", sessionIdB64)
            put("counter", java.lang.Long.toUnsignedString(counter))
            put("ciphertext", PairingV5.b64UrlEncode(ct))
            put("tag", PairingV5.b64UrlEncode(tag))
        }
    }

    fun encryptStatus(status: String, gen: Int = 0, reason: String? = null): JSONObject? {
        val msg = JSONObject().apply {
            put("type", "status")
            put("status", status)
            if (reason != null) put("reason", reason)
            if (!sdkToken.isNullOrBlank() && status == "pairing_confirmed") {
                put("sdk_token", sdkToken)
            }
        }
        return encryptJson(msg.toString(), gen)
    }

    private fun provisioningLocked(gen: Int): Boolean =
        gen != 0 && gen == generation && !expireLocked() && state == PairingState.PROVISIONING

    private fun resetLocked() {
        generation += 1
        clearLocked()
    }

    private fun clearLocked() {
        state = PairingState.IDLE
        deadlineMs = 0L
        rxKey = null
        txKey = null
        sessionIdB64 = ""
        rxCounter = 0L
        txCounter = 0L
    }

    private fun expireLocked(): Boolean {
        if (state == PairingState.IDLE || clockMs() <= deadlineMs) return false
        clearLocked()
        return true
    }
}

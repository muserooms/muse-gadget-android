package io.github.muserooms.muse.protocol

import org.bouncycastle.crypto.digests.SHA256Digest
import org.bouncycastle.crypto.generators.HKDFBytesGenerator
import org.bouncycastle.crypto.params.HKDFParameters
import org.bouncycastle.jce.ECNamedCurveTable
import java.math.BigInteger
import java.nio.ByteBuffer
import java.security.AlgorithmParameters
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPrivateKeySpec
import java.security.spec.ECPublicKeySpec
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

class PairingException(val status: String) : Exception(status)

object PairingV5 {
    const val PAIRING_VERSION = 5
    const val PAIRING_MODEL = "hatch_link"
    const val PAIRING_SUITE = "p256-hkdf-sha256-aes-gcm-v1"
    const val POLICY_BUTTON = "confirm_press"
    const val POLICY_APP = "confirm_app"
    const val AUTH_OFFICIAL = "fleet_ecdsa_p256_v1"
    const val AUTH_COMMUNITY = "none"
    const val BUTTON_CONFIRM_TIMEOUT_S = 60

    const val RECORD_LABEL = "hatch-link ble setup v1"
    private val SESSION_ID_LABEL = "hatch-link session id v1".toByteArray(Charsets.UTF_8)

    const val ERROR_INVALID_HELLO = "error_pairing_invalid_hello"
    const val ERROR_DECRYPT = "error_pairing_decrypt"

    const val DIRECTION_TO_DEVICE = 0
    const val DIRECTION_FROM_DEVICE = 1

    private const val P256_POINT_BYTES = 65
    internal const val NONCE_BYTES = 16
    private const val SESSION_ID_BYTES = 16
    private const val TAG_BYTES = 16
    private const val MAX_B64_CHARS = 4096
    internal const val MAX_CIPHERTEXT_B64_CHARS = 16384
    private val B64URL_RE = Regex("^[A-Za-z0-9_-]+$")
    private val DECIMAL_RE = Regex("^[0-9]+$")
    private val p256 = AlgorithmParameters.getInstance("EC").apply {
        init(ECGenParameterSpec("secp256r1"))
    }.getParameterSpec(ECParameterSpec::class.java)

    fun b64UrlEncode(data: ByteArray): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(data)

    fun b64UrlDecode(text: String?, maxChars: Int = MAX_B64_CHARS): ByteArray {
        if (text == null || text.isEmpty() || text.length > maxChars) {
            throw IllegalArgumentException("Invalid base64url length")
        }
        if (text.length % 4 == 1 || !B64URL_RE.matches(text)) {
            throw IllegalArgumentException("Invalid base64url")
        }
        return Base64.getUrlDecoder().decode(text)
    }

    fun parseCounter(text: String?): Long {
        if (text == null || !DECIMAL_RE.matches(text)) {
            throw IllegalArgumentException("Invalid counter")
        }
        val big = BigInteger(text)
        if (big < BigInteger.ZERO || big >= BigInteger.ONE.shiftLeft(64)) {
            throw IllegalArgumentException("Counter overflow")
        }
        return big.toLong() // unsigned 64-bit representation in Long bits
    }

    fun buildTranscript(
        community: Boolean,
        authEpoch: Int,
        policy: String,
        deviceId: String,
        nodeId: String,
        mac: String,
        firmwareVersion: String,
        mobilePub: String,
        devicePub: String,
        mobileNonce: String,
        deviceNonce: String,
    ): String {
        val button = policy == POLICY_BUTTON
        require(button || (community && policy == POLICY_APP)) {
            "Unsupported pairing policy: $policy"
        }
        require(if (community) authEpoch == 0 else authEpoch > 0) {
            "Invalid auth epoch: $authEpoch"
        }
        val fields = listOf(deviceId, nodeId, mac, firmwareVersion, mobilePub, devicePub, mobileNonce, deviceNonce)
        require(fields.all { it.isNotEmpty() }) { "Transcript fields must be non-empty" }
        return listOf(
            "hatch-link-pairing-v$PAIRING_VERSION",
            "version=$PAIRING_VERSION",
            "initiator_role=mobile",
            "responder_role=link",
            "device_id=$deviceId",
            "node_id=$nodeId",
            "mac=$mac",
            "model=$PAIRING_MODEL",
            "firmware_version=$firmwareVersion",
            "selected_cipher_suite=$PAIRING_SUITE",
            "pairing_auth=${if (community) AUTH_COMMUNITY else AUTH_OFFICIAL}",
            "pairing_auth_epoch=$authEpoch",
            "pairing_policy=$policy",
            "confirm_timeout_seconds=${if (button) BUTTON_CONFIRM_TIMEOUT_S else 0}",
            "mobile_pub=$mobilePub",
            "device_pub=$devicePub",
            "mobile_nonce=$mobileNonce",
            "device_nonce=$deviceNonce",
        ).joinToString("\n")
    }

    data class DerivedSessionKeys(
        val sessionSecret: ByteArray,
        val mobileTxKey: ByteArray,
        val mobileRxKey: ByteArray,
        val sessionId: ByteArray,
    )

    fun deriveSessionKeys(
        ecdhSecret: ByteArray,
        mobileNonce: ByteArray,
        deviceNonce: ByteArray,
        transcriptHash: ByteArray,
    ): DerivedSessionKeys {
        val sha = MessageDigest.getInstance("SHA-256")
        sha.update(mobileNonce)
        sha.update(deviceNonce)
        sha.update(transcriptHash)
        val salt = sha.digest()

        val hkdfExtractExpand = HKDFBytesGenerator(SHA256Digest())
        hkdfExtractExpand.init(HKDFParameters(ecdhSecret, salt, RECORD_LABEL.toByteArray(Charsets.UTF_8)))
        val sessionSecret = ByteArray(32)
        hkdfExtractExpand.generateBytes(sessionSecret, 0, 32)

        val mobileTx = hkdfExpandOnly(sessionSecret, "mobile->device".toByteArray(Charsets.UTF_8), 32)
        val mobileRx = hkdfExpandOnly(sessionSecret, "device->mobile".toByteArray(Charsets.UTF_8), 32)

        val sidSha = MessageDigest.getInstance("SHA-256")
        sidSha.update(SESSION_ID_LABEL)
        sidSha.update(transcriptHash)
        sidSha.update(ecdhSecret)
        val sessionId = sidSha.digest().copyOf(SESSION_ID_BYTES)
        return DerivedSessionKeys(sessionSecret, mobileTx, mobileRx, sessionId)
    }

    private fun hkdfExpandOnly(prk: ByteArray, info: ByteArray, length: Int): ByteArray {
        val gen = HKDFBytesGenerator(SHA256Digest())
        gen.init(HKDFParameters.skipExtractParameters(prk, info))
        val out = ByteArray(length)
        gen.generateBytes(out, 0, length)
        return out
    }

    fun recordNonce(direction: Int, counter: Long): ByteArray {
        val buf = ByteBuffer.allocate(12)
        buf.put(direction.toByte())
        buf.put(0)
        buf.put(0)
        buf.put(0)
        buf.putLong(counter)
        return buf.array()
    }

    fun recordAad(sessionIdB64: String, direction: Int, counter: Long): ByteArray {
        val arrow = if (direction == DIRECTION_TO_DEVICE) "m2d" else "d2m"
        val unsignedStr = java.lang.Long.toUnsignedString(counter)
        return "$RECORD_LABEL|$sessionIdB64|$arrow|$unsignedStr".toByteArray(Charsets.UTF_8)
    }

    fun aesGcmEncrypt(key: ByteArray, nonce12: ByteArray, plaintext: ByteArray, aad: ByteArray): Pair<ByteArray, ByteArray> {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce12))
        cipher.updateAAD(aad)
        val sealed = cipher.doFinal(plaintext)
        val ct = sealed.copyOfRange(0, sealed.size - TAG_BYTES)
        val tag = sealed.copyOfRange(sealed.size - TAG_BYTES, sealed.size)
        return ct to tag
    }

    fun aesGcmDecrypt(key: ByteArray, nonce12: ByteArray, ciphertext: ByteArray, tag: ByteArray, aad: ByteArray): ByteArray {
        require(tag.size == TAG_BYTES) { "Invalid tag length" }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce12))
        cipher.updateAAD(aad)
        return cipher.doFinal(ciphertext + tag)
    }

    fun generateP256KeyPair(): KeyPair {
        val kpg = KeyPairGenerator.getInstance("EC")
        kpg.initialize(ECGenParameterSpec("secp256r1"), SecureRandom())
        return kpg.generateKeyPair()
    }

    fun keyPairFromScalar(scalar32: ByteArray): KeyPair {
        val spec = ECNamedCurveTable.getParameterSpec("secp256r1")
        val d = BigInteger(1, scalar32)
        val q = spec.g.multiply(d).normalize()
        val kf = KeyFactory.getInstance("EC")
        val priv = kf.generatePrivate(ECPrivateKeySpec(d, p256))
        val pub = decodeUncompressedP256PublicKey(q.getEncoded(false))
        return KeyPair(pub, priv)
    }

    fun encodeUncompressedP256PublicKey(pub: java.security.PublicKey): ByteArray {
        val ecPub = pub as ECPublicKey
        val x = toFixed32(ecPub.w.affineX)
        val y = toFixed32(ecPub.w.affineY)
        return byteArrayOf(0x04) + x + y
    }

    fun decodeUncompressedP256PublicKey(uncompressed65: ByteArray): java.security.PublicKey {
        if (uncompressed65.size != P256_POINT_BYTES || uncompressed65[0] != 0x04.toByte()) {
            throw IllegalArgumentException("Invalid uncompressed P-256 point")
        }
        val spec = ECNamedCurveTable.getParameterSpec("secp256r1")
        val point = spec.curve.decodePoint(uncompressed65)
        if (point.isInfinity || !point.isValid) {
            throw IllegalArgumentException("Invalid P-256 curve point")
        }
        val kf = KeyFactory.getInstance("EC")
        val coordinates = ECPoint(point.affineXCoord.toBigInteger(), point.affineYCoord.toBigInteger())
        return kf.generatePublic(ECPublicKeySpec(coordinates, p256))
    }

    fun computeP256Ecdh(privateKey: java.security.PrivateKey, peerUncompressed65: ByteArray): ByteArray {
        val peerPub = decodeUncompressedP256PublicKey(peerUncompressed65)
        val ka = KeyAgreement.getInstance("ECDH")
        ka.init(privateKey)
        ka.doPhase(peerPub, true)
        val secret = ka.generateSecret()
        return if (secret.size == 32) secret else toFixed32(BigInteger(1, secret))
    }

    private fun toFixed32(bi: BigInteger): ByteArray {
        val raw = bi.toByteArray()
        return when {
            raw.size == 32 -> raw
            raw.size > 32 -> raw.copyOfRange(raw.size - 32, raw.size)
            else -> ByteArray(32 - raw.size) + raw
        }
    }
}

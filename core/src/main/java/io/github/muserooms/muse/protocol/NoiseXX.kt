package io.github.muserooms.muse.protocol

import org.bouncycastle.math.ec.rfc7748.X25519
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.locks.ReentrantLock
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.concurrent.withLock

class NoiseProtocolException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)

object NoiseXX {
    private val PROTOCOL_NAME = "Noise_XX_25519_AESGCM_SHA256".toByteArray(Charsets.US_ASCII)
    const val DH_KEY_LEN = 32
    const val AEAD_TAG_LEN = 16
    const val MIN_MSG2_LEN = DH_KEY_LEN + (DH_KEY_LEN + AEAD_TAG_LEN) + AEAD_TAG_LEN
    const val MIN_MSG3_LEN = DH_KEY_LEN + AEAD_TAG_LEN + AEAD_TAG_LEN
    private const val MAX_SAFE_NONCE = (1L shl 53) - 1L
    private val ALL_ZEROS_32 = ByteArray(32)

    private val LOW_ORDER_POINTS = listOf(
        ByteArray(32),
        ByteArray(32).apply { this[0] = 1 },
        intArrayOf(
            0xE0, 0xEB, 0x7A, 0x7C, 0x3B, 0x41, 0xB8, 0xAE, 0x16, 0x56, 0xE3, 0xFA, 0xF1, 0x9F, 0xC4, 0x6A,
            0xDA, 0x09, 0x8D, 0xEB, 0x9C, 0x32, 0xB1, 0xFD, 0x86, 0x62, 0x05, 0x16, 0x5F, 0x49, 0xB8, 0x00,
        ).map { it.toByte() }.toByteArray(),
        intArrayOf(
            0x5F, 0x9C, 0x95, 0xBC, 0xA3, 0x50, 0x8C, 0x24, 0xB1, 0xD0, 0xB1, 0x55, 0x9C, 0x83, 0xEF, 0x5B,
            0x04, 0x44, 0x5C, 0xC4, 0x58, 0x1C, 0x8E, 0x86, 0xD8, 0x22, 0x4E, 0xDD, 0xD0, 0x9F, 0x11, 0x57,
        ).map { it.toByte() }.toByteArray(),
        ByteArray(32) { idx -> when (idx) { 0 -> 0xEC.toByte(); 31 -> 0x7F.toByte(); else -> 0xFF.toByte() } },
        ByteArray(32) { idx -> when (idx) { 0 -> 0xED.toByte(); 31 -> 0x7F.toByte(); else -> 0xFF.toByte() } },
        ByteArray(32) { idx -> when (idx) { 0 -> 0xEE.toByte(); 31 -> 0x7F.toByte(); else -> 0xFF.toByte() } },
    )

    private fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        return mac.doFinal(data)
    }

    private fun hkdf2(chainingKey: ByteArray, ikm: ByteArray): Pair<ByteArray, ByteArray> {
        val tempKey = hmacSha256(chainingKey, ikm)
        val out1 = hmacSha256(tempKey, byteArrayOf(0x01))
        val out2 = hmacSha256(tempKey, out1 + byteArrayOf(0x02))
        return out1 to out2
    }

    private fun buildNonceIv(nonce: Long): ByteArray {
        if (nonce < 0L) throw NoiseProtocolException("Nonce out of range")
        return ByteBuffer.allocate(12).putInt(0).putLong(nonce).array()
    }

    data class KeyPair25519(val privateKey: ByteArray, val publicKey: ByteArray)

    fun generateKeyPair(random: SecureRandom = SecureRandom()): KeyPair25519 {
        val priv = ByteArray(32)
        X25519.generatePrivateKey(random, priv)
        val pub = ByteArray(32)
        X25519.generatePublicKey(priv, 0, pub, 0)
        return KeyPair25519(priv, pub)
    }

    fun x25519Dh(privateKey: ByteArray, peerPublicKey: ByteArray): ByteArray {
        if (peerPublicKey.size != DH_KEY_LEN) {
            throw NoiseProtocolException("x25519: invalid public key length")
        }
        for (low in LOW_ORDER_POINTS) {
            if (MessageDigest.isEqual(peerPublicKey, low)) {
                throw NoiseProtocolException("x25519: rejected low-order public key")
            }
        }
        val shared = ByteArray(32)
        X25519.scalarMult(privateKey, 0, peerPublicKey, 0, shared, 0)
        if (MessageDigest.isEqual(shared, ALL_ZEROS_32)) {
            throw NoiseProtocolException("x25519: DH produced all-zeros output")
        }
        return shared
    }

    class CipherState {
        private val lock = ReentrantLock()
        private val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        private var key: SecretKeySpec? = null
        private var nonce = 0L
        private var poisoned = false

        fun initializeKey(rawKey: ByteArray) = lock.withLock {
            if (poisoned) throw NoiseProtocolException("CipherState poisoned")
            if (rawKey.size != 32) throw NoiseProtocolException("AES-GCM key must be 32 bytes")
            key = SecretKeySpec(rawKey.copyOf(), "AES")
            nonce = 0L
        }

        fun encryptWithAd(ad: ByteArray, plaintext: ByteArray): ByteArray = lock.withLock {
            if (poisoned) throw NoiseProtocolException("CipherState poisoned")
            val k = key ?: return plaintext.copyOf()
            if (nonce >= MAX_SAFE_NONCE) {
                poisoned = true
                throw NoiseProtocolException("CipherState nonce exhausted")
            }
            val n = nonce++
            try {
                cipher.init(Cipher.ENCRYPT_MODE, k, GCMParameterSpec(128, buildNonceIv(n)))
                cipher.updateAAD(ad)
                cipher.doFinal(plaintext)
            } catch (e: Exception) {
                poisoned = true
                throw NoiseProtocolException("CipherState encrypt failed", e)
            }
        }

        fun decryptWithAd(ad: ByteArray, ciphertext: ByteArray): ByteArray = lock.withLock {
            if (poisoned) throw NoiseProtocolException("CipherState poisoned")
            val k = key ?: return ciphertext.copyOf()
            if (nonce >= MAX_SAFE_NONCE) {
                poisoned = true
                throw NoiseProtocolException("CipherState nonce exhausted")
            }
            val n = nonce++
            try {
                cipher.init(Cipher.DECRYPT_MODE, k, GCMParameterSpec(128, buildNonceIv(n)))
                cipher.updateAAD(ad)
                cipher.doFinal(ciphertext)
            } catch (e: Exception) {
                poisoned = true
                throw NoiseProtocolException("CipherState decrypt failed", e)
            }
        }
    }

    private class SymmetricState {
        private var ck = ByteArray(32)
        private var h = ByteArray(32)
        private var cipher = CipherState()

        fun initialize() {
            val padded = ByteArray(32)
            System.arraycopy(PROTOCOL_NAME, 0, padded, 0, PROTOCOL_NAME.size)
            h = padded
            ck = padded.copyOf()
            mixHash(ByteArray(0))
        }

        fun mixHash(data: ByteArray) {
            val sha = MessageDigest.getInstance("SHA-256")
            sha.update(h)
            sha.update(data)
            h = sha.digest()
        }

        fun mixKey(ikm: ByteArray) {
            val (newCk, tempK) = hkdf2(ck, ikm)
            ck = newCk
            cipher = CipherState().also { it.initializeKey(tempK) }
        }

        fun encryptAndHash(plaintext: ByteArray): ByteArray {
            val ct = cipher.encryptWithAd(h, plaintext)
            mixHash(ct)
            return ct
        }

        fun decryptAndHash(ciphertext: ByteArray): ByteArray {
            val pt = cipher.decryptWithAd(h, ciphertext)
            mixHash(ciphertext)
            return pt
        }

        fun split(): Pair<CipherState, CipherState> {
            val (k1, k2) = hkdf2(ck, ByteArray(0))
            ck.fill(0)
            h.fill(0)
            return CipherState().apply { initializeKey(k1) } to CipherState().apply { initializeKey(k2) }
        }

        fun handshakeHash(): ByteArray = h.copyOf()
    }

    class Initiator {
        private val ss = SymmetricState()
        private var e: KeyPair25519? = null
        private var s: KeyPair25519? = null
        private var re: ByteArray? = null
        private var rs: ByteArray? = null
        private var phase = 0

        fun initialize() {
            check(phase == 0) { "Wrong NoiseXX phase" }
            ss.initialize()
            phase = 1
        }

        fun writeMessage1(): ByteArray {
            check(phase == 1) { "Wrong NoiseXX phase" }
            val ekp = generateKeyPair()
            e = ekp
            ss.mixHash(ekp.publicKey)
            ss.encryptAndHash(ByteArray(0))
            phase = 2
            return ekp.publicKey.copyOf()
        }

        fun readMessage2(msg: ByteArray): ByteArray {
            check(phase == 2) { "Wrong NoiseXX phase" }
            if (msg.size < MIN_MSG2_LEN) {
                phase = 6
                throw NoiseProtocolException("NoiseXX msg2 too short: ${msg.size}")
            }
            try {
                val peerE = msg.copyOfRange(0, DH_KEY_LEN)
                re = peerE
                ss.mixHash(peerE)
                val ee = x25519Dh(e!!.privateKey, peerE)
                ss.mixKey(ee)

                val peerS = ss.decryptAndHash(msg.copyOfRange(DH_KEY_LEN, DH_KEY_LEN + DH_KEY_LEN + AEAD_TAG_LEN))
                rs = peerS
                val es = x25519Dh(e!!.privateKey, peerS)
                ss.mixKey(es)

                val payload = ss.decryptAndHash(msg.copyOfRange(DH_KEY_LEN + DH_KEY_LEN + AEAD_TAG_LEN, msg.size))
                phase = 3
                return payload
            } catch (ex: Exception) {
                phase = 6
                throw ex
            }
        }

        fun writeMessage3(): ByteArray {
            check(phase == 3) { "Wrong NoiseXX phase" }
            try {
                val skp = generateKeyPair()
                s = skp
                val encS = ss.encryptAndHash(skp.publicKey)
                val se = x25519Dh(skp.privateKey, re!!)
                ss.mixKey(se)
                val encPayload = ss.encryptAndHash(ByteArray(0))
                phase = 4
                return encS + encPayload
            } catch (ex: Exception) {
                phase = 6
                throw ex
            }
        }

        internal fun handshakeHash() = ss.handshakeHash()

        fun split(): Pair<CipherState, CipherState> {
            check(phase == 4) { "Wrong NoiseXX phase" }
            phase = 5
            val res = ss.split()
            e = null
            s = null
            re = null
            rs = null
            return res
        }
    }

    class Responder(private val payload: ByteArray = ByteArray(0)) {
        private val ss = SymmetricState()
        private var e: KeyPair25519? = null
        private var s: KeyPair25519? = null
        private var re: ByteArray? = null
        private var phase = 0

        fun initialize() {
            check(phase == 0)
            ss.initialize()
            phase = 1
        }

        fun readMessage1AndWriteMessage2(msg1: ByteArray): ByteArray {
            check(phase == 1)
            if (msg1.size < DH_KEY_LEN) throw NoiseProtocolException("msg1 too short")
            val peerE = msg1.copyOfRange(0, DH_KEY_LEN)
            re = peerE
            ss.mixHash(peerE)
            ss.decryptAndHash(msg1.copyOfRange(DH_KEY_LEN, msg1.size))

            val ekp = generateKeyPair()
            e = ekp
            ss.mixHash(ekp.publicKey)
            ss.mixKey(x25519Dh(ekp.privateKey, peerE))

            val skp = generateKeyPair()
            s = skp
            val encS = ss.encryptAndHash(skp.publicKey)
            ss.mixKey(x25519Dh(skp.privateKey, peerE))
            val encPayload = ss.encryptAndHash(payload)
            phase = 3
            return ekp.publicKey + encS + encPayload
        }

        fun readMessage3(msg3: ByteArray) {
            check(phase == 3)
            if (msg3.size < MIN_MSG3_LEN) throw NoiseProtocolException("msg3 too short")
            val rs = ss.decryptAndHash(msg3.copyOfRange(0, DH_KEY_LEN + AEAD_TAG_LEN))
            ss.mixKey(x25519Dh(e!!.privateKey, rs))
            ss.decryptAndHash(msg3.copyOfRange(DH_KEY_LEN + AEAD_TAG_LEN, msg3.size))
            phase = 4
        }

        internal fun handshakeHash() = ss.handshakeHash()

        fun split(): Pair<CipherState, CipherState> {
            check(phase == 4)
            phase = 5
            val (c1, c2) = ss.split()
            return c2 to c1
        }
    }
}

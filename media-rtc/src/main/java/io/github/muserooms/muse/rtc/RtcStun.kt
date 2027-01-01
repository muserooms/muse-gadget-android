package io.github.muserooms.muse.rtc

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.zip.CRC32
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

// ---------------------------------------------------------------------------
// Minimal STUN for ICE-lite connectivity checks & consent (RFC 5389/8445)
// Matches downloads/muse-gadget-sdk/linux/src/musegadget/rtc/stun.py
// ---------------------------------------------------------------------------

object RtcStun {
    const val MAGIC = 0x2112A442
    const val BINDING_REQUEST = 0x0001
    const val BINDING_SUCCESS = 0x0101
    private const val USERNAME = 0x0006
    private const val MESSAGE_INTEGRITY = 0x0008
    private const val PRIORITY = 0x0024
    private const val USE_CANDIDATE = 0x0025
    private const val FINGERPRINT = 0x8028
    private const val ICE_CONTROLLING = 0x802A
    private val rng = SecureRandom()

    fun isStun(data: ByteArray): Boolean {
        if (data.size < 20) return false
        if ((data[0].toInt() and 0xFF) >= 2) return false
        val magic = ByteBuffer.wrap(data, 4, 4).order(ByteOrder.BIG_ENDIAN).int
        return magic == MAGIC
    }

    private fun attr(kind: Int, value: ByteArray): ByteArray {
        val pad = (4 - value.size % 4) % 4
        val buf = ByteBuffer.allocate(4 + value.size + pad).order(ByteOrder.BIG_ENDIAN)
        buf.putShort(kind.toShort())
        buf.putShort(value.size.toShort())
        buf.put(value)
        return buf.array()
    }

    private fun hmacSha1(key: ByteArray, data: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA1")
        mac.init(SecretKeySpec(key, "HmacSHA1"))
        return mac.doFinal(data)
    }

    fun bindingRequest(
        username: String,
        password: String,
        priority: Int,
        tieBreaker: Long,
        nominate: Boolean = true,
    ): Pair<ByteArray, ByteArray> {
        val txid = ByteArray(12).also { rng.nextBytes(it) }
        val attrsOut = ByteArrayOutputStream()
        attrsOut.write(attr(USERNAME, username.toByteArray(Charsets.UTF_8)))
        attrsOut.write(attr(PRIORITY, ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt(priority).array()))
        attrsOut.write(attr(ICE_CONTROLLING, ByteBuffer.allocate(8).order(ByteOrder.BIG_ENDIAN).putLong(tieBreaker).array()))
        if (nominate) {
            attrsOut.write(attr(USE_CANDIDATE, ByteArray(0)))
        }
        val baseAttrs = attrsOut.toByteArray()

        fun buildHeader(length: Int): ByteArray = ByteBuffer.allocate(20).order(ByteOrder.BIG_ENDIAN)
            .putShort(BINDING_REQUEST.toShort())
            .putShort(length.toShort())
            .putInt(MAGIC)
            .put(txid)
            .array()

        val macInput = buildHeader(baseAttrs.size + 24) + baseAttrs
        val integrity = hmacSha1(password.toByteArray(Charsets.UTF_8), macInput)
        val attrsWithMi = baseAttrs + attr(MESSAGE_INTEGRITY, integrity)

        val fpHeader = buildHeader(attrsWithMi.size + 8)
        val crc = CRC32().apply {
            update(fpHeader)
            update(attrsWithMi)
        }.value.toInt() xor 0x5354554E
        val attrsFinal = attrsWithMi + attr(FINGERPRINT, ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt(crc).array())
        return (fpHeader + attrsFinal) to txid
    }

    fun parseResponse(data: ByteArray, txid: ByteArray, password: String): Boolean {
        if (!isStun(data)) return false
        for (i in 0 until 12) {
            if (data[8 + i] != txid[i]) return false
        }
        val hdr = ByteBuffer.wrap(data, 0, 4).order(ByteOrder.BIG_ENDIAN)
        val kind = hdr.short.toInt() and 0xFFFF
        val length = hdr.short.toInt() and 0xFFFF
        if (kind != BINDING_SUCCESS || data.size < 20 + length) return false

        var offset = 20
        val end = 20 + length
        while (offset + 4 <= end) {
            val ah = ByteBuffer.wrap(data, offset, 4).order(ByteOrder.BIG_ENDIAN)
            val attrKind = ah.short.toInt() and 0xFFFF
            val attrLen = ah.short.toInt() and 0xFFFF
            if (attrKind == MESSAGE_INTEGRITY) {
                if (offset + 24 > data.size || attrLen != 20) return false
                val prefix = data.copyOfRange(0, offset)
                val adjustedLen = offset - 20 + 24
                prefix[2] = ((adjustedLen ushr 8) and 0xFF).toByte()
                prefix[3] = (adjustedLen and 0xFF).toByte()
                val expected = hmacSha1(password.toByteArray(Charsets.UTF_8), prefix)
                val actual = data.copyOfRange(offset + 4, offset + 24)
                return MessageDigest.isEqual(expected, actual)
            }
            offset += 4 + attrLen + ((4 - attrLen % 4) % 4)
        }
        return false
    }
}

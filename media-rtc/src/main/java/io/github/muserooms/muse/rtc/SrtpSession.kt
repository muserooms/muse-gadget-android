package io.github.muserooms.muse.rtc

import java.math.BigInteger
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

// ---------------------------------------------------------------------------
// SRTP / SRTCP AES_CM_128_HMAC_SHA1_80 (RFC 3711)
// Matches downloads/muse-gadget-sdk/linux/src/musegadget/rtc/srtp.py
// ---------------------------------------------------------------------------

class SrtpException(message: String) : Exception(message)

class SrtpSession(keySalt: ByteArray) {
    companion object {
        const val TAG_LEN = 10
        const val MASTER_KEY_LEN = 16
        const val MASTER_SALT_LEN = 14
        const val MAX_STREAMS = 16
        private val MASK_128 = BigInteger.ONE.shiftLeft(128).subtract(BigInteger.ONE)

        internal fun keystream(key: ByteArray, iv: BigInteger, length: Int): ByteArray {
            if (length <= 0) return ByteArray(0)
            val ivBytes = toFixedUnsigned(iv, 16)
            val cipher = Cipher.getInstance("AES/CTR/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(ivBytes))
            return cipher.doFinal(ByteArray(length))
        }

        internal fun deriveKey(masterKey: ByteArray, masterSalt: ByteArray, label: Int, length: Int): ByteArray {
            val saltInt = BigInteger(1, masterSalt)
            val x = saltInt.xor(BigInteger.valueOf(label.toLong()).shiftLeft(48))
            return keystream(masterKey, x.shiftLeft(16), length)
        }

        private fun toFixedUnsigned(value: BigInteger, size: Int): ByteArray {
            val raw = value.toByteArray()
            val out = ByteArray(size)
            val srcStart = if (raw.size > size) raw.size - size else 0
            val copyLen = minOf(raw.size, size)
            System.arraycopy(raw, srcStart, out, size - copyLen, copyLen)
            return out
        }

        fun rtpHeaderLen(packet: ByteArray): Int {
            if (packet.size < 12) throw SrtpException("short RTP packet")
            val b0 = packet[0].toInt() and 0xFF
            var length = 12 + 4 * (b0 and 0x0F)
            if ((b0 and 0x10) != 0) {
                if (packet.size < length + 4) throw SrtpException("short RTP extension")
                val extWords = ((packet[length + 2].toInt() and 0xFF) shl 8) or (packet[length + 3].toInt() and 0xFF)
                length += 4 + 4 * extWords
            }
            if (packet.size < length) throw SrtpException("short RTP header")
            return length
        }
    }

    /** Caller must hold [SrtpSession.lock] when invoking [cryptCtr] or [tag]. */
    private class DerivedKeys(masterKey: ByteArray, masterSalt: ByteArray, baseLabel: Int) {
        val enc: ByteArray = deriveKey(masterKey, masterSalt, baseLabel, 16)
        val auth: ByteArray = deriveKey(masterKey, masterSalt, baseLabel + 1, 20)
        val salt: BigInteger = BigInteger(1, deriveKey(masterKey, masterSalt, baseLabel + 2, 14))
        private val encKeySpec = SecretKeySpec(enc, "AES")
        private val ctrCipher = Cipher.getInstance("AES/CTR/NoPadding")
        private val hmac = Mac.getInstance("HmacSHA1").apply {
            init(SecretKeySpec(auth, "HmacSHA1"))
        }

        fun iv(ssrc: Long, index: Long): BigInteger {
            val ssrcPart = BigInteger.valueOf(ssrc and 0xFFFFFFFFL).shiftLeft(64)
            val idxPart = BigInteger.valueOf(index).shiftLeft(16)
            return salt.shiftLeft(16).xor(ssrcPart).xor(idxPart).and(MASK_128)
        }

        fun cryptCtr(ivValue: BigInteger, data: ByteArray, offset: Int, length: Int): ByteArray {
            if (length <= 0) return ByteArray(0)
            ctrCipher.init(Cipher.ENCRYPT_MODE, encKeySpec, IvParameterSpec(toFixedUnsigned(ivValue, 16)))
            return ctrCipher.doFinal(data, offset, length)
        }

        fun tag(data: ByteArray, rocBytes: ByteArray? = null): ByteArray {
            hmac.reset()
            hmac.update(data)
            if (rocBytes != null) hmac.update(rocBytes)
            return hmac.doFinal().copyOfRange(0, TAG_LEN)
        }
    }

    private class ReplayWindow {
        private var top: Long? = null
        private var seen: Long = 0L

        fun check(index: Long) {
            val curTop = top
            if (curTop == null) {
                top = index
                seen = 1L
            } else if (index > curTop) {
                val shift = index - curTop
                seen = if (shift < 64L) (seen shl shift.toInt()) or 1L else 1L
                top = index
            } else {
                val behind = curTop - index
                if (behind >= 64L || ((seen ushr behind.toInt()) and 1L) != 0L) {
                    throw SrtpException("replayed or stale SRTP packet")
                }
                seen = seen or (1L shl behind.toInt())
            }
        }
    }

    private val lock = Any()
    private val rtpKeys: DerivedKeys
    private val rtcpKeys: DerivedKeys
    private val txRoc = HashMap<Long, Pair<Long, Int>>()
    private val rxRoc = HashMap<Long, Pair<Long, Int>>()
    private val txRtcpIndex = HashMap<Long, Long>()
    private val rxRtpWindow = HashMap<Long, ReplayWindow>()
    private val rxRtcpWindow = HashMap<Long, ReplayWindow>()

    init {
        if (keySalt.size != MASTER_KEY_LEN + MASTER_SALT_LEN) {
            throw SrtpException("SRTP master key+salt must be 30 bytes")
        }
        val key = keySalt.copyOfRange(0, MASTER_KEY_LEN)
        val salt = keySalt.copyOfRange(MASTER_KEY_LEN, keySalt.size)
        rtpKeys = DerivedKeys(key, salt, 0)
        rtcpKeys = DerivedKeys(key, salt, 3)
    }

    private fun window(windows: HashMap<Long, ReplayWindow>, ssrc: Long): ReplayWindow {
        val existing = windows[ssrc]
        if (existing != null) return existing
        if (windows.size >= MAX_STREAMS) throw SrtpException("too many SRTP streams")
        return ReplayWindow().also { windows[ssrc] = it }
    }

    private fun u32(buf: ByteArray, offset: Int): Long =
        ByteBuffer.wrap(buf, offset, 4).order(ByteOrder.BIG_ENDIAN).int.toLong() and 0xFFFFFFFFL

    private fun u16(buf: ByteArray, offset: Int): Int =
        ByteBuffer.wrap(buf, offset, 2).order(ByteOrder.BIG_ENDIAN).short.toInt() and 0xFFFF

    private fun putU32(value: Long): ByteArray =
        ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt(value.toInt()).array()

    fun protectRtp(packet: ByteArray): ByteArray = synchronized(lock) {
        val headerLen = rtpHeaderLen(packet)
        val ssrc = u32(packet, 8)
        val seq = u16(packet, 2)
        val (prevRoc, last) = txRoc[ssrc] ?: (0L to seq)
        var roc = prevRoc
        if (seq < last && last - seq > 0x8000) {
            roc = (roc + 1L) and 0xFFFFFFFFL
        }
        txRoc[ssrc] = roc to seq
        val index = (roc shl 16) or seq.toLong()
        val encPayload = rtpKeys.cryptCtr(rtpKeys.iv(ssrc, index), packet, headerLen, packet.size - headerLen)
        val body = packet.copyOfRange(0, headerLen) + encPayload
        val tag = rtpKeys.tag(body, putU32(roc))
        body + tag
    }

    fun unprotectRtp(packet: ByteArray): ByteArray = synchronized(lock) {
        if (packet.size < 12 + TAG_LEN) throw SrtpException("short SRTP packet")
        val bodyLen = packet.size - TAG_LEN
        val body = packet.copyOfRange(0, bodyLen)
        val tag = packet.copyOfRange(bodyLen, packet.size)
        val headerLen = rtpHeaderLen(body)
        val ssrc = u32(body, 8)
        val seq = u16(body, 2)
        val hadEntry = rxRoc.containsKey(ssrc)
        val (roc, last) = rxRoc[ssrc] ?: (0L to seq)
        var guess = roc
        if (last < 0x8000) {
            if (seq - last > 0x8000) {
                guess = (roc - 1L) and 0xFFFFFFFFL
            }
        } else if (last - 0x8000 > seq) {
            guess = (roc + 1L) and 0xFFFFFFFFL
        }
        val expectedTag = rtpKeys.tag(body, putU32(guess))
        if (!MessageDigest.isEqual(expectedTag, tag)) {
            throw SrtpException("SRTP authentication failed")
        }
        val index = (guess shl 16) or seq.toLong()
        window(rxRtpWindow, ssrc).check(index)
        if (!hadEntry || (guess == roc && seq > last) || guess == ((roc + 1L) and 0xFFFFFFFFL)) {
            rxRoc[ssrc] = guess to seq
        }
        val plain = rtpKeys.cryptCtr(rtpKeys.iv(ssrc, index), body, headerLen, body.size - headerLen)
        body.copyOfRange(0, headerLen) + plain
    }

    fun protectRtcp(packet: ByteArray): ByteArray = synchronized(lock) {
        if (packet.size < 8) throw SrtpException("short RTCP packet")
        val ssrc = u32(packet, 4)
        val index = ((txRtcpIndex[ssrc] ?: 0L) + 1L) and 0x7FFFFFFFL
        txRtcpIndex[ssrc] = index
        val encPayload = rtcpKeys.cryptCtr(rtcpKeys.iv(ssrc, index), packet, 8, packet.size - 8)
        val body = packet.copyOfRange(0, 8) + encPayload + putU32(0x80000000L or index)
        body + rtcpKeys.tag(body)
    }

    fun unprotectRtcp(packet: ByteArray): ByteArray = synchronized(lock) {
        if (packet.size < 8 + 4 + TAG_LEN) throw SrtpException("short SRTCP packet")
        val bodyWithIdx = packet.copyOfRange(0, packet.size - TAG_LEN)
        val tag = packet.copyOfRange(packet.size - TAG_LEN, packet.size)
        if (!MessageDigest.isEqual(rtcpKeys.tag(bodyWithIdx), tag)) {
            throw SrtpException("SRTCP authentication failed")
        }
        val eIndex = u32(bodyWithIdx, bodyWithIdx.size - 4)
        val body = bodyWithIdx.copyOfRange(0, bodyWithIdx.size - 4)
        val index = eIndex and 0x7FFFFFFFL
        val ssrc = u32(body, 4)
        window(rxRtcpWindow, ssrc).check(index)
        if ((eIndex and 0x80000000L) == 0L) {
            return body
        }
        val plain = rtcpKeys.cryptCtr(rtcpKeys.iv(ssrc, index), body, 8, body.size - 8)
        body.copyOfRange(0, 8) + plain
    }
}

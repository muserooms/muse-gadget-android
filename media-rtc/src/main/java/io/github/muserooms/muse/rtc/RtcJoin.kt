package io.github.muserooms.muse.rtc

import java.io.ByteArrayOutputStream
import java.math.BigInteger
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.text.SimpleDateFormat
import java.util.Base64
import java.util.Date
import java.util.Locale
import java.util.TimeZone

// ---------------------------------------------------------------------------
// Media-only Call JOIN (Thrift Compact + self-signed P-256 DTLS identity)
// Matches downloads/muse-gadget-sdk/linux/src/musegadget/rtc/join.py
// ---------------------------------------------------------------------------

data class JoinOffer(
    val payload: ByteArray,
    val clientUfrag: String,
    val serverUfrag: String,
    val clientPwd: String,
    val serverPwd: String,
    val srtpKey: ByteArray,
    val clientSessionId: String,
    val transactionId: Int,
)

data class JoinAnswer(
    val serverUfrag: String,
    val status: Int?,
    val ipv4: String,
    val ipv6: String,
)

object RtcJoin {
    const val AUDIO_TRACK_ASSISTANT = 1
    const val VIDEO_TRACK_ASSISTANT = 2
    const val VIDEO_TRACK_NONE = 8
    const val DTLS_ACTIVE = 1
    val ENDPOINT_TYPES = mapOf("META_AI" to 2, "HATCH" to 8)
    private const val MAX_RESPONSE_BYTES = 16 * 1024
    private const val MAX_DEPTH = 8
    private const val ICE_CHARS = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789+/"
    private val rng = SecureRandom()

    private class ThriftWriter {
        val out = ByteArrayOutputStream()
        private val lastStack = ArrayDeque<Int>().apply { addLast(0) }

        fun resetRoot() {
            lastStack.clear()
            lastStack.addLast(0)
        }

        private fun varint(nInput: Long) {
            var n = nInput
            while (true) {
                val b = (n and 0x7FL).toInt()
                n = n ushr 7
                if (n != 0L) {
                    out.write(b or 0x80)
                } else {
                    out.write(b)
                    return
                }
            }
        }

        private fun field(fid: Int, kind: Int) {
            val last = lastStack.last()
            val delta = fid - last
            if (delta in 1..15) {
                out.write((delta shl 4) or kind)
            } else {
                out.write(kind)
                varint(((fid.toLong() shl 1) xor (fid.toLong() shr 63)) and 0xFFFFFFFFL)
            }
            lastStack[lastStack.lastIndex] = fid
        }

        fun i32(fid: Int, value: Int) {
            field(fid, 5)
            val zz = ((value shl 1) xor (value shr 31)).toLong() and 0xFFFFFFFFL
            varint(zz)
        }

        fun boolean(fid: Int, value: Boolean) {
            field(fid, if (value) 1 else 2)
        }

        fun binary(fid: Int, data: ByteArray) {
            field(fid, 8)
            varint(data.size.toLong())
            out.write(data)
        }

        fun binary(fid: Int, text: String) = binary(fid, text.toByteArray(Charsets.UTF_8))

        fun begin(fid: Int) {
            field(fid, 12)
            lastStack.addLast(0)
        }

        fun end() {
            out.write(0)
            lastStack.removeLast()
        }

        fun stop() {
            out.write(0)
        }
    }

    private class ThriftReader(private val data: ByteArray) {
        private var pos = 0
        private var depth = 0

        private fun byte(): Int {
            if (pos >= data.size) throw IllegalArgumentException("truncated thrift message")
            return data[pos++].toInt() and 0xFF
        }

        private fun take(len: Int): ByteArray {
            if (len < 0 || pos + len > data.size) throw IllegalArgumentException("truncated thrift message")
            val slice = data.copyOfRange(pos, pos + len)
            pos += len
            return slice
        }

        private fun varint(): Long {
            var shift = 0
            var result = 0L
            while (shift < 64) {
                val b = byte()
                result = result or ((b and 0x7F).toLong() shl shift)
                if ((b and 0x80) == 0) return result
                shift += 7
            }
            throw IllegalArgumentException("thrift varint too long")
        }

        private fun checkCount(count: Int): Int {
            if (count < 0 || count > data.size - pos) {
                throw IllegalArgumentException("thrift container larger than message")
            }
            return count
        }

        private fun enter() {
            depth += 1
            if (depth > MAX_DEPTH) throw IllegalArgumentException("thrift message nested too deeply")
        }

        fun struct(): Map<Int, Any?> {
            enter()
            val fields = LinkedHashMap<Int, Any?>()
            var last = 0
            while (true) {
                val hdr = byte()
                if (hdr == 0) {
                    depth -= 1
                    return fields
                }
                val delta = hdr ushr 4
                val kind = hdr and 0x0F
                val fid = if (delta != 0) {
                    last + delta
                } else {
                    val raw = varint()
                    ((raw ushr 1) xor -(raw and 1L)).toInt()
                }
                last = fid
                fields[fid] = readValue(kind, inContainer = false)
            }
        }

        private fun readValue(kind: Int, inContainer: Boolean): Any? = when (kind) {
            1, 2 -> if (inContainer) byte() == 1 else kind == 1
            3 -> byte()
            4, 5, 6 -> {
                val raw = varint()
                (raw ushr 1) xor -(raw and 1L)
            }
            7 -> {
                take(8)
                null
            }
            8 -> take(varint().toInt())
            9, 10 -> {
                val hdr = byte()
                var count = hdr ushr 4
                val elem = hdr and 0x0F
                if (count == 15) count = varint().toInt()
                val safeCount = checkCount(count)
                enter()
                val list = ArrayList<Any?>(safeCount)
                repeat(safeCount) { list.add(readValue(elem, inContainer = true)) }
                depth -= 1
                list
            }
            11 -> {
                val count = checkCount(varint().toInt())
                if (count == 0) emptyMap<Any?, Any?>() else {
                    val kinds = byte()
                    enter()
                    val map = LinkedHashMap<Any?, Any?>(count)
                    repeat(count) {
                        val k = readValue(kinds ushr 4, inContainer = true)
                        val v = readValue(kinds and 0x0F, inContainer = true)
                        map[k] = v
                    }
                    depth -= 1
                    map
                }
            }
            12 -> struct()
            else -> throw IllegalArgumentException("unsupported thrift compact type $kind")
        }
    }

    private fun iceToken(length: Int): String = buildString(length) {
        repeat(length) {
            append(ICE_CHARS[rng.nextInt(ICE_CHARS.length)])
        }
    }

    private fun derLength(len: Int): ByteArray = when {
        len < 0x80 -> byteArrayOf(len.toByte())
        len < 0x100 -> byteArrayOf(0x81.toByte(), len.toByte())
        else -> byteArrayOf(0x82.toByte(), (len shr 8).toByte(), (len and 0xFF).toByte())
    }

    private fun derTlv(tag: Int, content: ByteArray): ByteArray {
        val lenBytes = derLength(content.size)
        return byteArrayOf(tag.toByte()) + lenBytes + content
    }

    private fun derSeq(vararg items: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        for (it in items) out.write(it)
        return derTlv(0x30, out.toByteArray())
    }

    private fun derSet(vararg items: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        for (it in items) out.write(it)
        return derTlv(0x31, out.toByteArray())
    }

    private fun derInt(value: BigInteger): ByteArray = derTlv(0x02, value.toByteArray())

    private fun derBitString(bytes: ByteArray): ByteArray = derTlv(0x03, byteArrayOf(0) + bytes)

    private fun derOid(vararg arcs: Int): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(arcs[0] * 40 + arcs[1])
        for (i in 2 until arcs.size) {
            var v = arcs[i]
            val tmp = ByteArrayOutputStream()
            tmp.write(v and 0x7F)
            v = v ushr 7
            while (v > 0) {
                tmp.write((v and 0x7F) or 0x80)
                v = v ushr 7
            }
            val rev = tmp.toByteArray().reversedArray()
            out.write(rev)
        }
        return derTlv(0x06, out.toByteArray())
    }

    private fun derUtcTime(date: Date): ByteArray {
        val fmt = SimpleDateFormat("yyMMddHHmmss'Z'", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }
        return derTlv(0x17, fmt.format(date).toByteArray(Charsets.US_ASCII))
    }

    private fun toPem(label: String, der: ByteArray): String {
        val b64 = Base64.getMimeEncoder(64, byteArrayOf('\n'.code.toByte())).encodeToString(der)
        return "-----BEGIN $label-----\n$b64\n-----END $label-----\n"
    }

    private data class DtlsIdentity(
        val privateKeyPem: String,
        val certPem: String,
        val sha256Fingerprint: String,
    )

    /** Generates an ephemeral self-signed P-256 X.509 certificate + PKCS#8 PEM + sha-256 fingerprint. */
    private fun generateDtlsIdentity(): DtlsIdentity {
        val kpg = KeyPairGenerator.getInstance("EC")
        kpg.initialize(ECGenParameterSpec("secp256r1"), rng)
        val kp = kpg.generateKeyPair()

        val ecdsaSha256Alg = derSeq(derOid(1, 2, 840, 10045, 4, 3, 2))
        val cnAttr = derSeq(derOid(2, 5, 4, 3), derTlv(0x0C, "musegadget".toByteArray(Charsets.UTF_8)))
        val name = derSeq(derSet(cnAttr))
        val nowMs = System.currentTimeMillis()
        val validity = derSeq(
            derUtcTime(Date(nowMs - 86_400_000L)),
            derUtcTime(Date(nowMs + 30L * 86_400_000L)),
        )
        val serial = BigInteger(62, rng).abs().add(BigInteger.ONE)
        val version = derTlv(0xA0, derInt(BigInteger.valueOf(2))) // v3
        val tbsCert = derSeq(
            version,
            derInt(serial),
            ecdsaSha256Alg,
            name,
            validity,
            name,
            kp.public.encoded, // already DER SubjectPublicKeyInfo
        )
        val sig = Signature.getInstance("SHA256withECDSA").apply {
            initSign(kp.private, rng)
            update(tbsCert)
        }.sign()
        val certDer = derSeq(tbsCert, ecdsaSha256Alg, derBitString(sig))

        val digest = MessageDigest.getInstance("SHA-256").digest(certDer)
        val fp = "sha-256 " + digest.joinToString(":") { "%02X".format(it.toInt() and 0xFF) }
        return DtlsIdentity(
            privateKeyPem = toPem("PRIVATE KEY", kp.private.encoded),
            certPem = toPem("CERTIFICATE", certDer),
            sha256Fingerprint = fp,
        )
    }

    private fun sessionParams(threadId: String?): ByteArray {
        val w = ThriftWriter()
        w.i32(1, 0)
        w.binary(2, ByteArray(0))
        w.binary(3, ByteArray(0))
        if (!threadId.isNullOrEmpty()) {
            w.binary(4, threadId)
        }
        w.stop()
        return w.out.toByteArray()
    }

    fun buildJoin(
        threadId: String?,
        edgeHost: String,
        edgePort: Int,
        vipType: Int,
        video: Boolean,
    ): JoinOffer {
        val clientUfrag = iceToken(4)
        val serverUfrag = iceToken(16)
        val clientPwd = iceToken(24)
        val serverPwd = iceToken(24)
        val srtpKey = ByteArray(30).also { rng.nextBytes(it) }
        val clientId = generateDtlsIdentity()
        val serverId = generateDtlsIdentity()
        val clientSessionId = (1_000_000_000L + (Math.abs(rng.nextLong()) % 9_000_000_000L)).toString()
        val transactionId = 1 + rng.nextInt(Int.MAX_VALUE - 1)

        val w = ThriftWriter()
        w.binary(1, clientSessionId)
        w.i32(3, transactionId)
        w.stop()
        w.resetRoot()
        w.begin(1) // body.joinRequest
        w.binary(1, clientUfrag)
        w.binary(2, serverUfrag)
        w.begin(3)
        w.binary(1, Base64.getEncoder().encode(srtpKey))
        w.binary(2, clientPwd)
        w.binary(3, serverPwd)
        w.binary(4, serverId.privateKeyPem)
        w.end()
        w.binary(4, clientId.sha256Fingerprint)
        w.binary(5, serverId.certPem)
        w.binary(6, "$edgeHost:$edgePort")
        val params = sessionParams(threadId)
        w.i32(8, DTLS_ACTIVE)
        w.i32(11, AUDIO_TRACK_ASSISTANT)
        w.i32(12, if (video) VIDEO_TRACK_ASSISTANT else VIDEO_TRACK_NONE)
        w.i32(13, vipType)
        w.boolean(14, false)
        w.binary(16, params)
        w.end()
        w.stop()

        return JoinOffer(
            payload = w.out.toByteArray(),
            clientUfrag = clientUfrag,
            serverUfrag = serverUfrag,
            clientPwd = clientPwd,
            serverPwd = serverPwd,
            srtpKey = srtpKey,
            clientSessionId = clientSessionId,
            transactionId = transactionId,
        )
    }

    @Suppress("UNCHECKED_CAST")
    fun parseJoinResponse(payload: ByteArray): JoinAnswer {
        if (payload.size > MAX_RESPONSE_BYTES) throw IllegalArgumentException("JOIN response is too large")
        val reader = ThriftReader(payload)
        val header = reader.struct()
        val body = reader.struct()
        val answer = body[2] as? Map<Int, Any?>
            ?: throw IllegalArgumentException("JOIN response carried no joinResponse")

        fun text(fid: Int): String {
            val v = answer[fid] ?: return ""
            val bytes = v as? ByteArray ?: throw IllegalArgumentException("malformed joinResponse")
            return String(bytes, Charsets.UTF_8)
        }

        val serverUfrag = text(1)
        if (serverUfrag.isEmpty()) throw IllegalArgumentException("JOIN response carried no server ufrag")
        val status = (header[4] as? Number)?.toInt()
        if (status != null && status != 200) {
            throw IllegalArgumentException("JOIN refused ($status)")
        }
        return JoinAnswer(
            serverUfrag = serverUfrag,
            status = status,
            ipv4 = text(2),
            ipv6 = text(3),
        )
    }
}

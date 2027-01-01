package io.github.muserooms.muse.protocol

import java.io.ByteArrayOutputStream

enum class NoiseServiceType(val code: Int) {
    DAEMON(0),
    SENTINEL(1),
    VAULT(2),
    AUTHD(3),
    GADGET(6);

    companion object {
        fun fromCode(code: Int): NoiseServiceType =
            entries.firstOrNull { it.code == code } ?: throw ProtoException("Unknown service type: $code")
    }
}

enum class NoiseResetCode(val code: Int) {
    UNSPECIFIED(0),
    CANCELLED(1),
    TIMEOUT(2),
    PROTOCOL_ERROR(3),
    REFUSED_STREAM(4),
    INTERNAL_ERROR(5),
    SERVICE_UNAVAILABLE(6);

    companion object {
        fun fromCode(code: Int): NoiseResetCode =
            entries.firstOrNull { it.code == code } ?: throw ProtoException("Unknown reset code: $code")
    }
}

data class NoiseHeader(val key: String = "", val value: String = "")

sealed class ServiceFrameValue {
    data class Request(
        val verb: String = "",
        val path: String = "",
        val headers: List<NoiseHeader> = emptyList(),
        val body: ByteArray = ByteArray(0),
        val endBody: Boolean = false,
    ) : ServiceFrameValue()

    data class Response(
        val status: Int = 0,
        val headers: List<NoiseHeader> = emptyList(),
        val body: ByteArray = ByteArray(0),
        val endBody: Boolean = false,
    ) : ServiceFrameValue()

    data class BodyChunk(
        val data: ByteArray = ByteArray(0),
        val endBody: Boolean = false,
    ) : ServiceFrameValue()

    data class Reset(
        val code: NoiseResetCode = NoiseResetCode.UNSPECIFIED,
        val reason: String = "",
    ) : ServiceFrameValue()
}

data class ServiceFrame(
    val streamId: Long = 0L,
    val value: ServiceFrameValue? = null,
)

object NoiseEnvelope {
    private fun decodeUtf8Strict(bytes: ByteArray): String = bytes.decodeToString(throwOnInvalidSequence = true)

    fun encodeHeader(h: NoiseHeader): ByteArray {
        val out = ByteArrayOutputStream()
        if (h.key.isNotEmpty()) out.write(NoiseProto.stringField(1, h.key))
        if (h.value.isNotEmpty()) out.write(NoiseProto.stringField(2, h.value))
        return out.toByteArray()
    }

    fun decodeHeader(data: ByteArray): NoiseHeader {
        var k = ""
        var v = ""
        var off = 0
        while (off < data.size) {
            val (fn, wt, next) = NoiseProto.readKey(data, off)
            off = when (fn) {
                1 -> {
                    if (wt != NoiseProto.WIRE_DELIMITED) throw ProtoException("Header.key wrong wire")
                    val (b, n) = NoiseProto.readDelimited(data, next)
                    k = decodeUtf8Strict(b)
                    n
                }
                2 -> {
                    if (wt != NoiseProto.WIRE_DELIMITED) throw ProtoException("Header.value wrong wire")
                    val (b, n) = NoiseProto.readDelimited(data, next)
                    v = decodeUtf8Strict(b)
                    n
                }
                else -> NoiseProto.skipField(data, next, wt)
            }
        }
        return NoiseHeader(k, v)
    }

    fun encodeRequest(req: ServiceFrameValue.Request): ByteArray {
        val out = ByteArrayOutputStream()
        if (req.verb.isNotEmpty()) out.write(NoiseProto.stringField(1, req.verb))
        if (req.path.isNotEmpty()) out.write(NoiseProto.stringField(2, req.path))
        for (h in req.headers) out.write(NoiseProto.delimitedField(3, encodeHeader(h)))
        if (req.body.isNotEmpty()) out.write(NoiseProto.bytesField(4, req.body))
        if (req.endBody) out.write(NoiseProto.boolField(5, true))
        return out.toByteArray()
    }

    fun decodeResponse(data: ByteArray): ServiceFrameValue.Response {
        var status = 0
        val headers = mutableListOf<NoiseHeader>()
        var body = ByteArray(0)
        var endBody = false
        var off = 0
        while (off < data.size) {
            val (fn, wt, next) = NoiseProto.readKey(data, off)
            off = when (fn) {
                1 -> {
                    if (wt != NoiseProto.WIRE_VARINT) throw ProtoException("Response.status wrong wire")
                    val (v, n) = NoiseProto.readVarint(data, next)
                    status = NoiseProto.decodeInt32(v)
                    n
                }
                2 -> {
                    if (wt != NoiseProto.WIRE_DELIMITED) throw ProtoException("Response.headers wrong wire")
                    val (b, n) = NoiseProto.readDelimited(data, next)
                    headers.add(decodeHeader(b))
                    n
                }
                3 -> {
                    if (wt != NoiseProto.WIRE_DELIMITED) throw ProtoException("Response.body wrong wire")
                    val (b, n) = NoiseProto.readDelimited(data, next)
                    body = b
                    n
                }
                4 -> {
                    if (wt != NoiseProto.WIRE_VARINT) throw ProtoException("Response.endBody wrong wire")
                    val (v, n) = NoiseProto.readVarint(data, next)
                    endBody = v != 0L
                    n
                }
                else -> NoiseProto.skipField(data, next, wt)
            }
        }
        return ServiceFrameValue.Response(status, headers, body, endBody)
    }

    fun encodeBodyChunk(chunk: ServiceFrameValue.BodyChunk): ByteArray {
        val out = ByteArrayOutputStream()
        if (chunk.data.isNotEmpty()) out.write(NoiseProto.bytesField(1, chunk.data))
        if (chunk.endBody) out.write(NoiseProto.boolField(2, true))
        return out.toByteArray()
    }

    fun decodeBodyChunk(data: ByteArray): ServiceFrameValue.BodyChunk {
        var chunkData = ByteArray(0)
        var endBody = false
        var off = 0
        while (off < data.size) {
            val (fn, wt, next) = NoiseProto.readKey(data, off)
            off = when (fn) {
                1 -> {
                    if (wt != NoiseProto.WIRE_DELIMITED) throw ProtoException("BodyChunk.data wrong wire")
                    val (b, n) = NoiseProto.readDelimited(data, next)
                    chunkData = b
                    n
                }
                2 -> {
                    if (wt != NoiseProto.WIRE_VARINT) throw ProtoException("BodyChunk.endBody wrong wire")
                    val (v, n) = NoiseProto.readVarint(data, next)
                    endBody = v != 0L
                    n
                }
                else -> NoiseProto.skipField(data, next, wt)
            }
        }
        return ServiceFrameValue.BodyChunk(chunkData, endBody)
    }

    fun encodeReset(reset: ServiceFrameValue.Reset): ByteArray {
        val out = ByteArrayOutputStream()
        if (reset.code != NoiseResetCode.UNSPECIFIED) out.write(NoiseProto.int32Field(1, reset.code.code))
        if (reset.reason.isNotEmpty()) out.write(NoiseProto.stringField(2, reset.reason))
        return out.toByteArray()
    }

    fun decodeReset(data: ByteArray): ServiceFrameValue.Reset {
        var code = NoiseResetCode.UNSPECIFIED
        var reason = ""
        var off = 0
        while (off < data.size) {
            val (fn, wt, next) = NoiseProto.readKey(data, off)
            off = when (fn) {
                1 -> {
                    if (wt != NoiseProto.WIRE_VARINT) throw ProtoException("Reset.code wrong wire")
                    val (v, n) = NoiseProto.readVarint(data, next)
                    code = NoiseResetCode.fromCode(NoiseProto.decodeInt32(v))
                    n
                }
                2 -> {
                    if (wt != NoiseProto.WIRE_DELIMITED) throw ProtoException("Reset.reason wrong wire")
                    val (b, n) = NoiseProto.readDelimited(data, next)
                    reason = decodeUtf8Strict(b)
                    n
                }
                else -> NoiseProto.skipField(data, next, wt)
            }
        }
        return ServiceFrameValue.Reset(code, reason)
    }

    fun encodeServiceFrame(frame: ServiceFrame): ByteArray {
        val out = ByteArrayOutputStream()
        if (frame.streamId != 0L) out.write(NoiseProto.int64Field(1, frame.streamId))
        when (val v = frame.value) {
            null -> Unit
            is ServiceFrameValue.Request -> out.write(NoiseProto.delimitedField(2, encodeRequest(v)))
            is ServiceFrameValue.Response -> throw ProtoException("Client never encodes Response")
            is ServiceFrameValue.BodyChunk -> out.write(NoiseProto.delimitedField(4, encodeBodyChunk(v)))
            is ServiceFrameValue.Reset -> out.write(NoiseProto.delimitedField(5, encodeReset(v)))
        }
        return out.toByteArray()
    }

    fun decodeServiceFrame(data: ByteArray): ServiceFrame {
        var streamId = 0L
        var value: ServiceFrameValue? = null
        var off = 0
        while (off < data.size) {
            val (fn, wt, next) = NoiseProto.readKey(data, off)
            off = when (fn) {
                1 -> {
                    if (wt != NoiseProto.WIRE_VARINT) throw ProtoException("stream_id wrong wire")
                    val (v, n) = NoiseProto.readVarint(data, next)
                    streamId = v
                    n
                }
                2 -> throw NoiseProtocolException("Unexpected request frame from server")
                3 -> {
                    if (wt != NoiseProto.WIRE_DELIMITED) throw ProtoException("response wrong wire")
                    val (b, n) = NoiseProto.readDelimited(data, next)
                    value = decodeResponse(b)
                    n
                }
                4 -> {
                    if (wt != NoiseProto.WIRE_DELIMITED) throw ProtoException("body_chunk wrong wire")
                    val (b, n) = NoiseProto.readDelimited(data, next)
                    value = decodeBodyChunk(b)
                    n
                }
                5 -> {
                    if (wt != NoiseProto.WIRE_DELIMITED) throw ProtoException("reset wrong wire")
                    val (b, n) = NoiseProto.readDelimited(data, next)
                    value = decodeReset(b)
                    n
                }
                else -> NoiseProto.skipField(data, next, wt)
            }
        }
        return ServiceFrame(streamId, value)
    }

    fun encodeServiceRequest(service: NoiseServiceType, payload: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        if (service != NoiseServiceType.DAEMON) {
            out.write(NoiseProto.varintField(1, service.code.toLong()))
        }
        if (payload.isNotEmpty()) {
            out.write(NoiseProto.bytesField(2, payload))
        }
        return out.toByteArray()
    }

    fun decodeServiceResponse(data: ByteArray): ByteArray {
        var payload = ByteArray(0)
        var off = 0
        while (off < data.size) {
            val (fn, wt, next) = NoiseProto.readKey(data, off)
            off = if (fn == 1) {
                if (wt != NoiseProto.WIRE_DELIMITED) throw ProtoException("ServiceResponse.payload wrong wire")
                val (b, n) = NoiseProto.readDelimited(data, next)
                payload = b
                n
            } else {
                NoiseProto.skipField(data, next, wt)
            }
        }
        return payload
    }
}

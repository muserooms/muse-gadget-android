package io.github.muserooms.muse.protocol

import java.io.ByteArrayOutputStream
import java.security.SecureRandom

data class NoiseTransportFrame(
    val chunkId: Long = 0L,
    val chunkIndex: Long = 0L,
    val totalChunks: Long = 1L,
    val payload: ByteArray = ByteArray(0),
)

object NoiseFraming {
    const val MAX_CHUNK_PAYLOAD = 65489
    const val MAX_PENDING_ASSEMBLIES = 16
    const val MAX_TOTAL_CHUNKS = 256L
    const val MAX_ASSEMBLY_BYTES = 16 * 1024 * 1024
    const val ASSEMBLY_TTL_MS = 60_000L
    private val rng = SecureRandom()

    fun encodeNoiseFrame(frame: NoiseTransportFrame): ByteArray {
        val out = ByteArrayOutputStream()
        if (frame.chunkId != 0L) out.write(NoiseProto.int64Field(1, frame.chunkId))
        if (frame.chunkIndex != 0L) out.write(NoiseProto.uint32Field(2, frame.chunkIndex))
        if (frame.totalChunks != 0L) out.write(NoiseProto.uint32Field(3, frame.totalChunks))
        if (frame.payload.isNotEmpty()) out.write(NoiseProto.bytesField(4, frame.payload))
        return out.toByteArray()
    }

    fun decodeNoiseFrame(data: ByteArray): NoiseTransportFrame {
        var chunkId = 0L
        var chunkIndex = 0L
        var totalChunks = 1L
        var payload = ByteArray(0)
        var offset = 0
        while (offset < data.size) {
            val (fn, wt, next) = NoiseProto.readKey(data, offset)
            offset = when (fn) {
                1 -> {
                    if (wt != NoiseProto.WIRE_VARINT) throw ProtoException("chunk_id wrong wire type")
                    val (v, n) = NoiseProto.readVarint(data, next)
                    chunkId = v
                    n
                }
                2 -> {
                    if (wt != NoiseProto.WIRE_VARINT) throw ProtoException("chunk_index wrong wire type")
                    val (v, n) = NoiseProto.readVarint(data, next)
                    chunkIndex = NoiseProto.decodeUint32(v)
                    n
                }
                3 -> {
                    if (wt != NoiseProto.WIRE_VARINT) throw ProtoException("total_chunks wrong wire type")
                    val (v, n) = NoiseProto.readVarint(data, next)
                    totalChunks = NoiseProto.decodeUint32(v)
                    n
                }
                4 -> {
                    if (wt != NoiseProto.WIRE_DELIMITED) throw ProtoException("payload wrong wire type")
                    val (b, n) = NoiseProto.readDelimited(data, next)
                    payload = b
                    n
                }
                else -> NoiseProto.skipField(data, next, wt)
            }
        }
        return NoiseTransportFrame(chunkId, chunkIndex, totalChunks, payload)
    }

    fun encodeNoiseFrames(data: ByteArray, chunkId: Long? = null): List<ByteArray> {
        val selectedId = chunkId ?: rng.nextLong()
        val totalChunks = maxOf(1, (data.size + MAX_CHUNK_PAYLOAD - 1) / MAX_CHUNK_PAYLOAD)
        require(totalChunks.toLong() <= MAX_TOTAL_CHUNKS) { "Payload too large for noise framing" }
        if (data.isEmpty()) {
            return listOf(encodeNoiseFrame(NoiseTransportFrame(selectedId, 0L, 1L, ByteArray(0))))
        }
        return (0 until totalChunks).map { idx ->
            val start = idx * MAX_CHUNK_PAYLOAD
            val end = minOf(start + MAX_CHUNK_PAYLOAD, data.size)
            encodeNoiseFrame(
                NoiseTransportFrame(
                    chunkId = selectedId,
                    chunkIndex = idx.toLong(),
                    totalChunks = totalChunks.toLong(),
                    payload = data.copyOfRange(start, end),
                )
            )
        }
    }

    class Decoder(private val clockMs: () -> Long = { System.nanoTime() / 1_000_000 }) {
        private class Assembly(
            val total: Int,
            val createdAtMs: Long,
            val chunks: MutableMap<Int, ByteArray> = HashMap(),
            var totalBytes: Int = 0,
        )

        private val pending = LinkedHashMap<Long, Assembly>()
        private var poisoned = false

        fun decode(frameBytes: ByteArray): ByteArray? {
            if (poisoned) throw IllegalStateException("NoiseFrameDecoder poisoned")
            try {
                val frame = decodeNoiseFrame(frameBytes)
                require(frame.totalChunks in 1..MAX_TOTAL_CHUNKS) { "Invalid totalChunks" }
                require(frame.chunkIndex in 0 until frame.totalChunks) { "chunkIndex out of range" }
                require(frame.payload.size <= MAX_CHUNK_PAYLOAD) { "Noise frame payload too large" }

                val now = clockMs()
                pending.entries.removeIf { now - it.value.createdAtMs > ASSEMBLY_TTL_MS }

                val totalInt = frame.totalChunks.toInt()
                val idxInt = frame.chunkIndex.toInt()
                val asm = pending.getOrPut(frame.chunkId) {
                    require(pending.size < MAX_PENDING_ASSEMBLIES) { "Too many pending noise assemblies" }
                    Assembly(total = totalInt, createdAtMs = now)
                }
                if (asm.total != totalInt || idxInt in asm.chunks) {
                    pending.remove(frame.chunkId)
                    throw IllegalArgumentException("Inconsistent or duplicate noise chunk")
                }
                asm.totalBytes += frame.payload.size
                if (asm.totalBytes > MAX_ASSEMBLY_BYTES) {
                    pending.remove(frame.chunkId)
                    throw IllegalArgumentException("Noise assembly exceeded byte budget")
                }
                asm.chunks[idxInt] = frame.payload
                if (asm.chunks.size < asm.total) return null
                pending.remove(frame.chunkId)
                if (asm.total == 1) return asm.chunks[0]!!
                val out = ByteArrayOutputStream(asm.totalBytes)
                for (i in 0 until asm.total) {
                    out.write(asm.chunks[i]!!)
                }
                return out.toByteArray()
            } catch (e: Exception) {
                poisoned = true
                throw e
            }
        }
    }
}

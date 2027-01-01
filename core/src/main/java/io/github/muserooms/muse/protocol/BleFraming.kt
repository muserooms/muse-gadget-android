package io.github.muserooms.muse.protocol

import java.io.ByteArrayOutputStream

object BleFraming {
    const val CHUNK_MAGIC: Byte = 0xFE.toByte()
    const val HEADER_BYTES = 3
    const val MAX_PACKET_BYTES = 160
    const val MAX_CHUNKS = 255
    const val MAX_MESSAGE_BYTES = 8192
    const val DEFAULT_ATT_MTU = 23
    const val CHUNK_STAGGER_MS = 50L

    fun encodeChunks(data: ByteArray, mtu: Int = DEFAULT_ATT_MTU): List<ByteArray> {
        val notifyMax = minOf(if (mtu > 3) mtu - 3 else 20, MAX_PACKET_BYTES)
        val usable = notifyMax - HEADER_BYTES
        require(usable > 0) { "Invalid BLE MTU: $mtu" }
        val fragments = mutableListOf<ByteArray>()
        if (data.isEmpty()) {
            fragments.add(ByteArray(0))
        } else {
            var offset = 0
            while (offset < data.size) {
                val end = minOf(offset + usable, data.size)
                fragments.add(data.copyOfRange(offset, end))
                offset = end
            }
        }
        require(fragments.size <= MAX_CHUNKS) {
            "Message needs ${fragments.size} chunks (max $MAX_CHUNKS)"
        }
        val total = fragments.size
        return fragments.mapIndexed { idx, frag ->
            ByteArray(HEADER_BYTES + frag.size).also { pkt ->
                pkt[0] = CHUNK_MAGIC
                pkt[1] = idx.toByte()
                pkt[2] = total.toByte()
                System.arraycopy(frag, 0, pkt, HEADER_BYTES, frag.size)
            }
        }
    }

    class ChunkAssembler(private val maxBytes: Int = MAX_MESSAGE_BYTES) {
        private val buf = ByteArrayOutputStream()
        private var total = 0
        private var next = 0

        fun reset() {
            buf.reset()
            total = 0
            next = 0
        }

        fun feed(packet: ByteArray): ByteArray? {
            if (packet.size < HEADER_BYTES || packet[0] != CHUNK_MAGIC) {
                return packet.copyOf()
            }
            val index = packet[1].toInt() and 0xFF
            val pktTotal = packet[2].toInt() and 0xFF
            val fragLen = packet.size - HEADER_BYTES
            if (pktTotal == 0) {
                reset()
                return null
            }
            if (index == 0 || pktTotal != total) {
                reset()
                total = pktTotal
            }
            if (index != next || index >= total) {
                reset()
                return null
            }
            if (buf.size() + fragLen > maxBytes) {
                reset()
                return null
            }
            buf.write(packet, HEADER_BYTES, fragLen)
            next = index + 1
            if (next < total) {
                return null
            }
            val complete = buf.toByteArray()
            reset()
            return complete
        }
    }
}

package io.github.muserooms.muse.rtc

/**
 * Decodes the sound of one call. A MediaCodec that failed fails on every later packet, so a new decoder takes its
 * place: at once, then at most once per [RESTART_MS], so that a device without a working one is not kept busy.
 */
internal class RestartingOpusDecoder(
    private val clock: () -> Long,
    private val create: () -> OpusDecoderEngine,
) : AutoCloseable {
    private var decoder: OpusDecoderEngine? = null
    private var createdAt: Long? = null

    /** Null when this packet could not be decoded. */
    fun decode(packet: ByteArray): ByteArray? {
        val current = decoder ?: run {
            createdAt?.let { if (clock() - it < RESTART_MS) return null }
            createdAt = clock()
            runCatching(create).getOrNull()?.also { decoder = it } ?: return null
        }
        return try {
            current.decode(packet)
        } catch (_: Exception) {
            close()
            null
        }
    }

    override fun close() {
        decoder?.let { runCatching(it::close) }
        decoder = null
    }
}

internal const val RESTART_MS = 1_000L

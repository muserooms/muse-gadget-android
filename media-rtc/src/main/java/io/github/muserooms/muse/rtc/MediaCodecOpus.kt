package io.github.muserooms.muse.rtc

import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaFormat
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Opus with Android's own codec (MediaCodec, "audio/opus"), so the library ships no codec of its own.
 * Android 10 and later have both the encoder and the decoder; this library needs Android 11.
 */
internal object MediaCodecOpus {
    const val MIME = MediaFormat.MIMETYPE_AUDIO_OPUS
    const val TIMEOUT_US = 10_000L
    /** How long one call waits for the codec's answer before giving up on this frame. */
    const val ANSWER_WAIT_NS = 50_000_000L
    const val FRAME_US = 20_000L

    /** The OpusHead identification header (RFC 7845 §5.1) for 48 kHz mono with no pre-skip. */
    fun opusHead(channels: Int = 1, preSkip: Int = 0, inputRate: Int = MuseOpusEncoder.SAMPLE_RATE): ByteArray =
        ByteBuffer.allocate(19).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("OpusHead".toByteArray(Charsets.US_ASCII))
            put(1) // version
            put(channels.toByte())
            putShort(preSkip.toShort())
            putInt(inputRate)
            putShort(0) // output gain
            put(0) // channel mapping family: mono or stereo
        }.array()

    /** A little-endian 64-bit value, as MediaCodec takes the Opus delay and seek pre-roll (in ns). */
    fun nanos(value: Long): ByteArray = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(value).array()

    /**
     * Waits for the codec's next output and returns its bytes, skipping codec-config buffers. Returns
     * an empty array when nothing comes within [ANSWER_WAIT_NS].
     */
    fun nextOutput(codec: MediaCodec, info: MediaCodec.BufferInfo): ByteArray {
        val deadline = System.nanoTime() + ANSWER_WAIT_NS
        while (true) {
            val index = codec.dequeueOutputBuffer(info, TIMEOUT_US)
            if (index >= 0) {
                take(codec, info, index)?.let { return it }
            } else if (index == MediaCodec.INFO_TRY_AGAIN_LATER && System.nanoTime() > deadline) {
                return ByteArray(0)
            }
        }
    }

    /**
     * Takes every output the codec already has, without waiting, in order. An answer that came after
     * [nextOutput] gave up is collected here, so late answers cannot pile up in the codec until it
     * has no free buffer.
     */
    fun ready(codec: MediaCodec, info: MediaCodec.BufferInfo): List<ByteArray> {
        val out = ArrayList<ByteArray>(2)
        while (true) {
            val index = codec.dequeueOutputBuffer(info, 0)
            if (index >= 0) take(codec, info, index)?.let(out::add)
            else if (index == MediaCodec.INFO_TRY_AGAIN_LATER) return out
        }
    }

    private fun take(codec: MediaCodec, info: MediaCodec.BufferInfo, index: Int): ByteArray? {
        val config = info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
        val bytes = if (!config && info.size > 0) {
            val buffer = requireNotNull(codec.getOutputBuffer(index))
            buffer.position(info.offset)
            buffer.limit(info.offset + info.size)
            ByteArray(info.size).also(buffer::get)
        } else null
        codec.releaseOutputBuffer(index, false)
        return bytes
    }

    fun queue(codec: MediaCodec, data: ByteArray, ptsUs: Long) {
        val index = codec.dequeueInputBuffer(TIMEOUT_US * 5)
        check(index >= 0) { "Opus codec has no input buffer" }
        val buffer = requireNotNull(codec.getInputBuffer(index))
        buffer.clear()
        buffer.put(data)
        codec.queueInputBuffer(index, 0, data.size, ptsUs, 0)
    }

    fun release(codec: MediaCodec) {
        runCatching { codec.stop() }
        runCatching { codec.release() }
    }
}

internal class MediaCodecOpusEncoder(bitrate: Int) : OpusEncoderEngine {
    internal val codec: MediaCodec = MediaCodec.createEncoderByType(MediaCodecOpus.MIME)
    private val info = MediaCodec.BufferInfo()
    private var ptsUs = 0L

    init {
        try {
            val format = MediaFormat.createAudioFormat(MediaCodecOpus.MIME, MuseOpusEncoder.SAMPLE_RATE, 1).apply {
                setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
                setInteger(MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, MuseOpusEncoder.FRAME_BYTES)
                // The libopus build used complexity 5 for voice; the same here where the codec takes it.
                setInteger(MediaFormat.KEY_COMPLEXITY, 5)
            }
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            codec.start()
        } catch (e: Exception) {
            MediaCodecOpus.release(codec)
            throw IllegalStateException("Opus encoder unavailable", e)
        }
    }

    override fun encode(pcm48k20ms: ByteArray): ByteArray {
        require(pcm48k20ms.size == MuseOpusEncoder.FRAME_BYTES) { "Opus frames are 20 ms of 48 kHz mono PCM16" }
        // A packet that came late is older than the one this frame makes: send only the newest.
        val late = MediaCodecOpus.ready(codec, info).lastOrNull()
        MediaCodecOpus.queue(codec, pcm48k20ms, ptsUs)
        ptsUs += MediaCodecOpus.FRAME_US
        return MediaCodecOpus.nextOutput(codec, info).takeIf { it.isNotEmpty() } ?: late ?: ByteArray(0)
    }

    override fun close() = MediaCodecOpus.release(codec)
}

internal class MediaCodecOpusDecoder : OpusDecoderEngine {
    private val codec = MediaCodec.createDecoderByType(MediaCodecOpus.MIME)
    private val info = MediaCodec.BufferInfo()
    private var ptsUs = 0L

    init {
        try {
            val format = MediaFormat.createAudioFormat(MediaCodecOpus.MIME, MuseOpusEncoder.SAMPLE_RATE, 1).apply {
                setByteBuffer("csd-0", ByteBuffer.wrap(MediaCodecOpus.opusHead()))
                setByteBuffer("csd-1", ByteBuffer.wrap(MediaCodecOpus.nanos(0)))
                setByteBuffer("csd-2", ByteBuffer.wrap(MediaCodecOpus.nanos(80_000_000)))
                setInteger(MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
            }
            codec.configure(format, null, null, 0)
            codec.start()
        } catch (e: Exception) {
            MediaCodecOpus.release(codec)
            throw IllegalStateException("Opus decoder unavailable", e)
        }
    }

    override fun decode(packet: ByteArray?): ByteArray {
        // MediaCodec has no loss concealment: a lost packet is 20 ms of silence.
        if (packet == null || packet.isEmpty()) {
            ptsUs += MediaCodecOpus.FRAME_US
            return ByteArray(MuseOpusEncoder.FRAME_BYTES)
        }
        // Sound that came late is played before this packet's, so none of it is lost.
        val late = MediaCodecOpus.ready(codec, info)
        MediaCodecOpus.queue(codec, packet, ptsUs)
        ptsUs += MediaCodecOpus.FRAME_US
        val now = MediaCodecOpus.nextOutput(codec, info)
        if (late.isEmpty()) return now
        return (late + now).fold(ByteArray(0)) { all, part -> all + part }
    }

    override fun close() = MediaCodecOpus.release(codec)
}

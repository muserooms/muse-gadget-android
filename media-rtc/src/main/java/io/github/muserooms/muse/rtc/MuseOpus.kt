package io.github.muserooms.muse.rtc

import java.io.Closeable
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.round
import kotlin.math.sin

/**
 * libopus through JNI, for the JVM on a computer only: the interoperability tests run the codec there,
 * where Android's MediaCodec does not exist. Android builds do not ship this library.
 */
internal object MuseOpusNative {
    init {
        System.loadLibrary("muse_opus")
    }

    @JvmStatic
    external fun nativeCreateEncoder(bitrate: Int): Long

    @JvmStatic
    external fun nativeDestroyEncoder(handle: Long)

    @JvmStatic
    external fun nativeEncode(handle: Long, pcm48kLe: ByteArray, frameSamples: Int): ByteArray?

    @JvmStatic
    external fun nativeCreateDecoder(): Long

    @JvmStatic
    external fun nativeDestroyDecoder(handle: Long)

    @JvmStatic
    external fun nativeDecode(handle: Long, packet: ByteArray?): ByteArray?
}

internal interface OpusEncoderEngine : Closeable {
    /** One 20 ms frame of 48 kHz mono PCM16LE in; one Opus packet out, or empty while the codec warms up. */
    fun encode(pcm48k20ms: ByteArray): ByteArray
}

internal interface OpusDecoderEngine : Closeable {
    /** One Opus packet in (null for a lost one); 48 kHz mono PCM16LE out. */
    fun decode(packet: ByteArray?): ByteArray
}

internal object OpusEngines {
    /** True on Android; false on a computer's JVM, where the tests run. */
    val onAndroid: Boolean = System.getProperty("java.vm.name") == "Dalvik" ||
        System.getProperty("java.vendor")?.contains("Android") == true

    fun encoder(bitrate: Int): OpusEncoderEngine =
        if (onAndroid) MediaCodecOpusEncoder(bitrate) else NativeOpusEncoder(bitrate)

    fun decoder(): OpusDecoderEngine = if (onAndroid) MediaCodecOpusDecoder() else NativeOpusDecoder()
}

private class NativeOpusEncoder(bitrate: Int) : OpusEncoderEngine {
    private var handle: Long = MuseOpusNative.nativeCreateEncoder(bitrate)

    init {
        check(handle != 0L) { "Failed to create native Opus encoder" }
    }

    override fun encode(pcm48k20ms: ByteArray): ByteArray {
        check(handle != 0L) { "OpusEncoder is closed" }
        return MuseOpusNative.nativeEncode(handle, pcm48k20ms, MuseOpusEncoder.FRAME_SAMPLES)
            ?: throw IllegalStateException("opus_encode failed")
    }

    override fun close() {
        val h = handle
        handle = 0L
        if (h != 0L) MuseOpusNative.nativeDestroyEncoder(h)
    }
}

private class NativeOpusDecoder : OpusDecoderEngine {
    private var handle: Long = MuseOpusNative.nativeCreateDecoder()

    init {
        check(handle != 0L) { "Failed to create native Opus decoder" }
    }

    override fun decode(packet: ByteArray?): ByteArray {
        check(handle != 0L) { "OpusDecoder is closed" }
        return MuseOpusNative.nativeDecode(handle, packet) ?: throw IllegalStateException("opus_decode failed")
    }

    override fun close() {
        val h = handle
        handle = 0L
        if (h != 0L) MuseOpusNative.nativeDestroyDecoder(h)
    }
}

/** Opus at 48 kHz mono, 20 ms frames, voice settings. Android's own codec on a device. */
class MuseOpusEncoder(bitrate: Int = 32000) : Closeable {
    companion object {
        const val SAMPLE_RATE = 48000
        const val FRAME_SAMPLES = 960 // 20 ms @ 48 kHz
        const val FRAME_BYTES = FRAME_SAMPLES * 2
    }

    private val lock = Any()
    private var engine: OpusEncoderEngine? = OpusEngines.encoder(bitrate)

    /** The Opus packet for [pcm48k20ms]; empty while the codec is still warming up (send nothing then). */
    fun encode(pcm48k20ms: ByteArray): ByteArray = synchronized(lock) {
        (engine ?: throw IllegalStateException("OpusEncoder is closed")).encode(pcm48k20ms)
    }

    override fun close() = synchronized(lock) {
        engine?.close()
        engine = null
    }
}

class MuseOpusDecoder : Closeable {
    private val lock = Any()
    private var engine: OpusDecoderEngine? = OpusEngines.decoder()

    /** PCM for [packet]; a lost packet (null) gives 20 ms of silence on Android, concealment on the JVM. */
    fun decode(packet: ByteArray?): ByteArray = synchronized(lock) {
        (engine ?: throw IllegalStateException("OpusDecoder is closed")).decode(packet)
    }

    override fun close() = synchronized(lock) {
        engine?.close()
        engine = null
    }
}

class Pcm24To48 {
    private var prevSample: Int = 0

    fun feed(pcm24kLe: ByteArray): ByteArray {
        val count = pcm24kLe.size / 2
        if (count <= 0) return ByteArray(0)
        val inBuf = ByteBuffer.wrap(pcm24kLe).order(ByteOrder.LITTLE_ENDIAN)
        val out = ByteArray(count * 4)
        val outBuf = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN)
        var prev = prevSample
        for (i in 0 until count) {
            val cur = inBuf.short.toInt()
            val mid = (prev + cur) shr 1
            outBuf.putShort(mid.toShort())
            outBuf.putShort(cur.toShort())
            prev = cur
        }
        prevSample = prev
        return out
    }
}

/** 48 kHz -> 24 kHz Hann-windowed low-pass FIR decimator matching muse-gadget-sdk voice_audio.py. */
class Pcm48To24 {
    companion object {
        private val TAPS: DoubleArray = run {
            val count = 64
            val cutoff = 0.45
            val mid = (count - 1) / 2.0
            val raw = DoubleArray(count) { k ->
                val offset = k - mid
                val angle = PI * cutoff * offset
                val sinc = sin(angle) / angle
                val win = 0.5 * (1.0 - cos(2.0 * PI * k / (count - 1)))
                sinc * win
            }
            val sum = raw.sum()
            DoubleArray(count) { i -> raw[count - 1 - i] / sum }
        }
    }

    private val history = DoubleArray(TAPS.size - 1)
    private var parity = 1

    fun feed(pcm48kLe: ByteArray): ByteArray {
        require(pcm48kLe.size % 2 == 0) { "Expected whole PCM16LE samples" }
        val count = pcm48kLe.size / 2
        if (count <= 0) return ByteArray(0)
        val inBuf = ByteBuffer.wrap(pcm48kLe).order(ByteOrder.LITTLE_ENDIAN)
        val combined = DoubleArray(history.size + count)
        System.arraycopy(history, 0, combined, 0, history.size)
        for (i in 0 until count) {
            combined[history.size + i] = inBuf.short.toDouble()
        }
        val outList = ShortArray((count + 1) / 2)
        var outCount = 0
        var i = parity
        while (i < count) {
            var acc = 0.0
            for (t in TAPS.indices) {
                acc += combined[i + t] * TAPS[t]
            }
            outList[outCount++] = round(acc).toInt().coerceIn(-32768, 32767).toShort()
            i += 2
        }
        parity = i - count
        System.arraycopy(combined, count, history, 0, history.size)

        val outBytes = ByteArray(outCount * 2)
        val outBuf = ByteBuffer.wrap(outBytes).order(ByteOrder.LITTLE_ENDIAN)
        for (j in 0 until outCount) {
            outBuf.putShort(outList[j])
        }
        return outBytes
    }
}

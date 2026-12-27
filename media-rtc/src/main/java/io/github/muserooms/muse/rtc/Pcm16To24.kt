package io.github.muserooms.muse.rtc

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.round
import kotlin.math.sin

/**
 * Streaming 16 kHz to 24 kHz PCM16LE resampler (up by 3, windowed-sinc low pass at 7.6 kHz, down by
 * 2). For a microphone that only runs at 16 kHz: Android's capture path resamples by linear
 * interpolation, which costs a wake word detector part of its score. The output lags the input by
 * 1.5 ms and is exactly 1.5 times as long, for any input of whole sample pairs.
 */
class Pcm16To24 {
    companion object {
        private const val HALF = 72
        private const val HISTORY = 64
        /** The 48 kHz prototype filter, scaled for the gain of 3 the zero stuffing takes away. */
        internal val TAPS: DoubleArray = run {
            val count = 2 * HALF + 1
            val fc = 7_600.0 / 48_000.0
            val raw = DoubleArray(count) { i ->
                val m = (i - HALF).toDouble()
                val sinc = if (m == 0.0) 2 * fc else sin(2 * PI * fc * m) / (PI * m)
                val w = 0.42 - 0.5 * cos(2 * PI * i / (count - 1)) + 0.08 * cos(4 * PI * i / (count - 1))
                sinc * w
            }
            val sum = raw.sum()
            DoubleArray(count) { i -> raw[i] * 3.0 / sum }
        }
    }

    private val history = DoubleArray(HISTORY)
    private var inTotal = 0L
    private var outTotal = 0L

    fun feed(pcm16kLe: ByteArray): ByteArray {
        require(pcm16kLe.size % 2 == 0) { "Expected whole PCM16LE samples" }
        val count = pcm16kLe.size / 2
        if (count == 0) return ByteArray(0)
        val inBuf = ByteBuffer.wrap(pcm16kLe).order(ByteOrder.LITTLE_ENDIAN)
        val out = ShortArray(count * 3 / 2 + 2)
        var produced = 0
        repeat(count) {
            history[(inTotal % HISTORY).toInt()] = inBuf.short.toDouble()
            inTotal++
            while (true) {
                // Output n sits at 48 kHz position 2n, delayed by HALF so it needs no later input.
                val p = 2 * outTotal - HALF
                val last = Math.floorDiv(p + HALF, 3L)
                if (last > inTotal - 1) break
                val first = Math.floorDiv(p - HALF + 2, 3L)
                var acc = 0.0
                var j = maxOf(first, 0L)
                while (j <= last) {
                    acc += TAPS[(3 * j - p + HALF).toInt()] * history[(j % HISTORY).toInt()]
                    j++
                }
                out[produced++] = round(acc).toInt().coerceIn(-32768, 32767).toShort()
                outTotal++
            }
        }
        val bytes = ByteArray(produced * 2)
        val outBuf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        for (k in 0 until produced) outBuf.putShort(out[k])
        return bytes
    }
}

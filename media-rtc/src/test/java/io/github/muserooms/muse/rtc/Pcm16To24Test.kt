package io.github.muserooms.muse.rtc

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.sin
import kotlin.math.sqrt

class Pcm16To24Test {
    private fun tone(hz: Double, samples: Int, rate: Int = 16_000, amp: Double = 8_000.0): ByteArray {
        val b = ByteBuffer.allocate(samples * 2).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until samples) b.putShort((amp * sin(2 * PI * hz * i / rate)).toInt().toShort())
        return b.array()
    }

    private fun shorts(b: ByteArray): DoubleArray {
        val s = ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        return DoubleArray(s.remaining()) { s.get(it).toDouble() }
    }

    /** Amplitude of [hz] in [x] at 24 kHz and what is left over, skipping the start. */
    private fun fit(x: DoubleArray, hz: Double): Pair<Double, Double> {
        val from = 200
        var c = 0.0; var s = 0.0
        for (i in from until x.size) {
            c += x[i] * kotlin.math.cos(2 * PI * hz * i / 24_000); s += x[i] * sin(2 * PI * hz * i / 24_000)
        }
        val n = (x.size - from).toDouble()
        c *= 2 / n; s *= 2 / n
        var rest = 0.0
        for (i in from until x.size) {
            val e = x[i] - (c * kotlin.math.cos(2 * PI * hz * i / 24_000) + s * sin(2 * PI * hz * i / 24_000))
            rest += e * e
        }
        return sqrt(c * c + s * s) to sqrt(rest / n)
    }

    @Test fun eachTwentyMillisecondFrameBecomesExactlyOne() {
        val r = Pcm16To24()
        repeat(5) { assertEquals(960, r.feed(ByteArray(640)).size) }
    }

    @Test fun chunkingDoesNotChangeTheOutput() {
        val input = tone(1_000.0, 1_600)
        val whole = Pcm16To24().feed(input)
        val r = Pcm16To24()
        val parts = listOf(2, 640, 34, 1_200, input.size - 1_876).fold(0 to ByteArray(0)) { (at, acc), len ->
            (at + len) to (acc + r.feed(input.copyOfRange(at, at + len)))
        }.second
        assertArrayEquals(whole, parts)
    }

    @Test fun speechBandTonesPassCleanly() {
        for (hz in listOf(300.0, 1_000.0, 3_000.0, 6_000.0)) {
            val (amp, rest) = fit(shorts(Pcm16To24().feed(tone(hz, 4_000))), hz)
            assertEquals("gain at $hz Hz", 8_000.0, amp, 400.0)
            // Linear interpolation leaves images about 25 dB down at 3 kHz; this keeps them past 50 dB.
            assertTrue("leftover at $hz Hz: $rest", rest < 8_000.0 / 316)
        }
    }
}

class CaptureRateTest {
    @Test fun theMicrophonesOwnRateIsUsedWhenItCanBe() {
        assertEquals(16000, io.github.muserooms.muse.audio.AndroidMic24kCapture.captureRateFor(16000))
        assertEquals(48000, io.github.muserooms.muse.audio.AndroidMic24kCapture.captureRateFor(48000))
        assertEquals(24000, io.github.muserooms.muse.audio.AndroidMic24kCapture.captureRateFor(24000))
        assertEquals(24000, io.github.muserooms.muse.audio.AndroidMic24kCapture.captureRateFor(44100))
        assertEquals(24000, io.github.muserooms.muse.audio.AndroidMic24kCapture.captureRateFor(null))
    }
}

package io.github.muserooms.muse.rtc

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.sin
import kotlin.math.sqrt

/** Runs on a device: the platform Opus codec must round-trip speech-band audio. */
@RunWith(AndroidJUnit4::class)
class MediaCodecOpusDeviceTest {
    private fun tone(frame: Int): ShortArray = ShortArray(MuseOpusEncoder.FRAME_SAMPLES) { i ->
        val n = frame * MuseOpusEncoder.FRAME_SAMPLES + i
        (8000 * sin(2 * PI * 440 * n / MuseOpusEncoder.SAMPLE_RATE)).toInt().toShort()
    }

    private fun bytes(pcm: ShortArray): ByteArray =
        ByteBuffer.allocate(pcm.size * 2).order(ByteOrder.LITTLE_ENDIAN).apply { asShortBuffer().put(pcm) }.array()

    private fun shorts(pcm: ByteArray): ShortArray =
        ShortArray(pcm.size / 2).also { ByteBuffer.wrap(pcm).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(it) }

    private fun rms(pcm: ShortArray) = sqrt(pcm.sumOf { it.toDouble() * it } / pcm.size)

    @Test fun usesThePlatformCodec() = assertTrue(OpusEngines.onAndroid)

    @Test fun aToneSurvivesEncodeAndDecode() {
        val encoder = MuseOpusEncoder()
        val decoder = MuseOpusDecoder()
        try {
            val out = ArrayList<ShortArray>()
            var packets = 0
            for (f in 0 until 50) {
                val packet = encoder.encode(bytes(tone(f)))
                if (packet.isEmpty()) continue
                packets++
                assertTrue("packet ${packet.size} bytes", packet.size in 1..1275)
                val pcm = decoder.decode(packet)
                if (pcm.isNotEmpty()) out += shorts(pcm)
            }
            assertTrue("packets $packets", packets >= 45)
            val tail = out.drop(10).flatMap { it.asList() }.toShortArray()
            assertTrue("decoded ${tail.size} samples", tail.size >= 30 * MuseOpusEncoder.FRAME_SAMPLES)
            // The input RMS is about 5657; a working codec keeps it within a few dB.
            val level = rms(tail)
            assertTrue("rms $level", level in 3000.0..9000.0)
        } finally {
            encoder.close(); decoder.close()
        }
    }

    @Test fun theEncoderRecoversAfterAnswersPileUp() {
        val encoder = MediaCodecOpusEncoder(32000)
        try {
            // Frames the codec answers but nobody collects, as when every answer came too late,
            // until the codec has no free input buffer.
            var queued = 0
            while (queued < 64 && runCatching { MediaCodecOpus.queue(encoder.codec, bytes(tone(queued)), queued * 20_000L) }.isSuccess) {
                queued++
                Thread.sleep(5)
            }
            assertTrue("queued $queued", queued > 0)
            var packets = 0
            for (f in 0 until 50) if (encoder.encode(bytes(tone(queued + f))).isNotEmpty()) packets++
            assertTrue("packets $packets", packets >= 45)
        } finally {
            encoder.close()
        }
    }

    @Test fun aLostPacketDecodesToOneFrameOfSilence() {
        val decoder = MuseOpusDecoder()
        try {
            val pcm = decoder.decode(null)
            assertEquals(MuseOpusEncoder.FRAME_BYTES, pcm.size)
            assertTrue(pcm.all { it == 0.toByte() })
        } finally {
            decoder.close()
        }
    }
}

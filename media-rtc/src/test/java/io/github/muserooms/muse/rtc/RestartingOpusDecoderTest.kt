package io.github.muserooms.muse.rtc

import org.junit.Assert.*
import org.junit.Test

class RestartingOpusDecoderTest {
    private var now = 0L
    private var broken = false
    private var created = 0
    private var closed = 0
    private val packet = ByteArray(1)

    private inner class Engine : OpusDecoderEngine {
        private var failed = false
        override fun decode(packet: ByteArray?): ByteArray {
            if (broken) failed = true
            check(!failed)
            return ByteArray(2)
        }
        override fun close() { closed++ }
    }

    private val decoder = RestartingOpusDecoder({ now }) { created++; Engine() }

    @Test fun aFailedDecoderIsReplacedAtOnce() {
        assertNotNull(decoder.decode(packet))
        now = 5_000
        broken = true
        assertNull(decoder.decode(packet))
        broken = false
        assertNotNull(decoder.decode(packet))
        assertEquals(2, created)
        assertEquals(1, closed)
        decoder.close()
        assertEquals(2, closed)
    }

    @Test fun oneThatKeepsFailingIsReplacedOnceASecond() {
        broken = true
        repeat(100) {
            assertNull(decoder.decode(packet))
            now += 20
        }
        assertEquals(2, created)
        assertEquals(2, closed)
    }

    @Test fun aDeviceWithoutADecoderDoesNotEndTheCall() {
        var tries = 0
        val none = RestartingOpusDecoder({ now }) { tries++; error("no codec") }
        assertNull(none.decode(packet))
        assertNull(none.decode(packet))
        assertEquals(1, tries)
    }
}

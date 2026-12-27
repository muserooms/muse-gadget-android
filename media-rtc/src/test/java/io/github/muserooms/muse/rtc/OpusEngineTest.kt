package io.github.muserooms.muse.rtc

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class OpusEngineTest {
    @Test fun aComputersJvmIsNotAndroid() {
        // On a device the codec is MediaCodec; only the computer's JVM falls back to libopus.
        assertFalse(OpusEngines.onAndroid)
    }

    @Test fun opusHeadFollowsRfc7845() {
        val head = MediaCodecOpus.opusHead()
        assertEquals(19, head.size)
        assertEquals("OpusHead", head.copyOfRange(0, 8).decodeToString())
        assertEquals(1, head[8].toInt()) // version
        assertEquals(1, head[9].toInt()) // mono
        assertArrayEquals(byteArrayOf(0, 0), head.copyOfRange(10, 12)) // no pre-skip
        // 48000 little-endian.
        assertArrayEquals(byteArrayOf(0x80.toByte(), 0xBB.toByte(), 0, 0), head.copyOfRange(12, 16))
        assertArrayEquals(byteArrayOf(0, 0, 0), head.copyOfRange(16, 19)) // gain 0, mapping family 0
    }

    @Test fun preSkipAndChannelsAreWrittenLittleEndian() {
        val head = MediaCodecOpus.opusHead(channels = 2, preSkip = 312)
        assertEquals(2, head[9].toInt())
        assertArrayEquals(byteArrayOf(0x38, 0x01), head.copyOfRange(10, 12))
    }

    @Test fun delaysAreLittleEndianNanoseconds() {
        assertArrayEquals(byteArrayOf(0, 0xB4.toByte(), 0xC4.toByte(), 0x04, 0, 0, 0, 0), MediaCodecOpus.nanos(80_000_000))
        assertArrayEquals(ByteArray(8), MediaCodecOpus.nanos(0))
    }
}

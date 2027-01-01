package io.github.muserooms.muse.video

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class StreamParametersTest {
    private val sps = byteArrayOf(0x67, 1, 2)
    private val pps = byteArrayOf(0x68, 3)
    private val keyframe = byteArrayOf(0x65, 4)
    private val frame = byteArrayOf(0x41, 5)
    private val parameters = StreamParameters()

    private fun read(vararg nals: ByteArray) =
        parameters.read(nals.fold(byteArrayOf()) { unit, nal -> unit + byteArrayOf(0, 0, 0, 1) + nal }).let { it.keyframe to it.new }

    @Test fun theyAreKeptFromTheUnitThatBringsThem() {
        assertEquals(false to false, read(frame))
        assertNull(parameters.sps)
        assertEquals(true to true, read(sps, pps, keyframe))
        assertArrayEquals(sps, parameters.sps)
        assertArrayEquals(pps, parameters.pps)
        assertEquals(false to false, read(frame))
        assertArrayEquals(sps, parameters.sps)
    }

    @Test fun onlyOtherOnesAreNew() {
        read(sps, pps, keyframe)
        assertEquals(true to false, read(sps, pps, keyframe))
        val other = byteArrayOf(0x67, 9, 9)
        assertEquals(true to true, read(other, pps, keyframe))
        assertArrayEquals(other, parameters.sps)
        assertEquals(false to true, read(byteArrayOf(0x68, 7)))
    }

    @Test fun anotherSessionBeginsWithoutThem() {
        read(sps, pps, keyframe)
        parameters.forget()
        assertNull(parameters.sps)
        assertNull(parameters.pps)
        assertEquals(true to true, read(sps, pps, keyframe))
    }
}

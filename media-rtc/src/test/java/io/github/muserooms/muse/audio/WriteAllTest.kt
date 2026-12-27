package io.github.muserooms.muse.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.IOException

class WriteAllTest {
    private var clock = 0L
    private fun run(size: Int, answers: MutableList<Int>, waitMs: Long = 40L): Int =
        writeAll(size, { _, len -> minOf(len, answers.removeAt(0)) }, waitMs, { clock }, { clock += it })

    @Test fun aWholeWriteIsDoneAtOnce() {
        assertEquals(960, run(960, mutableListOf(960)))
    }

    @Test fun aFullTrackIsWaitedForBriefly() {
        assertEquals(960, run(960, mutableListOf(512, 0, 448)))
        assertEquals(10L, clock)
    }

    @Test fun aTrackThatStaysFullDropsTheRestInsteadOfFailing() {
        val answers = MutableList(20) { 0 }.also { it.add(0, 1536) }
        assertEquals(1536, run(3840, answers))
        assertEquals(40L, clock)
    }

    @Test fun aBrokenTrackStillFails() {
        assertThrows(IOException::class.java) { run(960, mutableListOf(-6)) }
    }
}

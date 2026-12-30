package io.github.muserooms.muse.video

import org.junit.Assert.*
import org.junit.Test

class KeyframeGateTest {
    private val gate = KeyframeGate()

    @Test fun framesAfterALostOneWaitForAKeyframe() {
        assertFalse(gate.admits(keyframe = false))
        assertTrue(gate.admits(keyframe = true))
        gate.offered(took = true)
        assertFalse(gate.waiting)
        assertTrue(gate.admits(keyframe = false))
        gate.offered(took = false)
        assertTrue(gate.waiting)
        assertFalse(gate.admits(keyframe = false))
        assertEquals(3L, gate.dropped)
        assertTrue(gate.admits(keyframe = true))
        gate.offered(took = true)
        assertTrue(gate.admits(keyframe = false))
        assertEquals(3L, gate.dropped)
    }

    @Test fun aKeyframeTheDecoderHasNoRoomForIsAskedForAgain() {
        assertTrue(gate.admits(keyframe = true))
        gate.offered(took = false)
        assertTrue(gate.waiting)
    }

    @Test fun aNewDecoderNeedsAKeyframe() {
        gate.offered(took = true)
        gate.reset()
        assertTrue(gate.waiting)
    }
}

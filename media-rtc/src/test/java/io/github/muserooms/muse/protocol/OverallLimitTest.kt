package io.github.muserooms.muse.protocol

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OverallLimitTest {
    @Test fun beforeTheLimitNever() {
        assertFalse(overallDue(299_999, 300_000, busy = false))
    }

    @Test fun atTheLimitWhenQuiet() {
        assertTrue(overallDue(300_000, 300_000, busy = false))
    }

    @Test fun waitsWhileMuseSpeaks() {
        assertFalse(overallDue(300_000, 300_000, busy = true))
        assertFalse(overallDue(300_000 + OVERALL_GRACE_MS - 1, 300_000, busy = true))
    }

    @Test fun endsMidReplyAfterTheGrace() {
        assertTrue(overallDue(300_000 + OVERALL_GRACE_MS, 300_000, busy = true))
    }
}

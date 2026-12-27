package io.github.muserooms.muse.wakeword

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith

/** Runs on a device: the bundled libmuse_wakeword.so must load and run under this package. */
@RunWith(AndroidJUnit4::class)
class WakeWordDeviceTest {
    @Test fun theBundledModelRunsAndSilenceDoesNotWake() {
        WakeWordDetector().use { detector ->
            val silence = ShortArray(480) // 20 ms at 24 kHz
            repeat(150) { assertFalse(detector.feed(silence, silence.size)) } // 3 s
            detector.reset()
            assertFalse(detector.feed(silence, silence.size))
        }
    }
}

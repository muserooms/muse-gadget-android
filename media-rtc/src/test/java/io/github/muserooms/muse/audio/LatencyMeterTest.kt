package io.github.muserooms.muse.audio

import io.github.muserooms.muse.protocol.VoiceCall
import org.junit.Assert.assertEquals
import org.junit.Test

class LatencyMeterTest {
    @Test fun usesTheFallbackUntilTheDeviceReportsAndKeepsTheLastGoodValue() {
        val meter = LatencyMeter(fallbackMs = 40L, everyMs = 0L)
        assertEquals(40L, meter.value { null })
        assertEquals(120L, meter.value { 120L })
        assertEquals(120L, meter.value { null })
        assertEquals(120L, meter.value { error("device gone") })
    }

    @Test fun clampsToTheDeviceLatencyCap() {
        val meter = LatencyMeter(fallbackMs = 0L, everyMs = 0L)
        assertEquals(VoiceCall.MAX_DEVICE_LATENCY_MS, meter.value { 99_999L })
        assertEquals(0L, meter.value { -5L })
    }

    @Test fun readsTheDeviceAtMostOncePerInterval() {
        val meter = LatencyMeter(fallbackMs = 0L, everyMs = 60_000L)
        var reads = 0
        repeat(5) { meter.value { reads++; 10L } }
        assertEquals(1, reads)
    }

    @Test fun framesConvertToMilliseconds() {
        assertEquals(100L, LatencyMeter.framesMs(4_800L, 2_400L, 24_000))
        assertEquals(50L, LatencyMeter.framesMs(4_800L, 2_400L, 48_000))
    }
}

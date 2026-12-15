package dev.mohamed.openiptv.playback

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class StreamRequestMeasurementTest {
    @Test fun separatesFirstByteLatencyFromTransferAndConsumerIdleTime() {
        val measurement = StreamRequestMeasurement(0, 1000)
        // Connection/open takes 200 ms; a first read takes another 100 ms.
        measurement.read(1000, 200_000_000, 300_000_000)
        // A consumer waits 2 seconds before asking for more bytes.
        measurement.read(2000, 2_300_000_000, 2_350_000_000)
        val sample = measurement.sample("request", "http://original", "http://redirect", 2_400_000_000, 200, "completed")
        assertEquals(300L, sample.ttfbMs)
        assertEquals(150_000L, sample.readDurationUs)
        assertEquals(2400L, sample.durationMs)
        assertEquals(3000L, sample.bytesRead)
        assertEquals(1000L, sample.observedAt)
    }

    @Test fun progressiveWindowsDoNotRepeatFirstByteOrBytes() {
        val measurement = StreamRequestMeasurement(0, 1000)
        assertFalse(measurement.windowDue(30_000_000_000))
        measurement.read(100, 0, 10_000_000)
        assertTrue(measurement.windowDue(30_000_000_000))
        val first = measurement.sample("request", "a", "b", 30_000_000_000, 200, "partial")
        measurement.read(200, 31_000_000_000, 31_010_000_000)
        val second = measurement.sample("request", "a", "b", 32_000_000_000, 200, "cancelled")
        assertEquals(10L, first.ttfbMs)
        assertEquals(100L, first.bytesRead)
        assertNull(second.ttfbMs)
        assertEquals(200L, second.bytesRead)
        assertEquals(31_000L, second.observedAt)
        assertEquals(2000L, second.durationMs)
        assertEquals(first.requestId, second.requestId)
    }

    @Test fun failureBeforeAnyBytesDoesNotInventLatencyOrSpeed() {
        val measurement = StreamRequestMeasurement(0, 1000)
        val sample = measurement.sample("request", "a", "", 20_000_000_000, 503, "error", "HTTP")
        assertNull(sample.ttfbMs)
        assertEquals(0L, sample.bytesRead)
        assertEquals(0L, sample.readDurationUs)
        assertEquals(20_000L, sample.durationMs)
    }
}

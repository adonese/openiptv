package dev.mohamed.openiptv.ui

import java.util.Locale
import java.util.TimeZone
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

class DeviceClockTest {
    private val defaultLocale = Locale.getDefault()
    private val defaultZone = TimeZone.getDefault()
    private val defaultClock = DeviceClock.uses24Hour
    private val elevenThirty = 1_793_921_400_000L // 2026-11-05 23:30 UTC

    @Before
    fun setUp() {
        Locale.setDefault(Locale.US)
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"))
    }

    @After
    fun tearDown() {
        Locale.setDefault(defaultLocale)
        TimeZone.setDefault(defaultZone)
        DeviceClock.uses24Hour = defaultClock
    }

    @Test
    fun programmeTimesFollowTheDevice12Or24HourChoice() {
        assertEquals("HH:mm", clockTimePattern(uses24Hour = true))
        assertEquals("h:mm a", clockTimePattern(uses24Hour = false))

        DeviceClock.uses24Hour = false
        assertEquals("11:30 PM", formatTime(elevenThirty))
        assertEquals("Thu, 5 Nov · 11:30 PM", formatDateTime(elevenThirty))

        DeviceClock.uses24Hour = true
        assertEquals("23:30", formatTime(elevenThirty))
    }
}

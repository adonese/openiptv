package dev.mohamed.openiptv.ui

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Test

class UiDateFormattingTest {
    @Test
    fun formatTimeMatchesExistingPattern() {
        val epochMillis = 1_704_067_200_000L

        assertEquals(
            SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(epochMillis)),
            formatTime(epochMillis),
        )
    }

    @Test
    fun formatDateTimeMatchesExistingPattern() {
        val epochMillis = 1_704_067_200_000L

        assertEquals(
            SimpleDateFormat("EEE, d MMM · HH:mm", Locale.getDefault()).format(Date(epochMillis)),
            formatDateTime(epochMillis),
        )
    }

    @Test
    fun formatDateTimeRefreshesWhenDefaultLocaleChanges() {
        val original = Locale.getDefault()
        val epochMillis = 1_704_067_200_000L
        try {
            Locale.setDefault(Locale.US)
            assertEquals(
                SimpleDateFormat("EEE, d MMM · HH:mm", Locale.US).format(Date(epochMillis)),
                formatDateTime(epochMillis),
            )

            Locale.setDefault(Locale.FRANCE)
            assertEquals(
                SimpleDateFormat("EEE, d MMM · HH:mm", Locale.FRANCE).format(Date(epochMillis)),
                formatDateTime(epochMillis),
            )
        } finally {
            Locale.setDefault(original)
        }
    }
}

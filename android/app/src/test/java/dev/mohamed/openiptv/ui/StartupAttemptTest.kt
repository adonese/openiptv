package dev.mohamed.openiptv.ui

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StartupAttemptTest {
    @Test
    fun failedInitializationCanBeRetriedWithoutExposingItsCause() = runBlocking {
        var attempts = 0
        suspend fun initialize(): String {
            attempts++
            if (attempts == 1) error("database path=/private/catalog.db token=secret")
            return "ready"
        }

        val first = runStartupAttempt { initialize() }
        val second = runStartupAttempt { initialize() }

        assertTrue(first is StartupAttempt.Failed)
        assertFalse((first as StartupAttempt.Failed).message.contains("catalog.db"))
        assertFalse(first.message.contains("secret"))
        assertEquals(StartupAttempt.Succeeded("ready"), second)
        assertEquals(2, attempts)
    }

    @Test
    fun initializedTestStateDefaultsToReadyStartupState() {
        assertEquals(StartupState.Ready, AppUiState(initialized = true).startup)
    }
}

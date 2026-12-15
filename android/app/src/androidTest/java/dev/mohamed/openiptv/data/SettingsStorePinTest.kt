package dev.mohamed.openiptv.data

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SettingsStorePinTest {
    private val store = SettingsStore(ApplicationProvider.getApplicationContext<Context>())

    @After
    fun tearDown() {
        store.clearParentalPin()
    }

    @Test
    fun parentalPinSetVerifyAndClearUseCommittedStorageState() {
        store.clearParentalPin()

        assertFalse(store.hasParentalPin())

        store.setParentalPin("1234")

        assertTrue(store.hasParentalPin())
        assertTrue(store.verifyParentalPin("1234"))
        assertFalse(store.verifyParentalPin("0000"))

        store.clearParentalPin()

        assertFalse(store.hasParentalPin())
        assertFalse(store.verifyParentalPin("1234"))
    }
}

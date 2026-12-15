package dev.mohamed.openiptv.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ProviderEditorFilePickerTest {
    @Test
    fun successfulFilePickerLaunchReturnsNoLocalError() {
        assertNull(launchM3uFilePicker {})
    }

    @Test
    fun failedFilePickerLaunchReturnsActionableLocalError() {
        val message = launchM3uFilePicker { error("No file picker") }

        assertEquals(m3uFilePickerUnavailableMessage(), message)
    }
}

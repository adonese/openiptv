package dev.mohamed.openiptv.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class RecordingActionsTest {
    @Test
    fun recordingActionRequestsPermissionBeforeRecording() {
        val events = mutableListOf<String>()

        runRecordingAction(
            onRecordIntent = { events += "permission" },
            record = { events += "record" },
        )

        assertEquals(listOf("permission", "record"), events)
    }
}

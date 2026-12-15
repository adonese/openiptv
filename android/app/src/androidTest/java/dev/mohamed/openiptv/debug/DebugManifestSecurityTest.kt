package dev.mohamed.openiptv.debug

import android.Manifest
import android.content.ComponentName
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class DebugManifestSecurityTest {
    @Test
    fun provisioningReceiverIsExportedOnlyBehindDumpPermission() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val receiver = context.packageManager.getReceiverInfo(
            ComponentName(context.packageName, DebugProvisionReceiver::class.java.name),
            0,
        )

        assertTrue(receiver.exported)
        assertEquals(Manifest.permission.DUMP, receiver.permission)
    }

    @Test
    fun accountReceiverIsExportedOnlyBehindDumpPermission() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val receiver = context.packageManager.getReceiverInfo(
            ComponentName(context.packageName, DebugAccountReceiver::class.java.name),
            0,
        )

        assertTrue(receiver.exported)
        assertEquals(Manifest.permission.DUMP, receiver.permission)
    }
}

package dev.mohamed.openiptv.data

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SettingsStorePreviewModeTest {
    @Test
    fun previewModeDefaultsPersistsAndFallsBackFromUnknownValues() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val preferences = context.getSharedPreferences(SETTINGS_NAME, Context.MODE_PRIVATE)
        val hadOriginal = preferences.contains(PREVIEW_MODE_KEY)
        val original = preferences.getString(PREVIEW_MODE_KEY, null)
        try {
            preferences.edit().remove(PREVIEW_MODE_KEY).commit()
            assertEquals(PreviewMode.WIFI_ONLY, SettingsStore(context).settings.value.previewMode)

            val store = SettingsStore(context)
            store.update { it.copy(previewMode = PreviewMode.ALWAYS) }
            assertEquals(PreviewMode.ALWAYS, SettingsStore(context).settings.value.previewMode)

            preferences.edit().putString(PREVIEW_MODE_KEY, "FUTURE_UNKNOWN_MODE").commit()
            assertEquals(PreviewMode.WIFI_ONLY, SettingsStore(context).settings.value.previewMode)
        } finally {
            val editor = preferences.edit()
            if (hadOriginal) editor.putString(PREVIEW_MODE_KEY, original) else editor.remove(PREVIEW_MODE_KEY)
            editor.commit()
        }
    }

    private companion object {
        const val SETTINGS_NAME = "app_settings"
        const val PREVIEW_MODE_KEY = "previewMode"
    }
}

package dev.mohamed.openiptv.data

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SettingsStoreSubtitleSizeTest {
    @Test
    fun subtitleSizeDefaultsPersistsAndFallsBackFromUnknownValues() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val preferences = context.getSharedPreferences("app_settings", Context.MODE_PRIVATE)
        val hadOriginal = preferences.contains(SUBTITLE_SIZE_KEY)
        val original = preferences.getString(SUBTITLE_SIZE_KEY, null)
        try {
            preferences.edit().remove(SUBTITLE_SIZE_KEY).commit()
            assertEquals(SubtitleSize.SYSTEM, SettingsStore(context).settings.value.subtitleSize)

            val store = SettingsStore(context)
            store.update { it.copy(subtitleSize = SubtitleSize.EXTRA_LARGE) }
            assertEquals(SubtitleSize.EXTRA_LARGE, SettingsStore(context).settings.value.subtitleSize)

            preferences.edit().putString(SUBTITLE_SIZE_KEY, "FUTURE_UNKNOWN_SIZE").commit()
            assertEquals(SubtitleSize.SYSTEM, SettingsStore(context).settings.value.subtitleSize)
        } finally {
            val editor = preferences.edit()
            if (hadOriginal) editor.putString(SUBTITLE_SIZE_KEY, original) else editor.remove(SUBTITLE_SIZE_KEY)
            editor.commit()
        }
    }

    @Test
    fun subtitleStyleDefaultsPersistsAndFallsBackFromUnknownValues() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val preferences = context.getSharedPreferences("app_settings", Context.MODE_PRIVATE)
        val hadOriginal = preferences.contains(SUBTITLE_STYLE_KEY)
        val original = preferences.getString(SUBTITLE_STYLE_KEY, null)
        try {
            preferences.edit().remove(SUBTITLE_STYLE_KEY).commit()
            assertEquals(SubtitleStyle.CLEAN, SettingsStore(context).settings.value.subtitleStyle)

            val store = SettingsStore(context)
            store.update { it.copy(subtitleStyle = SubtitleStyle.OUTLINE) }
            assertEquals(SubtitleStyle.OUTLINE, SettingsStore(context).settings.value.subtitleStyle)

            preferences.edit().putString(SUBTITLE_STYLE_KEY, "FUTURE_UNKNOWN_STYLE").commit()
            assertEquals(SubtitleStyle.CLEAN, SettingsStore(context).settings.value.subtitleStyle)
        } finally {
            val editor = preferences.edit()
            if (hadOriginal) editor.putString(SUBTITLE_STYLE_KEY, original) else editor.remove(SUBTITLE_STYLE_KEY)
            editor.commit()
        }
    }

    @Test
    fun onlineSubtitleLanguageDefaultsPersistsAndFallsBackFromUnknownValues() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val preferences = context.getSharedPreferences("app_settings", Context.MODE_PRIVATE)
        val hadOriginal = preferences.contains(SUBTITLE_LANGUAGE_KEY)
        val original = preferences.getString(SUBTITLE_LANGUAGE_KEY, null)
        try {
            preferences.edit().remove(SUBTITLE_LANGUAGE_KEY).commit()
            assertEquals(SubtitleLanguage.ENGLISH, SettingsStore(context).settings.value.subtitleLanguage)

            val store = SettingsStore(context)
            store.update { it.copy(subtitleLanguage = SubtitleLanguage.ARABIC) }
            assertEquals(SubtitleLanguage.ARABIC, SettingsStore(context).settings.value.subtitleLanguage)

            preferences.edit().putString(SUBTITLE_LANGUAGE_KEY, "FUTURE_UNKNOWN_LANGUAGE").commit()
            assertEquals(SubtitleLanguage.ENGLISH, SettingsStore(context).settings.value.subtitleLanguage)
        } finally {
            val editor = preferences.edit()
            if (hadOriginal) editor.putString(SUBTITLE_LANGUAGE_KEY, original) else editor.remove(SUBTITLE_LANGUAGE_KEY)
            editor.commit()
        }
    }

    private companion object {
        const val SUBTITLE_SIZE_KEY = "subtitleSize"
        const val SUBTITLE_STYLE_KEY = "subtitleStyle"
        const val SUBTITLE_LANGUAGE_KEY = "subtitleLanguage"
    }
}

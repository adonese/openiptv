package dev.mohamed.openiptv.subtitle

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import java.io.File
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class AutomaticSubtitlePersistenceTest {
    @get:Rule val temporary = TemporaryFolder()
    private val account = "account-a"
    private val seriesId = "series:1"
    private val episodeId = "episode:2"
    private val result = SubtitleSearchResult("result:2", 2L, "episode-2.srt", "en")
    private val identity = SubtitleMediaIdentity("Show", seasonNumber = 1, episodeNumber = 2, type = SubtitleMediaType.EPISODE)

    @Test fun languageOptInSurvivesStoreRecreationAndStaysScopedToAccountAndSeries() {
        val context = MemoryContext(temporary.root)
        val preferences = SubtitlePreferenceStore(context)
        val series = preferences.selectEmbedded(account, seriesId, SubtitleTrackDescriptor(language = "en"))
        SeriesOnlineSubtitleStore(context).remember(series, result)
        val restored = SeriesOnlineSubtitleStore(context)
        assertEquals(SeriesOnlineSubtitlePolicy(series.eventId, "en", false), restored.policy(account, seriesId))
        assertNull(restored.policy("account-b", seriesId))
        assertNull(restored.policy(account, "series:other"))
    }

    @Test fun aTranslatedSeriesChoiceIsRememberedAsOneAndOlderEntriesReadAsProviderFiles() {
        val context = MemoryContext(temporary.root)
        val preferences = SubtitlePreferenceStore(context)
        val series = preferences.selectEmbedded(account, seriesId, SubtitleTrackDescriptor(language = "ar"))
        val store = SeriesOnlineSubtitleStore(context)
        store.remember(series, result.copy(id = "translation:0123456789abcdef0123456789abcdef", language = "ar"))
        assertEquals(SeriesOnlineSubtitlePolicy(series.eventId, "ar", false, translated = true), SeriesOnlineSubtitleStore(context).policy(account, seriesId))
        store.remember(series, result.copy(language = "ar"))
        assertFalse(store.policy(account, seriesId)!!.translated)
        // Entries saved before the flag existed.
        context.getSharedPreferences("series_online_subtitle_preferences_v1", 0).edit()
            .putString(sha256Hex("$account\u0000$seriesId".toByteArray()), """{"eventId":"${series.eventId}","language":"ar","hearingImpaired":false}""")
            .commit()
        assertEquals(SeriesOnlineSubtitlePolicy(series.eventId, "ar", false), store.policy(account, seriesId))
    }

    @Test fun offAndNewEmbeddedChoicesInvalidatePersistedOptIn() {
        val context = MemoryContext(temporary.root)
        val preferences = SubtitlePreferenceStore(context)
        val store = SeriesOnlineSubtitleStore(context)
        store.remember(preferences.selectEmbedded(account, seriesId, SubtitleTrackDescriptor(language = "en")), result)
        preferences.selectOff(account, seriesId)
        assertNull(automaticEpisodeSubtitleRequest(episodeId, identity, null, preferences.preference(account, seriesId), store.policy(account, seriesId)))
        preferences.selectEmbedded(account, seriesId, SubtitleTrackDescriptor(language = "en"))
        assertNull(automaticEpisodeSubtitleRequest(episodeId, identity, null, preferences.preference(account, seriesId), store.policy(account, seriesId)))
    }

    @Test fun prefetchCacheSurvivesRecreationWithoutCreatingAnEpisodeSelection() {
        val context = MemoryContext(temporary.root)
        val cache = SubtitleCache(context)
        val artifact = cache.store(result, "1\n00:00:01,000 --> 00:00:02,000\nNext episode\n".toByteArray(), "next.srt")
        SubtitleSelectionStore(context, "prefetch-test").select(episodeId, artifact, namespace = account)
        val restored = SubtitleSelectionStore(context, "prefetch-test").selection(episodeId, account)
        assertEquals(artifact, cache.restore(requireNotNull(restored)))
        assertNull(SubtitleSelectionStore(context).selection(episodeId, account))
        assertNull(SubtitlePreferenceStore(context).preference(account, episodeId))
        assertNull(SubtitleSelectionStore(context, "prefetch-test").selection(episodeId, "account-b"))
    }

    @Test fun automaticActivationPersistsTheCorrectFileAndExactPreference() {
        val context = MemoryContext(temporary.root)
        val preferences = SubtitlePreferenceStore(context)
        val series = preferences.selectEmbedded(account, seriesId, SubtitleTrackDescriptor(language = "en"))
        val artifact = SubtitleCache(context).store(result, "1\n00:00:01,000 --> 00:00:02,000\nEpisode two\n".toByteArray(), "next.srt")
        val selected = preferences.selectAutomaticIfUnchanged(episodeId, series) {
            SubtitleSelectionStore(context).select(episodeId, artifact, namespace = account)
        }
        assertEquals(2L, selected?.fileId)
        val exact = SubtitlePreferenceStore(context).preference(account, episodeId)
        assertEquals(SubtitlePreferenceKind.OPEN_SUBTITLES, exact?.kind)
        assertEquals(2L, exact?.fileId)
        assertEquals("en", exact?.language)
        assertEquals(series, preferences.preference(account, seriesId))
    }

    @Test fun manualOffDuringDownloadCannotBeOverwrittenByActivation() {
        val context = MemoryContext(temporary.root)
        val preferences = SubtitlePreferenceStore(context)
        val series = preferences.selectEmbedded(account, seriesId, SubtitleTrackDescriptor(language = "en"))
        val off = preferences.selectOff(account, episodeId)
        assertNull(preferences.selectAutomaticIfUnchanged(episodeId, series) { error("Must not write a selection") })
        assertEquals(off, preferences.preference(account, episodeId))
    }

    @Test fun lazyDownloadDoesNotEnablePrefetchForFollowingEpisodesAfterRestart() {
        val context = MemoryContext(temporary.root)
        val preferences = SubtitlePreferenceStore(context)
        val series = preferences.selectEmbedded(account, seriesId, SubtitleTrackDescriptor(language = "en"))
        val lazy = requireNotNull(automaticEpisodeSubtitleRequest(
            episodeId, identity, null, series, null, allowEmbeddedFallback = true,
        ))
        val artifact = SubtitleCache(context).store(result, "1\n00:00:01,000 --> 00:00:02,000\nEpisode two\n".toByteArray(), "next.srt")
        preferences.selectAutomaticIfUnchanged(episodeId, lazy.seriesPreference) {
            SubtitleSelectionStore(context).select(episodeId, artifact, namespace = account)
        }
        val reopened = SubtitlePreferenceStore(context)
        val nextIdentity = identity.copy(episodeNumber = 3)
        val unchangedSeries = reopened.preference(account, seriesId)
        val onlinePolicy = SeriesOnlineSubtitleStore(context).policy(account, seriesId)
        assertNull(automaticEpisodeSubtitleRequest("episode:3", nextIdentity, null, unchangedSeries, onlinePolicy))
        assertTrue(requireNotNull(automaticEpisodeSubtitleRequest(
            "episode:3", nextIdentity, null, unchangedSeries, onlinePolicy, allowEmbeddedFallback = true,
        )).embeddedFallback)
        assertEquals(SubtitlePreferenceKind.OPEN_SUBTITLES, reopened.preference(account, episodeId)?.kind)
    }

    @Test fun remoteSeriesChangeDuringDownloadCannotBeOverwrittenByActivation() {
        val context = MemoryContext(temporary.root)
        val preferences = SubtitlePreferenceStore(context)
        val series = preferences.selectEmbedded(account, seriesId, SubtitleTrackDescriptor(language = "en"))
        val changed = series.copy(track = SubtitleTrackDescriptor(language = "fr"), changedAt = series.changedAt + 1, eventId = "remote")
        preferences.merge(changed)
        assertNull(preferences.selectAutomaticIfUnchanged(episodeId, series) { error("Must not write a selection") })
        assertNull(preferences.preference(account, episodeId))
    }

    private class MemoryContext(private val directory: File) : ContextWrapper(null) {
        private val stores = mutableMapOf<String, SharedPreferences>()
        override fun getApplicationContext(): Context = this
        override fun getFilesDir(): File = directory
        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences =
            stores.getOrPut(name) { MemoryPreferences() }
    }

    private class MemoryPreferences : SharedPreferences {
        private val values = mutableMapOf<String, Any?>()
        override fun getAll(): Map<String, *> = values.toMap()
        override fun contains(key: String): Boolean = values.containsKey(key)
        override fun getString(key: String, defValue: String?): String? = values[key] as? String ?: defValue
        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String, defValues: MutableSet<String>?): MutableSet<String>? =
            (values[key] as? Set<String>)?.toMutableSet() ?: defValues
        override fun getInt(key: String, defValue: Int): Int = values[key] as? Int ?: defValue
        override fun getLong(key: String, defValue: Long): Long = values[key] as? Long ?: defValue
        override fun getFloat(key: String, defValue: Float): Float = values[key] as? Float ?: defValue
        override fun getBoolean(key: String, defValue: Boolean): Boolean = values[key] as? Boolean ?: defValue
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener) = Unit
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener) = Unit
        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val updates = mutableMapOf<String, Any?>()
            private var clearAll = false
            override fun putString(key: String, value: String?) = apply { updates[key] = value }
            override fun putStringSet(key: String, values: MutableSet<String>?) = apply { updates[key] = values?.toSet() }
            override fun putInt(key: String, value: Int) = apply { updates[key] = value }
            override fun putLong(key: String, value: Long) = apply { updates[key] = value }
            override fun putFloat(key: String, value: Float) = apply { updates[key] = value }
            override fun putBoolean(key: String, value: Boolean) = apply { updates[key] = value }
            override fun remove(key: String) = apply { updates[key] = null }
            override fun clear() = apply { clearAll = true }
            override fun commit(): Boolean {
                if (clearAll) values.clear()
                updates.forEach { (key, value) -> if (value == null) values.remove(key) else values[key] = value }
                return true
            }
            override fun apply() { commit() }
        }
    }
}

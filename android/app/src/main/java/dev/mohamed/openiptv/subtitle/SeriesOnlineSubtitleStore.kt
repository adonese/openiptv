package dev.mohamed.openiptv.subtitle

import android.content.Context
import org.json.JSONObject

internal class SeriesOnlineSubtitleStore(context: Context) {
    private val preferences = context.applicationContext.getSharedPreferences(
        "series_online_subtitle_preferences_v1", Context.MODE_PRIVATE,
    )

    fun policy(namespace: String, seriesId: String): SeriesOnlineSubtitlePolicy? = runCatching {
        val raw = preferences.getString(key(namespace, seriesId), null) ?: return null
        val root = JSONObject(raw)
        SeriesOnlineSubtitlePolicy(
            preferenceEventId = root.getString("eventId"),
            language = root.getString("language"),
            hearingImpaired = root.getBoolean("hearingImpaired"),
            translated = root.optBoolean("translated", false),
        )
    }.getOrNull()

    fun remember(preference: SubtitlePreference, result: SubtitleSearchResult) = rememberPolicy(
        preference.namespace,
        preference.mediaId,
        SeriesOnlineSubtitlePolicy(
            preferenceEventId = preference.eventId,
            language = result.language,
            hearingImpaired = result.hearingImpaired,
            translated = result.isCatalogTranslation,
        ),
    )

    fun rememberPolicy(namespace: String, seriesId: String, policy: SeriesOnlineSubtitlePolicy) {
        val raw = JSONObject()
            .put("eventId", policy.preferenceEventId)
            .put("language", policy.language)
            .put("hearingImpaired", policy.hearingImpaired)
            .put("translated", policy.translated)
            .toString()
        check(preferences.edit().putString(key(namespace, seriesId), raw).commit()) {
            "Unable to remember automatic episode subtitles"
        }
    }

    private fun key(namespace: String, seriesId: String): String =
        sha256Hex("$namespace\u0000$seriesId".toByteArray(Charsets.UTF_8))
}

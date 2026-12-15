package dev.mohamed.openiptv.data

import android.content.Context
import java.security.MessageDigest

/**
 * Each series' Skip filler switch, per viewer: the key is a hash of the personalization namespace
 * (account or household profile) and the series media id, as the series subtitle choice is kept.
 * Off unless the viewer turned it on for that series.
 */
internal class SeriesFillerSkipStore(context: Context) {
    private val preferences = context.applicationContext.getSharedPreferences(
        "series_filler_skip_v1",
        Context.MODE_PRIVATE,
    )

    fun enabled(namespace: String, seriesId: String): Boolean {
        if (namespace.isBlank() || seriesId.isBlank()) return false
        return runCatching { preferences.getBoolean(key(namespace, seriesId), false) }.getOrDefault(false)
    }

    fun set(namespace: String, seriesId: String, enabled: Boolean) {
        require(namespace.isNotBlank() && seriesId.isNotBlank())
        val editor = preferences.edit()
        if (enabled) editor.putBoolean(key(namespace, seriesId), true) else editor.remove(key(namespace, seriesId))
        check(editor.commit()) { "Unable to save Skip filler" }
    }

    private fun key(namespace: String, seriesId: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest("$namespace\u0000$seriesId".toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }
        return "series:$digest"
    }
}

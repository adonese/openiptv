package dev.mohamed.openiptv.playback

import android.content.Context
import java.security.MessageDigest
import java.util.Locale
import org.json.JSONObject

internal const val DEFAULT_AUDIO_LANGUAGE = "en"

/** The small, stable part of an audio choice that Media3 can reuse on another episode. */
internal data class AudioTrackPreference(
    val trackId: String = "",
    val language: String = "",
    val label: String = "",
    val mimeType: String = "",
    val roleFlags: Int = 0,
    val channelCount: Int = -1,
    val ordinal: Int = -1,
) {
    fun normalized(): AudioTrackPreference = copy(
        trackId = trackId.trim().take(MAX_AUDIO_PREFERENCE_LENGTH),
        language = language
            .trim()
            .replace('_', '-')
            .lowercase(Locale.ROOT)
            .takeUnless { it in UNKNOWN_AUDIO_LANGUAGES }
            .orEmpty()
            .take(MAX_AUDIO_PREFERENCE_LENGTH),
        label = label.trim().take(MAX_AUDIO_PREFERENCE_LENGTH),
        mimeType = mimeType.trim().lowercase(Locale.ROOT).take(MAX_AUDIO_PREFERENCE_LENGTH),
        roleFlags = roleFlags.coerceAtLeast(0),
        channelCount = channelCount.coerceAtLeast(-1),
        ordinal = ordinal.coerceAtLeast(-1),
    )
}

/** Episodes share one series key; movies and live channels keep their own key. */
internal fun audioPreferenceMediaId(mediaId: String, parentSeriesMediaId: String?): String =
    parentSeriesMediaId?.takeIf(String::isNotBlank) ?: mediaId

/** Finds the same semantic track, with its list position as a fallback for unnamed streams. */
internal fun bestAudioTrackIndex(
    preference: AudioTrackPreference,
    candidates: List<AudioTrackPreference>,
): Int? {
    if (candidates.isEmpty()) return null
    val wanted = preference.normalized()
    val normalized = candidates.map(AudioTrackPreference::normalized)
    if (wanted.trackId.isNotBlank()) {
        normalized.indices.singleOrNull {
            normalized[it].trackId == wanted.trackId && languagesDoNotConflict(wanted, normalized[it])
        }?.let { return it }
    }
    val scores = normalized.map { candidate -> semanticAudioTrackScore(candidate, wanted) }
    val bestScore = scores.maxOrNull() ?: 0
    if (bestScore > 0) {
        val best = scores.indices.filter { scores[it] == bestScore }
        return best.singleOrNull()
            ?: best.firstOrNull { normalized[it].ordinal == wanted.ordinal }
            ?: best.first()
    }
    if (wanted.language.isNotBlank() || wanted.label.isNotBlank() || wanted.roleFlags != 0) return null
    return normalized.indexOfFirst { it.ordinal >= 0 && it.ordinal == wanted.ordinal }
        .takeIf { it >= 0 }
}

internal class AudioTrackPreferenceStore(context: Context) {
    private val preferences = context.applicationContext.getSharedPreferences(
        PREFERENCES_NAME,
        Context.MODE_PRIVATE,
    )

    fun preference(namespace: String, mediaId: String): AudioTrackPreference? {
        if (namespace.isBlank() || mediaId.isBlank()) return null
        val raw = preferences.getString(key(namespace, mediaId), null) ?: return null
        return runCatching {
            val value = JSONObject(raw)
            AudioTrackPreference(
                trackId = value.optString("trackId"),
                language = value.optString("language"),
                label = value.optString("label"),
                mimeType = value.optString("mimeType"),
                roleFlags = value.optInt("roleFlags"),
                channelCount = value.optInt("channelCount", -1),
                ordinal = value.optInt("ordinal", -1),
            ).normalized()
        }.getOrNull()
    }

    fun remember(namespace: String, mediaId: String, preference: AudioTrackPreference) {
        require(namespace.isNotBlank() && mediaId.isNotBlank())
        val value = preference.normalized()
        val raw = JSONObject()
            .put("trackId", value.trackId)
            .put("language", value.language)
            .put("label", value.label)
            .put("mimeType", value.mimeType)
            .put("roleFlags", value.roleFlags)
            .put("channelCount", value.channelCount)
            .put("ordinal", value.ordinal)
            .toString()
        check(preferences.edit().putString(key(namespace, mediaId), raw).commit()) {
            "Unable to save audio track preference"
        }
    }

    fun forget(namespace: String, mediaId: String) {
        if (namespace.isBlank() || mediaId.isBlank()) return
        check(preferences.edit().remove(key(namespace, mediaId)).commit()) {
            "Unable to clear audio track preference"
        }
    }

    private fun key(namespace: String, mediaId: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest("$namespace\u0000$mediaId".toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }
        return "preference:$digest"
    }

    private companion object {
        const val PREFERENCES_NAME = "audio_track_preferences_v1"
    }
}

private fun semanticAudioTrackScore(
    candidate: AudioTrackPreference,
    wanted: AudioTrackPreference,
): Int {
    if (!languagesDoNotConflict(wanted, candidate)) return 0
    var identityScore = 0
    if (wanted.language.isNotBlank()) {
        identityScore += when {
            candidate.language == wanted.language -> 64
            candidate.language.substringBefore('-') == wanted.language.substringBefore('-') -> 48
            else -> 0
        }
    }
    if (wanted.label.isNotBlank() && candidate.label.equals(wanted.label, ignoreCase = true)) identityScore += 32
    if (wanted.roleFlags != 0 && candidate.roleFlags == wanted.roleFlags) identityScore += 16
    if (identityScore == 0) return 0
    var score = identityScore
    if (wanted.channelCount > 0 && candidate.channelCount == wanted.channelCount) score += 8
    if (wanted.mimeType.isNotBlank() && candidate.mimeType == wanted.mimeType) score += 4
    return score
}

private fun languagesDoNotConflict(
    wanted: AudioTrackPreference,
    candidate: AudioTrackPreference,
): Boolean = wanted.language.isBlank() ||
    candidate.language.isBlank() ||
    candidate.language == wanted.language ||
    candidate.language.substringBefore('-') == wanted.language.substringBefore('-')

private const val MAX_AUDIO_PREFERENCE_LENGTH = 256
private val UNKNOWN_AUDIO_LANGUAGES = setOf("und", "zxx", "unknown")

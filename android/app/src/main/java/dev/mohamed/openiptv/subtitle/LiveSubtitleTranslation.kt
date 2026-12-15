package dev.mohamed.openiptv.subtitle

import android.content.Context
import dev.mohamed.openiptv.playback.CapturedSubtitleCue
import dev.mohamed.openiptv.playback.normalizedSubtitleCueText
import java.util.Locale
import org.json.JSONArray
import org.json.JSONObject

/** One embedded line and its translation, as the catalog stores it. */
data class TranslatedSubtitleCue(
    val startMs: Long,
    val endMs: Long,
    val sourceText: String,
    val text: String,
)

/** A batch of embedded-track lines to translate now. */
data class SubtitleCueTranslationRequest(
    val serverMediaId: String,
    val trackKey: String,
    val trackLanguage: String,
    val trackLabel: String,
    val targetLanguage: String,
    val cues: List<CapturedSubtitleCue>,
    val previous: List<String> = emptyList(),
    val title: String = "",
    val seasonNumber: Int? = null,
    val episodeNumber: Int? = null,
)

data class SubtitleCueTranslations(val label: String, val cues: List<TranslatedSubtitleCue>)

internal const val MAX_CUES_PER_TRANSLATION_REQUEST = 60
private const val MAX_TRACK_KEY_LENGTH = 200
private val unsafeTrackKeyCharacter = Regex("[^a-z0-9._:|-]+")

/** "<trackId>|<language>|<label>": the catalog's stable name for one embedded track of a copy. */
internal fun embeddedSubtitleTrackKey(trackId: String, language: String, label: String): String =
    listOf(trackId, language, label)
        .joinToString("|") { part ->
            part.trim().lowercase(Locale.ROOT).replace(unsafeTrackKeyCharacter, "-").trim('-')
        }
        .take(MAX_TRACK_KEY_LENGTH)
        .ifBlank { "track" }

/** The matching key of a line: its timing and normalized text. */
internal data class LiveCueKey(val startMs: Long, val endMs: Long, val text: String)

internal fun CapturedSubtitleCue.liveKey(): LiveCueKey = LiveCueKey(startMs, endMs, normalizedSubtitleCueText(text))

internal fun TranslatedSubtitleCue.liveKey(): LiveCueKey = LiveCueKey(startMs, endMs, normalizedSubtitleCueText(sourceText))

/**
 * When to send the lines that still need a translation: once [MAX_CUES_PER_TRANSLATION_REQUEST]
 * would be wasted waiting, a line is about to be shown, or the oldest has waited long enough.
 * Lines that have already left the screen are never sent. Returns the batch in start order, or
 * an empty list to wait.
 */
internal fun liveTranslationBatch(
    pending: List<CapturedSubtitleCue>,
    positionMs: Long,
    waitingSinceMs: Long?,
    nowMs: Long,
    flushCount: Int = 25,
    leadMs: Long = 15_000L,
    maxWaitMs: Long = 4_000L,
): List<CapturedSubtitleCue> {
    val useful = pending.filter { it.endMs >= positionMs }.sortedWith(compareBy({ it.startMs }, { it.endMs }))
    if (useful.isEmpty()) return emptyList()
    val due = useful.size >= flushCount ||
        useful.first().startMs - positionMs <= leadMs ||
        (waitingSinceMs != null && nowMs - waitingSinceMs >= maxWaitMs)
    return if (due) useful.take(MAX_CUES_PER_TRANSLATION_REQUEST) else emptyList()
}

/** Captured lines with their translation where it has arrived, and the source line where it has not. */
internal fun liveDisplayCues(
    captured: List<CapturedSubtitleCue>,
    translations: Map<LiveCueKey, String>,
): List<CapturedSubtitleCue> = captured.map { cue ->
    translations[cue.liveKey()]?.let { cue.copy(text = it) } ?: cue
}

/** A SubRip file of [cues], so the existing overlay renders live lines like a downloaded file. */
internal fun liveSubtitleSrt(cues: List<CapturedSubtitleCue>): String = buildString {
    cues.sortedWith(compareBy({ it.startMs }, { it.endMs }))
        .filter { it.endMs > it.startMs && it.text.isNotBlank() }
        .forEachIndexed { index, cue ->
            append(index + 1).append('\n')
            append(srtTime(cue.startMs)).append(" --> ").append(srtTime(cue.endMs)).append('\n')
            append(cue.text.trim()).append("\n\n")
        }
}

private fun srtTime(ms: Long): String {
    val value = ms.coerceAtLeast(0L)
    return "%02d:%02d:%02d,%03d".format(Locale.ROOT, value / 3_600_000, value / 60_000 % 60, value / 1000 % 60, value % 1000)
}

internal fun SubtitleCueTranslationRequest.toJson(): JSONObject = JSONObject()
    .put("media_id", serverMediaId)
    .put(
        "track",
        JSONObject().put("key", trackKey).put("language", trackLanguage)
            .apply { trackLabel.takeIf(String::isNotBlank)?.let { put("label", it.take(200)) } },
    )
    .put("target_language", targetLanguage)
    .apply {
        if (title.isNotBlank()) {
            put(
                "context",
                JSONObject().put("title", title.take(200)).apply {
                    seasonNumber?.let { put("season", it) }
                    episodeNumber?.let { put("episode", it) }
                },
            )
        }
        previous.takeLast(5).filter(String::isNotBlank).takeIf(List<String>::isNotEmpty)?.let { lines ->
            put("previous", JSONArray().apply { lines.forEach { put(it.take(1000)) } })
        }
    }
    .put(
        "cues",
        JSONArray().apply {
            cues.take(MAX_CUES_PER_TRANSLATION_REQUEST).forEach { cue ->
                put(
                    JSONObject().put("start_ms", cue.startMs).put("end_ms", cue.endMs)
                        .put("text", normalizedSubtitleCueText(cue.text).take(1000)),
                )
            }
        },
    )

/** Parses `{"label": …, "cues": [{start_ms, end_ms, source_text, text}]}`, skipping malformed lines. */
internal fun parseSubtitleCueTranslations(body: String): SubtitleCueTranslations {
    val root = JSONObject(body)
    val items = root.optJSONArray("cues") ?: JSONArray()
    val cues = buildList {
        repeat(minOf(items.length(), 6_000)) { index ->
            val item = items.optJSONObject(index) ?: return@repeat
            val start = item.optLong("start_ms", -1L)
            val end = item.optLong("end_ms", -1L)
            val text = item.optString("text").trim()
            if (start < 0L || end < start || text.isEmpty()) return@repeat
            add(TranslatedSubtitleCue(start, end, item.optString("source_text"), text.take(4_000)))
        }
    }
    return SubtitleCueTranslations(label = root.optString("label").take(256), cues = cues)
}

/** Translate an embedded track of this title (or its series) from [sourceLanguage] into [targetLanguage]. */
internal data class LiveTranslationMarker(val sourceLanguage: String, val targetLanguage: String)

/**
 * Device-local memory that the viewer asked for a built-in track to be translated, per title and
 * per series, so the next episode in the same language translates on its own.
 */
internal class LiveTranslationMarkerStore(context: Context) {
    private val preferences = context.applicationContext.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE)

    fun marker(namespace: String, mediaId: String): LiveTranslationMarker? {
        val raw = preferences.getString(key(namespace, mediaId), null) ?: return null
        return runCatching {
            val root = JSONObject(raw)
            LiveTranslationMarker(root.getString("source"), root.getString("target"))
                .takeIf { it.sourceLanguage.isNotBlank() && it.targetLanguage.isNotBlank() }
        }.getOrNull()
    }

    fun remember(namespace: String, mediaId: String, marker: LiveTranslationMarker) {
        preferences.edit().putString(
            key(namespace, mediaId),
            JSONObject().put("source", marker.sourceLanguage).put("target", marker.targetLanguage).toString(),
        ).apply()
    }

    fun clear(namespace: String, mediaId: String) {
        preferences.edit().remove(key(namespace, mediaId)).apply()
    }

    private fun key(namespace: String, mediaId: String): String =
        "live:" + sha256Hex("$namespace\u0000$mediaId".toByteArray(Charsets.UTF_8))

    private companion object {
        const val PREFERENCES_NAME = "subtitle_live_translation_v1"
    }
}

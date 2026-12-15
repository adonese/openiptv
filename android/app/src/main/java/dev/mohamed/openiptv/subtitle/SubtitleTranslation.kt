package dev.mohamed.openiptv.subtitle

import dev.mohamed.openiptv.account.AccountCatalogHttpException
import dev.mohamed.openiptv.ui.subtitleLanguageName
import java.io.IOException
import java.util.Locale
import org.json.JSONObject

enum class SubtitleTranslationStatus { RUNNING, COMPLETE, FAILED }

/** A catalog translation of one subtitle file into another language, as the catalog reports it. */
data class SubtitleTranslation(
    val id: String,
    val status: SubtitleTranslationStatus,
    val sourceLanguage: String,
    val targetLanguage: String,
    val cueCount: Int = 0,
    val translatedBatches: Int = 0,
    val totalBatches: Int = 0,
    val label: String = "",
    val error: String = "",
    /** The OpenSubtitles file it was made from, when the catalog says; 0 when unknown. */
    val sourceFileId: Long = 0L,
)

/** What the catalog needs to translate the subtitle playing on one movie or episode. */
data class SubtitleTranslationRequest(
    val serverMediaId: String,
    val targetLanguage: String,
    val sourceLanguage: String,
    val sourceSubtitleId: String,
    val sourceFileId: Long,
    val sourceLabel: String,
    /** The original SRT text, before any viewer timing offset. */
    val content: String,
    val title: String = "",
    val seasonNumber: Int? = null,
    val episodeNumber: Int? = null,
)

/** The catalog calls behind translation; the media id names the playing title on this device. */
internal interface SubtitleTranslationService {
    suspend fun start(mediaId: String, namespace: String, request: SubtitleTranslationRequest): SubtitleTranslation
    suspend fun status(mediaId: String, namespace: String, id: String): SubtitleTranslation
    suspend fun content(mediaId: String, namespace: String, id: String): String
    suspend fun saved(mediaId: String, namespace: String, targetLanguage: String): List<SubtitleTranslation>

    /** Translates a batch of built-in track lines now; the catalog saves each line. */
    suspend fun translateCues(
        mediaId: String,
        namespace: String,
        request: SubtitleCueTranslationRequest,
    ): SubtitleCueTranslations = throw SubtitleTranslationException(
        SubtitleTranslationErrorCode.UNAVAILABLE,
        "Subtitle translation is unavailable right now. Try again later.",
    )

    /** Every saved translated line of one built-in track. */
    suspend fun savedCues(
        mediaId: String,
        namespace: String,
        trackKey: String,
        targetLanguage: String,
    ): SubtitleCueTranslations = SubtitleCueTranslations("", emptyList())
}

enum class SubtitleTranslationErrorCode { UNAVAILABLE, LIMIT, TOO_LARGE, UNSUPPORTED, FAILED, TIMEOUT, NETWORK }

class SubtitleTranslationException(
    val code: SubtitleTranslationErrorCode,
    override val message: String,
) : RuntimeException(message)

internal const val SUBTITLE_TRANSLATION_RESULT_PREFIX = "translation:"
private val translationIdPattern = Regex("[0-9a-f]{32}")

/** The catalog translation id a subtitle result or preference names, or null for a provider file. */
internal fun subtitleTranslationId(resultId: String): String? = resultId
    .takeIf { it.startsWith(SUBTITLE_TRANSLATION_RESULT_PREFIX) }
    ?.removePrefix(SUBTITLE_TRANSLATION_RESULT_PREFIX)
    ?.takeIf(translationIdPattern::matches)

internal fun isValidSubtitleTranslationId(id: String): Boolean = translationIdPattern.matches(id)

/** A catalog translation rather than a provider file (which may itself be machine-translated). */
internal val SubtitleSearchResult.isCatalogTranslation: Boolean get() = subtitleTranslationId(id) != null

/** "ar · Translated from English": the language code first, as every saved subtitle label starts. */
internal fun subtitleTranslationLabel(targetLanguage: String, sourceLanguage: String): String {
    val source = subtitleLanguageName(sourceLanguage).ifBlank { "another language" }
    return "${targetLanguage.trim().lowercase(Locale.ROOT)} · Translated from $source"
}

/** A saved translation as a subtitle result, so the player can offer and apply it like any file. */
internal fun SubtitleTranslation.toSearchResult(sourceFileId: Long): SubtitleSearchResult = SubtitleSearchResult(
    id = SUBTITLE_TRANSLATION_RESULT_PREFIX + id,
    fileId = sourceFileId,
    fileName = "translation-$id.srt",
    language = targetLanguage,
    releaseName = subtitleTranslationLabel(targetLanguage, sourceLanguage).substringAfter(" · "),
    aiTranslated = true,
)

internal fun SubtitleTranslationRequest.toJson(): JSONObject = JSONObject()
    .put("media_id", serverMediaId)
    .put("target_language", targetLanguage)
    .put(
        "source",
        JSONObject()
            .put("language", sourceLanguage)
            .apply {
                sourceSubtitleId.takeIf(String::isNotBlank)?.let { put("subtitle_id", it) }
                sourceFileId.takeIf { it > 0L }?.let { put("file_id", it) }
                sourceLabel.takeIf(String::isNotBlank)?.let { put("label", it.take(256)) }
            }
            .put("format", "srt")
            .put("content", content),
    )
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
    }

/** Parses one `translation` object, failing closed on an id or status outside the contract. */
internal fun parseSubtitleTranslation(root: JSONObject): SubtitleTranslation {
    val id = root.optString("id")
    if (!isValidSubtitleTranslationId(id)) throw IllegalStateException("Subtitle translation has an invalid id")
    val status = when (root.optString("status").lowercase(Locale.ROOT)) {
        "running" -> SubtitleTranslationStatus.RUNNING
        "complete" -> SubtitleTranslationStatus.COMPLETE
        "failed" -> SubtitleTranslationStatus.FAILED
        else -> throw IllegalStateException("Subtitle translation has an unknown status")
    }
    val total = root.optInt("total_batches").coerceAtLeast(0)
    return SubtitleTranslation(
        id = id,
        status = status,
        sourceLanguage = root.optString("source_language").take(32),
        targetLanguage = root.optString("target_language").take(32),
        cueCount = root.optInt("cue_count").coerceAtLeast(0),
        translatedBatches = root.optInt("translated_batches").coerceIn(0, total.coerceAtLeast(0)),
        totalBatches = total,
        label = root.optString("label").take(256),
        error = root.optString("error").take(200),
        sourceFileId = (
            root.optLong("source_file_id").takeIf { it > 0L }
                ?: root.optJSONObject("source")?.optLong("file_id")
            )?.coerceAtLeast(0L) ?: 0L,
    )
}

/** The `{"translation": {...}}` envelope of the start and status responses. */
internal fun parseSubtitleTranslationResponse(body: String): SubtitleTranslation =
    parseSubtitleTranslation(
        JSONObject(body).optJSONObject("translation")
            ?: throw IllegalStateException("Subtitle translation response omitted translation"),
    )

internal fun parseSubtitleTranslationList(body: String): List<SubtitleTranslation> {
    val items = JSONObject(body).optJSONArray("items") ?: return emptyList()
    return buildList {
        repeat(minOf(items.length(), 50)) { index ->
            items.optJSONObject(index)?.let { item -> runCatching { parseSubtitleTranslation(item) }.getOrNull()?.let(::add) }
        }
    }
}

/** Short words for the subtitle dialog; catalog and transport details never reach the viewer. */
internal fun subtitleTranslationErrorMessage(error: Throwable): String = when (error) {
    is SubtitleTranslationException -> error.message
    is AccountCatalogHttpException -> when (error.statusCode) {
        429 -> "You've translated a lot today. Try again later."
        413 -> "This subtitle is too long to translate."
        400, 422 -> "This subtitle can't be translated."
        404 -> "Subtitle translation isn't available on this server yet."
        503 -> "Subtitle translation is unavailable right now. Try again later."
        else -> "Translation didn't work. Try again."
    }
    is IOException -> "Couldn't reach the server. Check the connection and try again."
    else -> "Translation didn't work. Try again."
}

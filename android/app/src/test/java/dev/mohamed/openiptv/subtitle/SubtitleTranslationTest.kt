package dev.mohamed.openiptv.subtitle

import dev.mohamed.openiptv.account.AccountCatalogHttpException
import java.io.File
import java.io.IOException
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class SubtitleTranslationTest {
    private val id = "0123456789abcdef0123456789abcdef"

    @Test
    fun parsesTheTranslationEnvelopeAndBoundsProgress() {
        val translation = parseSubtitleTranslationResponse(
            """
            {"translation": {"id": "$id", "status": "running", "source_language": "en",
              "target_language": "ar", "cue_count": 846, "translated_batches": 40, "total_batches": 15,
              "label": "Arabic · translated from English", "created_at": "2026-11-08T12:00:00Z"}}
            """.trimIndent(),
        )

        assertEquals(id, translation.id)
        assertEquals(SubtitleTranslationStatus.RUNNING, translation.status)
        assertEquals("en", translation.sourceLanguage)
        assertEquals("ar", translation.targetLanguage)
        assertEquals(846, translation.cueCount)
        assertEquals(15, translation.translatedBatches)
        assertEquals(15, translation.totalBatches)
        assertEquals(0L, translation.sourceFileId)
    }

    @Test
    fun parsesCompleteAndFailedStatusesAndAnOptionalSourceFile() {
        val complete = parseSubtitleTranslation(
            JSONObject("""{"id": "$id", "status": "complete", "source_language": "en", "target_language": "ar", "source_file_id": 2714667}"""),
        )
        val failed = parseSubtitleTranslation(
            JSONObject("""{"id": "$id", "status": "FAILED", "error": "The model refused this batch"}"""),
        )

        assertEquals(SubtitleTranslationStatus.COMPLETE, complete.status)
        assertEquals(2714667L, complete.sourceFileId)
        assertEquals(SubtitleTranslationStatus.FAILED, failed.status)
        assertEquals("The model refused this batch", failed.error)
    }

    @Test
    fun rejectsAnIdOrStatusOutsideTheContract() {
        assertThrows(IllegalStateException::class.java) {
            parseSubtitleTranslation(JSONObject("""{"id": "../../etc", "status": "complete"}"""))
        }
        assertThrows(IllegalStateException::class.java) {
            parseSubtitleTranslation(JSONObject("""{"id": "$id", "status": "queued"}"""))
        }
        assertThrows(IllegalStateException::class.java) { parseSubtitleTranslationResponse("""{"items": []}""") }
    }

    @Test
    fun listKeepsValidItemsOnly() {
        val items = parseSubtitleTranslationList(
            """{"items": [{"id": "$id", "status": "complete", "target_language": "ar"}, {"id": "bad", "status": "complete"}]}""",
        )

        assertEquals(listOf(id), items.map(SubtitleTranslation::id))
    }

    @Test
    fun requestCarriesTheOriginalSourceAndEpisodeContext() {
        val json = SubtitleTranslationRequest(
            serverMediaId = "1:episode:89846",
            targetLanguage = "ar",
            sourceLanguage = "en",
            sourceSubtitleId = "2640373:2714667",
            sourceFileId = 2714667L,
            sourceLabel = "en · Ozark.S01E03.WEBRip.x264-RARBG",
            content = "1\n00:00:01,000 --> 00:00:02,000\nHello\n",
            title = "Ozark",
            seasonNumber = 1,
            episodeNumber = 3,
        ).toJson()

        assertEquals("1:episode:89846", json.getString("media_id"))
        assertEquals("ar", json.getString("target_language"))
        val source = json.getJSONObject("source")
        assertEquals("en", source.getString("language"))
        assertEquals("2640373:2714667", source.getString("subtitle_id"))
        assertEquals(2714667L, source.getLong("file_id"))
        assertEquals("srt", source.getString("format"))
        assertTrue(source.getString("content").contains("Hello"))
        val context = json.getJSONObject("context")
        assertEquals("Ozark", context.getString("title"))
        assertEquals(1, context.getInt("season"))
        assertEquals(3, context.getInt("episode"))
    }

    @Test
    fun movieRequestOmitsEpisodeNumbersAndBlankOptionalFields() {
        val json = SubtitleTranslationRequest(
            serverMediaId = "1:movie:7", targetLanguage = "ar", sourceLanguage = "en",
            sourceSubtitleId = "", sourceFileId = 0L, sourceLabel = "", content = "x", title = "Film",
        ).toJson()

        val source = json.getJSONObject("source")
        assertFalse(source.has("subtitle_id"))
        assertFalse(source.has("file_id"))
        assertFalse(source.has("label"))
        assertFalse(json.getJSONObject("context").has("season"))
    }

    @Test
    fun translationIdsComeOnlyFromTheTranslationPrefix() {
        assertEquals(id, subtitleTranslationId("translation:$id"))
        assertNull(subtitleTranslationId("2640373:2714667"))
        assertNull(subtitleTranslationId("translation:not-hex"))
        assertNull(subtitleTranslationId(id))
    }

    @Test
    fun labelStartsWithTheTargetCodeLikeEverySavedSubtitle() {
        assertEquals("ar · Translated from English", subtitleTranslationLabel("AR", "en"))
        val result = SubtitleTranslation(id, SubtitleTranslationStatus.COMPLETE, "en", "ar").toSearchResult(42L)
        assertEquals("translation:$id", result.id)
        assertEquals(42L, result.fileId)
        assertEquals("ar · Translated from English", result.displayLabel)
        assertTrue(result.aiTranslated)
    }

    @Test
    fun aTranslationAndItsSourceFileNeverReuseEachOthersFile() {
        val namespace = "acct-aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
        val sourceSelection = SubtitleSelection(
            mediaId = "1:episode:89846", resultId = "2640373:2714667", fileId = 2714667L, language = "en",
            label = "en · Ozark", format = SubtitleFormat.SRT, localFile = File("opensubtitles-2714667.srt"), delayMs = 0L,
        )
        val translatedSelection = sourceSelection.copy(
            resultId = "translation:$id", language = "ar", localFile = File("translation-$id.srt"),
        )
        fun preference(resultId: String) = SubtitlePreference(
            namespace = namespace, mediaId = sourceSelection.mediaId, kind = SubtitlePreferenceKind.OPEN_SUBTITLES,
            resultId = resultId, fileId = 2714667L, language = "ar", format = SubtitleFormat.SRT,
            changedAt = 1L, eventId = "event",
        )

        assertFalse(sourceSelection.canReuseFileFor(preference("translation:$id")))
        assertFalse(translatedSelection.canReuseFileFor(preference("2640373:2714667")))
        assertTrue(translatedSelection.canReuseFileFor(preference("translation:$id")))
        assertTrue(sourceSelection.canReuseFileFor(preference("2640373:2714667")))
        // A translation preference is a normal synced external-file choice.
        assertTrue(preference("translation:$id").isAccountSyncable())
    }

    @Test
    fun errorsBecomeShortViewerText() {
        assertEquals(
            "You've translated a lot today. Try again later.",
            subtitleTranslationErrorMessage(AccountCatalogHttpException(429, retryable = true)),
        )
        assertEquals(
            "Subtitle translation is unavailable right now. Try again later.",
            subtitleTranslationErrorMessage(AccountCatalogHttpException(503, retryable = true)),
        )
        assertEquals(
            "This subtitle is too long to translate.",
            subtitleTranslationErrorMessage(AccountCatalogHttpException(413, retryable = false)),
        )
        assertEquals(
            "Couldn't reach the server. Check the connection and try again.",
            subtitleTranslationErrorMessage(IOException("reset")),
        )
        assertEquals(
            "Translation is taking too long.",
            subtitleTranslationErrorMessage(
                SubtitleTranslationException(SubtitleTranslationErrorCode.TIMEOUT, "Translation is taking too long."),
            ),
        )
        assertEquals("Translation didn't work. Try again.", subtitleTranslationErrorMessage(IllegalStateException("x")))
    }
}

package dev.mohamed.openiptv.subtitle

import android.content.Context
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.mohamed.openiptv.network.HttpClient
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SubtitleTranslationRepositoryTest {
    private val context: Context
        get() = InstrumentationRegistry.getInstrumentation().targetContext

    private val namespace = "acct-aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
    private val translationId = UUID.randomUUID().toString().replace("-", "")

    private inner class FakeTranslations(
        private val statuses: List<SubtitleTranslationStatus>,
    ) : SubtitleTranslationService {
        var request: SubtitleTranslationRequest? = null
        var contentCalls = 0
        private var call = 0

        private fun translation(status: SubtitleTranslationStatus) = SubtitleTranslation(
            id = translationId, status = status, sourceLanguage = "en", targetLanguage = "ar",
            cueCount = 2, translatedBatches = call, totalBatches = statuses.size, error = "Batch refused".takeIf {
                status == SubtitleTranslationStatus.FAILED
            }.orEmpty(),
        )

        override suspend fun start(mediaId: String, namespace: String, request: SubtitleTranslationRequest): SubtitleTranslation {
            this.request = request
            return translation(statuses[call])
        }

        override suspend fun status(mediaId: String, namespace: String, id: String): SubtitleTranslation {
            assertEquals(translationId, id)
            call += 1
            return translation(statuses[call])
        }

        override suspend fun content(mediaId: String, namespace: String, id: String): String {
            contentCalls += 1
            return ARABIC_SRT
        }

        override suspend fun saved(mediaId: String, namespace: String, targetLanguage: String) = emptyList<SubtitleTranslation>()
    }

    private fun repository(cache: SubtitleCache, service: SubtitleTranslationService, preferences: SubtitlePreferenceStore) =
        SubtitleRepository(
            credentialStore = SubtitleCredentialStore(context),
            client = OpenSubtitlesClient(HttpClient(context)),
            cache = cache,
            selectionStore = SubtitleSelectionStore(context),
            preferenceStore = preferences,
            semanticRestoreDownload = { fail("A translation must never be restored from OpenSubtitles"); error("unreachable") },
            translationService = service,
            translationPollIntervalMs = 1L,
        )

    @Test
    fun translatesTheOriginalSourceAndKeepsItApartFromTheSourceFile() = runBlocking {
        val mediaId = "episode:${UUID.randomUUID()}"
        val cache = SubtitleCache(context)
        val source = cache.store(SOURCE_RESULT, ENGLISH_SRT.toByteArray(Charsets.UTF_8), "source.srt").copy(delayMs = 1_500L)
        val service = FakeTranslations(
            listOf(SubtitleTranslationStatus.RUNNING, SubtitleTranslationStatus.RUNNING, SubtitleTranslationStatus.COMPLETE),
        )
        val repository = repository(cache, service, SubtitlePreferenceStore(context))
        val progress = mutableListOf<Int>()

        val translated = repository.translate(
            mediaId, namespace, source, "ar",
            SubtitleMediaIdentity("Ozark", seasonNumber = 1, episodeNumber = 3, type = SubtitleMediaType.EPISODE),
        ) { progress += it.translatedBatches }

        // The selection's delay is not baked into the text the catalog translates.
        assertEquals(source.text, service.request?.content)
        assertEquals("en", service.request?.sourceLanguage)
        assertEquals(SOURCE_RESULT.fileId, service.request?.sourceFileId)
        assertEquals(3, service.request?.episodeNumber)
        assertEquals(listOf(0, 1, 2), progress)
        assertEquals("translation:$translationId", translated.resultId)
        assertEquals(SOURCE_RESULT.fileId, translated.fileId)
        assertEquals("ar", translated.language)
        assertEquals("ar · Translated from English", translated.label)
        assertNotEquals(source.localFile, translated.localFile)
        assertTrue(translated.text.contains("مرحبا"))
        // The source file id still finds the English file, never the translation.
        assertEquals(source.localFile, cache.downloaded(SOURCE_RESULT)?.localFile)

        val selection = repository.select(mediaId, translated, namespace)
        val preference = repository.preference(mediaId, namespace)
        assertEquals("translation:$translationId", preference?.resultId)
        assertTrue(preference?.isAccountSyncable() == true)
        assertEquals(selection.localFile, repository.selectedArtifact(mediaId, namespace)?.localFile)
        assertEquals(1, service.contentCalls)
        repository.clearSelection(mediaId, namespace)
    }

    @Test
    fun restoresASyncedTranslationFromTheCatalogOnAnotherDevice() = runBlocking {
        val mediaId = "episode:${UUID.randomUUID()}"
        val preferences = SubtitlePreferenceStore(context)
        val service = FakeTranslations(listOf(SubtitleTranslationStatus.COMPLETE))
        val repository = repository(SubtitleCache(context), service, preferences)
        preferences.merge(
            SubtitlePreference(
                namespace = namespace, mediaId = mediaId, kind = SubtitlePreferenceKind.OPEN_SUBTITLES,
                resultId = "translation:$translationId", fileId = SOURCE_RESULT.fileId, language = "ar",
                label = "ar · Translated from English", format = SubtitleFormat.SRT, delayMs = 250L,
                changedAt = System.currentTimeMillis(), eventId = "remote-${UUID.randomUUID()}",
            ),
        )

        val restored = repository.selectedArtifact(mediaId, namespace)

        assertNotNull(restored)
        assertEquals(1, service.contentCalls)
        assertEquals("translation:$translationId", restored?.resultId)
        assertEquals("ar", restored?.language)
        assertEquals(250L, restored?.delayMs)
        assertTrue(restored?.text.orEmpty().contains("مرحبا"))
        repository.clearSelection(mediaId, namespace)
    }

    @Test
    fun aFailedTranslationReportsTheCatalogsReason() = runBlocking {
        val cache = SubtitleCache(context)
        val source = cache.store(SOURCE_RESULT, ENGLISH_SRT.toByteArray(Charsets.UTF_8), "source.srt")
        val service = FakeTranslations(listOf(SubtitleTranslationStatus.RUNNING, SubtitleTranslationStatus.FAILED))
        val repository = repository(cache, service, SubtitlePreferenceStore(context))

        val error = runCatching {
            repository.translate("episode:${UUID.randomUUID()}", namespace, source, "ar", identity = null)
        }.exceptionOrNull()

        assertTrue(error is SubtitleTranslationException)
        assertEquals(SubtitleTranslationErrorCode.FAILED, (error as SubtitleTranslationException).code)
        assertEquals("Batch refused", error.message)
        assertEquals(0, service.contentCalls)
    }

    private companion object {
        val SOURCE_RESULT = SubtitleSearchResult(
            id = "2640373:2714667", fileId = 2_714_667L, fileName = "Ozark.S01E03.srt", language = "en",
            releaseName = "Ozark.S01E03.WEBRip.x264-RARBG",
        )
        const val ENGLISH_SRT = "1\n00:00:01,000 --> 00:00:02,000\nHello\n\n2\n00:00:03,000 --> 00:00:04,000\nGoodbye\n"
        const val ARABIC_SRT = "1\n00:00:01,000 --> 00:00:02,000\nمرحبا\n\n2\n00:00:03,000 --> 00:00:04,000\nوداعا\n"
    }
}

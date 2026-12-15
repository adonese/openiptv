package dev.mohamed.openiptv.subtitle

import android.content.Context
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.util.Collections
import java.util.Random
import java.util.UUID
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The next episode's subtitle, prepared while this one plays, through the real subtitle stores,
 * file cache, encrypted OpenSubtitles settings and OpenSubtitles client on Android. OpenSubtitles
 * and the catalog are fakes; nothing leaves the device.
 */
@RunWith(AndroidJUnit4::class)
class NextEpisodeSubtitlePreparationDeviceTest {
    private val context: Context
        get() = InstrumentationRegistry.getInstrumentation().targetContext

    private val run = UUID.randomUUID().toString().replace("-", "")
    private val namespace = "acct-" + (run + UUID.randomUUID().toString().replace("-", "")).take(48)
    private val seriesId = "1:series:ozark-$run"
    private val episode3 = "1:episode:ozark-3-$run"
    private val episode4 = "1:episode:ozark-4-$run"
    private val selectionStoreName = "next-episode-device-selection-$run"
    private val automaticStoreName = "next-episode-device-automatic-$run"
    private val translationId = run

    // Ozark S01E03 and S01E04 as the provider lists them: 59:22 and 59:34.
    private fun identity(episode: Int) = SubtitleMediaIdentity(
        "Ozark", seasonNumber = 1, episodeNumber = episode, type = SubtitleMediaType.EPISODE,
        imdbId = "tt5071412", runtimeMs = if (episode == 3) minutes(59, 22) else minutes(59, 34),
    )

    private val englishE3 = episodeSrt(seed = 3, cues = 844, lastEndMs = minutes(58, 8))
    private val englishE4 = episodeSrt(seed = 4, cues = 820, lastEndMs = minutes(58, 40))
    // The only Arabic file listed for S01E03 is S01E02's dialogue (it ends at 53:37).
    private val arabicFiledAsE3 = episodeSrt(seed = 2, cues = 790, lastEndMs = minutes(53, 37), text = "سطر")
    // S01E04's Arabic file follows the English lines, retimed by 0.8 s with some lines joined.
    private val arabicE4 = episodeSrt(seed = 4, cues = 820, lastEndMs = minutes(58, 40), shiftMs = 800L, mergeEvery = 5, text = "سطر")

    private val files = mapOf(
        301L to englishE3, 302L to arabicFiledAsE3,
        401L to englishE4, 402L to arabicE4,
    )
    private val httpRequests: MutableList<Request> = Collections.synchronizedList(mutableListOf())

    private val http = OkHttpClient.Builder().addInterceptor { chain ->
        val request = chain.request()
        httpRequests += request
        val url = request.url
        val body = when {
            url.host == "api.opensubtitles.com" && url.encodedPath == "/api/v1/subtitles" -> search(
                episode = url.queryParameter("episode_number")?.toInt() ?: 0,
                language = url.queryParameter("languages").orEmpty(),
            )
            url.host == "api.opensubtitles.com" && url.encodedPath == "/api/v1/download" -> {
                val fileId = JSONObject(Buffer().also { request.body!!.writeTo(it) }.readUtf8()).getLong("file_id")
                JSONObject().put("link", "https://dl.opensubtitles.com/download/$fileId/file.srt")
                    .put("file_name", "$fileId.srt").put("remaining", 95).toString()
            }
            url.host == "dl.opensubtitles.com" -> files.getValue(url.pathSegments[1].toLong())
            else -> error("Unexpected request to ${url.host}")
        }
        Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
            .body(body.toResponseBody()).build()
    }.build()

    private fun search(episode: Int, language: String): String {
        val files = when (episode to language) {
            3 to "en" -> listOf(Triple(301L, "en", "Ozark.S01E03.WEBRip.x264-RARBG"))
            3 to "ar" -> listOf(Triple(302L, "ar", "Ozark.S01E03.WEBRip"))
            4 to "en" -> listOf(Triple(401L, "en", "Ozark.S01E04.WEBRip.x264-RARBG"))
            4 to "ar" -> listOf(Triple(402L, "ar", "Ozark.S01E04.WEB-DL"))
            else -> emptyList()
        }
        return JSONObject().put(
            "data",
            JSONArray(
                files.map { (fileId, fileLanguage, release) ->
                    JSONObject().put("id", "sub-$fileId").put(
                        "attributes",
                        JSONObject()
                            .put("language", fileLanguage).put("release", release).put("download_count", 40_000)
                            .put(
                                "feature_details",
                                JSONObject().put("parent_title", "Ozark").put("season_number", 1)
                                    .put("episode_number", episode).put("feature_type", "Episode"),
                            )
                            .put("files", JSONArray().put(JSONObject().put("file_id", fileId).put("file_name", "$release.srt"))),
                    )
                },
            ),
        ).toString()
    }

    private inner class Catalog : SubtitleTranslationService {
        val started = mutableListOf<Pair<String, SubtitleTranslationRequest>>()
        var contentCalls = 0

        override suspend fun start(mediaId: String, namespace: String, request: SubtitleTranslationRequest): SubtitleTranslation {
            started += mediaId to request
            return SubtitleTranslation(translationId, SubtitleTranslationStatus.RUNNING, "en", "ar", cueCount = 844, totalBatches = 17)
        }

        override suspend fun status(mediaId: String, namespace: String, id: String) =
            SubtitleTranslation(id, SubtitleTranslationStatus.COMPLETE, "en", "ar", cueCount = 844, translatedBatches = 17, totalBatches = 17)

        override suspend fun content(mediaId: String, namespace: String, id: String): String {
            contentCalls += 1
            return episodeSrt(seed = 3, cues = 844, lastEndMs = minutes(58, 8), text = "مترجم")
        }

        override suspend fun saved(mediaId: String, namespace: String, targetLanguage: String) = emptyList<SubtitleTranslation>()
    }

    private fun repository(catalog: Catalog) = SubtitleRepository(
        credentialStore = SubtitleCredentialStore(context, namespaceProvider = { namespace }),
        client = OpenSubtitlesClient(http),
        cache = SubtitleCache(context),
        selectionStore = SubtitleSelectionStore(context, selectionStoreName),
        preferenceStore = SubtitlePreferenceStore(context),
        seriesOnlineStore = SeriesOnlineSubtitleStore(context),
        automaticSelections = SubtitleSelectionStore(context, automaticStoreName),
        translationService = catalog,
        translationPollIntervalMs = 1L,
    )

    @Test
    fun theNextEpisodeIsReadyBeforePlayAndOpensWithoutAnotherCall() = runBlocking {
        val catalog = Catalog()
        val repository = repository(catalog)
        try {
            repository.configure(apiKey = "device-test-key", namespace = namespace)
            // The viewer picked an Arabic file on S01E02; the series follows Arabic files from now on.
            val arabicE2 = SubtitleSearchResult(
                id = "sub-202:202", fileId = 202L, fileName = "Ozark.S01E02.srt", language = "ar",
                releaseName = "Ozark.S01E02.WEBRip", parentTitle = "Ozark", seasonNumber = 1, episodeNumber = 2,
                featureType = SubtitleMediaType.EPISODE,
            )
            repository.rememberSeriesOnlineSubtitle(seriesId, arabicE2, namespace)

            // S01E03: its "Arabic" file is S01E02's, so the verified English file is translated.
            val e3 = requireNotNull(repository.automaticEpisodeRequest(episode3, seriesId, identity(3), namespace))
            val e3Plan = (nextEpisodeSubtitleDecision(e3, listOf("EN - Ozark (US)"), "eng") as NextEpisodeSubtitleDecision.Prepare).plan
            assertTrue(e3Plan.acceptProviderFile)
            val e3Prepared = repository.prepareNextEpisodeSubtitle(e3, e3Plan) as PreparedEpisodeSubtitle.Ready
            assertTrue(e3Prepared.translated)
            val (translatedMedia, translationRequest) = catalog.started.single()
            assertEquals(episode3, translatedMedia)
            assertEquals(301L, translationRequest.sourceFileId)
            assertEquals("ar", translationRequest.targetLanguage)
            assertEquals(3, translationRequest.episodeNumber)
            assertTrue(translationRequest.content.startsWith(englishE3.lineSequence().take(3).joinToString("\n")))

            // S01E04: its Arabic file lines up with the English one and is kept; nothing is translated.
            val e4 = requireNotNull(repository.automaticEpisodeRequest(episode4, seriesId, identity(4), namespace))
            val e4Plan = (nextEpisodeSubtitleDecision(e4, listOf("EN - Ozark (US)"), null) as NextEpisodeSubtitleDecision.Prepare).plan
            val e4Prepared = repository.prepareNextEpisodeSubtitle(e4, e4Plan) as PreparedEpisodeSubtitle.Ready
            assertFalse(e4Prepared.translated)
            assertEquals(402L, e4Prepared.artifact.fileId)
            assertEquals(1, catalog.started.size)
            // Nothing is selected before the episode opens.
            assertEquals(null, repository.preference(episode3, namespace))

            // Later, after a restart: Continue watching opens S01E03 and its subtitle needs no call.
            val requestsBeforePlay = httpRequests.size
            val reopened = repository(catalog)
            val atPlay = requireNotNull(reopened.automaticEpisodeRequest(episode3, seriesId, identity(3), namespace))
            val artifact = requireNotNull(reopened.prepareAutomaticEpisodeSubtitle(atPlay))
            assertEquals("translation:$translationId", artifact.resultId)
            assertTrue(artifact.text.contains("مترجم"))
            assertNotNull(reopened.selectAutomaticEpisodeSubtitle(atPlay, artifact))
            assertEquals(requestsBeforePlay, httpRequests.size)
            assertEquals(1, catalog.contentCalls)

            // It is now that episode's own synced choice, restored as such next time.
            val chosen = requireNotNull(reopened.preference(episode3, namespace))
            assertEquals(SubtitlePreferenceKind.OPEN_SUBTITLES, chosen.kind)
            assertEquals("translation:$translationId", chosen.resultId)
            assertTrue(chosen.isAccountSyncable())
            assertEquals(artifact.resultId, reopened.selectedArtifact(episode3, namespace)?.resultId)

            // A changed series choice leaves S01E04's prepared file unused.
            reopened.selectOff(seriesId, namespace)
            assertEquals(null, reopened.automaticEpisodeRequest(episode4, seriesId, identity(4), namespace))
        } finally {
            runCatching { repository.clearConfiguration(namespace) }
            runCatching { repository.clearSelection(episode3, namespace) }
            for (name in listOf(selectionStoreName, automaticStoreName)) {
                context.getSharedPreferences(name, Context.MODE_PRIVATE).edit().clear().commit()
            }
        }
    }

    private companion object {
        fun minutes(minutes: Int, seconds: Int): Long = minutes * 60_000L + seconds * 1_000L

        /** Irregular dialogue lines from a minute in to [lastEndMs]; the same [seed] is the same episode. */
        fun episodeSrt(
            seed: Long,
            cues: Int,
            lastEndMs: Long,
            shiftMs: Long = 0L,
            mergeEvery: Int = 0,
            text: String = "Line",
        ): String {
            val random = Random(seed)
            val gaps = List(cues) { 1.0 + random.nextDouble() * 6.0 }
            val span = lastEndMs - 60_000L - 1_500L
            var at = 0.0
            val starts = gaps.map { gap -> at.also { at += gap } }.map { 60_000L + (it / at * span).toLong() }
            val lines = starts.indices.filterNot { mergeEvery > 0 && it % mergeEvery == mergeEvery - 1 }
            return lines.mapIndexed { number, index ->
                val start = starts[index] + shiftMs
                val end = if (index == starts.lastIndex) lastEndMs + shiftMs else start + 1_500L
                "${number + 1}\n${timestamp(start)} --> ${timestamp(end)}\n$text $index\n"
            }.joinToString("\n")
        }

        fun timestamp(ms: Long): String =
            "%02d:%02d:%02d,%03d".format(ms / 3_600_000L, ms / 60_000L % 60L, ms / 1_000L % 60L, ms % 1_000L)
    }
}

package dev.mohamed.openiptv.subtitle

import android.content.Context
import android.os.Handler
import android.os.Looper
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.mohamed.openiptv.network.HttpClient
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SubtitleRepositoryPersistenceTest {
    private val context: Context
        get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test
    fun subtitleCredentialsAreIsolatedAndRecoveredOnlyForTheirOwner() {
        val accountA = "acct-aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
        val accountB = "acct-bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"
        var namespace = accountA
        val credentials = SubtitleCredentialStore(context, namespaceProvider = { namespace })
        try {
            credentials.save(SubtitleCredentials("key-a", "user-a", "password-a"))
            namespace = accountB
            assertEquals(SubtitleCredentials(), credentials.load())
            credentials.save(SubtitleCredentials("key-b", "user-b", "password-b"))
            namespace = accountA
            assertEquals("user-a", credentials.load().username)
            credentials.clear()
            namespace = accountB
            assertEquals("user-b", credentials.load().username)
        } finally {
            credentials.clear(accountA)
            credentials.clear(accountB)
        }
    }

    @Test
    fun legacySelectionMigratesAndRestoresOnlyInTheFirstAccountNamespace() = runBlocking {
        val mediaId = "episode:${UUID.randomUUID()}"
        val accountA = "acct-aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
        val accountB = "acct-bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"
        val cache = SubtitleCache(context)
        val selections = SubtitleSelectionStore(context)
        val preferences = SubtitlePreferenceStore(context)
        val legacyResult = result(id = "legacy-a", fileId = 11_001L, language = "en")
        val legacyArtifact = cache.store(legacyResult, SRT_PAYLOAD, "legacy-a.srt")
        selections.select(mediaId, legacyArtifact)
        var unexpectedDownloads = 0
        val repository = repository(cache, selections, preferences) {
            unexpectedDownloads += 1
            error("A valid legacy cache entry must restore without a provider call")
        }

        val migrated = repository.preference(mediaId, accountA)
        val restored = repository.selectedArtifact(mediaId, accountA)

        assertEquals(SubtitlePreferenceKind.OPEN_SUBTITLES, migrated?.kind)
        assertEquals(legacyResult.id, migrated?.resultId)
        assertEquals(legacyResult.fileId, migrated?.fileId)
        assertEquals(accountA, migrated?.namespace)
        assertEquals(LEGACY_SUBTITLE_PREFERENCE_CHANGED_AT, migrated?.changedAt)
        assertNotNull(restored)
        assertEquals(legacyResult.fileId, restored?.fileId)
        assertEquals(0, unexpectedDownloads)
        assertNull(repository.preference(mediaId, accountB))
        assertNull(selections.selection(mediaId, accountB))
        assertNull(preferences.preference(accountB, mediaId))
    }

    @Test
    fun firstAccountsOffOrEmbeddedPreferenceStillClaimsLegacySelectionBeforeAccountB() {
        val accountA = "acct-dddddddddddddddddddddddddddddddddddddddddddddddd"
        val accountB = "acct-eeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeee"
        listOf(SubtitlePreferenceKind.OFF, SubtitlePreferenceKind.EMBEDDED).forEachIndexed { index, kind ->
            val mediaId = "episode:${kind.name.lowercase()}:${UUID.randomUUID()}"
            val cache = SubtitleCache(context)
            val selections = SubtitleSelectionStore(context)
            val preferences = SubtitlePreferenceStore(context)
            val artifact = cache.store(
                result("legacy-$index", 15_000L + index, "en"),
                SRT_PAYLOAD,
                "legacy-$index.srt",
            )
            selections.select(mediaId, artifact)
            when (kind) {
                SubtitlePreferenceKind.OFF -> preferences.selectOff(
                    accountA,
                    mediaId,
                    changedAt = 200L,
                    eventId = "remote-off",
                )
                SubtitlePreferenceKind.EMBEDDED -> preferences.selectEmbedded(
                    accountA,
                    mediaId,
                    SubtitleTrackDescriptor(trackId = "embedded-en", language = "en"),
                    changedAt = 200L,
                    eventId = "remote-embedded",
                )
                SubtitlePreferenceKind.OPEN_SUBTITLES -> error("Not part of this regression")
            }
            var adoptionCalls = 0
            val repository = SubtitleRepository(
                credentialStore = SubtitleCredentialStore(context),
                client = OpenSubtitlesClient(HttpClient(context)),
                cache = cache,
                selectionStore = selections,
                preferenceStore = preferences,
                adoptedPreferenceSink = { _, _ -> adoptionCalls += 1; true },
            )

            assertEquals(kind, repository.preference(mediaId, accountA)?.kind)
            assertNull(repository.preference(mediaId, accountB))
            assertNull(selections.selection(mediaId, accountB))
            assertEquals(0, adoptionCalls)
        }
    }

    @Test
    fun savedSubtitleIsUsableWhileLegacyAccountEnqueueIsBlocked() {
        val account = "acct-" + "f".repeat(48)
        val mediaId = "episode:held-adoption:${UUID.randomUUID()}"
        val cache = SubtitleCache(context)
        val selections = SubtitleSelectionStore(context)
        val preferences = SubtitlePreferenceStore(context)
        selections.select(mediaId, cache.store(result("held-adoption", 16_001L, "en"), SRT_PAYLOAD, "held.srt"))
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val queueOnMain = AtomicBoolean(false)
        val queueFinished = CountDownLatch(1)
        val staleChoiceAccepted = AtomicBoolean(true)
        val firstRead = CountDownLatch(1)
        val secondRead = CountDownLatch(1)
        val observed = AtomicReference<SubtitlePreference?>()
        val failure = AtomicReference<Throwable?>()
        val repository = SubtitleRepository(
            credentialStore = SubtitleCredentialStore(context),
            client = OpenSubtitlesClient(HttpClient(context)), cache = cache,
            selectionStore = selections, preferenceStore = preferences,
            adoptedPreferenceSink = { _, stillCurrent ->
                queueOnMain.set(Looper.myLooper() == Looper.getMainLooper())
                entered.countDown()
                check(release.await(10, TimeUnit.SECONDS))
                stillCurrent().also { accepted ->
                    staleChoiceAccepted.set(accepted)
                    queueFinished.countDown()
                }
            },
        )
        val main = Handler(Looper.getMainLooper())
        try {
            main.post {
                try { observed.set(repository.preference(mediaId, account)) }
                catch (error: Throwable) { failure.set(error) }
                finally { firstRead.countDown() }
            }
            assertTrue("Legacy adoption must reach the held account enqueue", entered.await(5, TimeUnit.SECONDS))
            assertTrue("Saved subtitle preference must return on Main while enqueue stays blocked",
                firstRead.await(1, TimeUnit.SECONDS))
            assertNull(failure.get())
            assertEquals(SubtitlePreferenceKind.OPEN_SUBTITLES, observed.get()?.kind)
            assertFalse("Outbox enqueue must run off Main", queueOnMain.get())
            main.post {
                try {
                    assertEquals(observed.get(), repository.preference(mediaId, account))
                    // A manual selection must not wait behind the adoption callback's monitor.
                    preferences.selectOff(account, mediaId, changedAt = 500L, eventId = "newer-off")
                    assertEquals(SubtitlePreferenceKind.OFF, repository.preference(mediaId, account)?.kind)
                } catch (error: Throwable) { failure.set(error) }
                finally { secondRead.countDown() }
            }
            assertTrue("A blocked enqueue must not retain the preference-store monitor",
                secondRead.await(1, TimeUnit.SECONDS))
            assertNull(failure.get())
        } finally {
            release.countDown()
            InstrumentationRegistry.getInstrumentation().runOnMainSync { }
        }
        assertTrue(queueFinished.await(5, TimeUnit.SECONDS))
        assertFalse("A newer choice must invalidate the delayed adoption before enqueue", staleChoiceAccepted.get())
        assertEquals("newer-off", preferences.preference(account, mediaId)?.eventId)
    }

    @Test
    fun failedLegacyEnqueueRemainsDurableAndRetriesAfterRepositoryRecreation() = runBlocking {
        val account = "acct-" + "f".repeat(48)
        val mediaId = "episode:retry-adoption:${UUID.randomUUID()}"
        val cache = SubtitleCache(context)
        val selections = SubtitleSelectionStore(context)
        val preferences = SubtitlePreferenceStore(context)
        selections.select(mediaId, cache.store(result("retry-adoption", 16_002L, "en"), SRT_PAYLOAD, "retry.srt"))
        val firstAttempt = CountDownLatch(1)
        val unavailable = SubtitleRepository(
            credentialStore = SubtitleCredentialStore(context), client = OpenSubtitlesClient(HttpClient(context)),
            cache = cache, selectionStore = selections, preferenceStore = preferences,
            adoptedPreferenceSink = { _, _ -> firstAttempt.countDown(); false },
        )
        val adopted = requireNotNull(unavailable.preference(mediaId, account))
        assertTrue(firstAttempt.await(5, TimeUnit.SECONDS))
        assertTrue("Unsuccessful enqueue must preserve its durable retry marker",
            preferences.hasPendingLegacyAdoption(account, mediaId))
        val reopenedStore = SubtitlePreferenceStore(context)
        val acceptedCalls = AtomicInteger()
        val reopened = SubtitleRepository(
            credentialStore = SubtitleCredentialStore(context), client = OpenSubtitlesClient(HttpClient(context)),
            cache = cache, selectionStore = SubtitleSelectionStore(context), preferenceStore = reopenedStore,
            adoptedPreferenceSink = { candidate, stillCurrent ->
                assertEquals(adopted, candidate)
                assertTrue(stillCurrent())
                acceptedCalls.incrementAndGet()
                true
            },
        )
        assertEquals(adopted, reopened.preference(mediaId, account))
        kotlinx.coroutines.withTimeout(5_000L) {
            while (reopenedStore.hasPendingLegacyAdoption(account, mediaId)) kotlinx.coroutines.delay(10L)
        }
        repeat(3) { assertEquals(adopted, reopened.preference(mediaId, account)) }
        assertEquals("Acknowledged adoption must not mint or replay events", 1, acceptedCalls.get())
    }

    @Test
    fun newerRemoteSelectionReplacesStaleCachedSelectionWithoutMintingAnEvent() = runBlocking {
        val mediaId = "movie:${UUID.randomUUID()}"
        val account = "acct-cccccccccccccccccccccccccccccccccccccccccccccccc"
        val cache = SubtitleCache(context)
        val selections = SubtitleSelectionStore(context)
        val preferences = SubtitlePreferenceStore(context)
        val resultA = result(id = "result-a", fileId = 22_001L, language = "en")
        val resultB = result(id = "result-b", fileId = 22_002L, language = "fr")
        val artifactA = cache.store(resultA, SRT_PAYLOAD, "result-a.srt")
        val artifactB = cache.store(resultB, SRT_PAYLOAD, "result-b.srt")
        selections.select(mediaId, artifactA, namespace = account)
        val remoteB = SubtitlePreference(
            namespace = account,
            mediaId = mediaId,
            kind = SubtitlePreferenceKind.OPEN_SUBTITLES,
            resultId = resultB.id,
            fileId = resultB.fileId,
            language = "fr",
            label = "Remote choice B",
            format = SubtitleFormat.SRT,
            delayMs = 4_500L,
            changedAt = 200L,
            eventId = "remote-b",
        )
        var downloadRequest: SubtitleSearchResult? = null
        var downloadCount = 0
        val repository = repository(cache, selections, preferences) { requested ->
            downloadRequest = requested
            downloadCount += 1
            artifactB
        }
        val migratedA = repository.preference(mediaId, account)
        assertEquals(LEGACY_SUBTITLE_PREFERENCE_CHANGED_AT, migratedA?.changedAt)
        assertEquals(resultA.fileId, migratedA?.fileId)
        assertEquals(remoteB, preferences.merge(remoteB))

        val restored = repository.selectedArtifact(mediaId, account)
        val localSelection = selections.selection(mediaId, account)

        assertEquals(1, downloadCount)
        assertEquals(resultB.fileId, downloadRequest?.fileId)
        assertEquals(resultB.id, restored?.resultId)
        assertEquals(resultB.fileId, restored?.fileId)
        assertEquals("fr", restored?.language)
        assertEquals("Remote choice B", restored?.label)
        assertEquals(4_500L, restored?.delayMs)
        assertEquals(resultB.id, localSelection?.resultId)
        assertEquals(resultB.fileId, localSelection?.fileId)
        assertEquals(4_500L, localSelection?.delayMs)
        assertEquals(remoteB, preferences.preference(account, mediaId))
    }

    private fun repository(
        cache: SubtitleCache,
        selections: SubtitleSelectionStore,
        preferences: SubtitlePreferenceStore,
        restoreDownload: suspend (SubtitleSearchResult) -> SubtitleDownloadArtifact,
    ): SubtitleRepository = SubtitleRepository(
        credentialStore = SubtitleCredentialStore(context),
        client = OpenSubtitlesClient(HttpClient(context)),
        cache = cache,
        selectionStore = selections,
        preferenceStore = preferences,
        semanticRestoreDownload = restoreDownload,
    )

    private fun result(id: String, fileId: Long, language: String) = SubtitleSearchResult(
        id = id,
        fileId = fileId,
        fileName = "$id.srt",
        language = language,
        releaseName = id,
    )

    private companion object {
        val SRT_PAYLOAD = """
            1
            00:00:01,000 --> 00:00:02,000
            Test subtitle
        """.trimIndent().toByteArray(Charsets.UTF_8)
    }
}

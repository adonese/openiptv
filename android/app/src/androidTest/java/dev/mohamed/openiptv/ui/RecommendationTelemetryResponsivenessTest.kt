package dev.mohamed.openiptv.ui

import android.os.Handler
import android.os.Looper
import androidx.lifecycle.ViewModelStore
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.mohamed.openiptv.OpenIptvApplication
import dev.mohamed.openiptv.account.LEGACY_PERSONALIZATION_NAMESPACE
import dev.mohamed.openiptv.data.IptvRepository
import dev.mohamed.openiptv.data.PersonalizationInteractionType
import dev.mohamed.openiptv.data.PersonalizationScope
import dev.mohamed.openiptv.data.pendingPersonalizationInteractions
import dev.mohamed.openiptv.domain.PlaybackSpec
import dev.mohamed.openiptv.domain.ProviderProfile
import dev.mohamed.openiptv.domain.ProviderSecrets
import dev.mohamed.openiptv.domain.ProviderType
import dev.mohamed.openiptv.domain.RecommendationPlaybackOrigin
import dev.mohamed.openiptv.playback.RecommendationPlaybackSignal
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class RecommendationTelemetryResponsivenessTest {
    @Test
    fun playerSignalsKeepMainResponsiveWhileAccountSyncHoldsTheLockAndPersistInOrder() =
        verifyHeldAccountLock(changeBoundary = false)

    @Test
    fun signalsQueuedBeforeAnAccountChangeAreDiscardedAfterTheLockWait() =
        verifyHeldAccountLock(changeBoundary = true)

    private fun verifyHeldAccountLock(changeBoundary: Boolean) = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext.applicationContext as OpenIptvApplication
        val repository = app.container.repository
        withContext(Dispatchers.IO) {
            app.container.accountSession.initialize()
            repository.initialize()
        }
        // This fixture belongs on a disposable guest emulator, not a provisioned account.
        assertEquals(LEGACY_PERSONALIZATION_NAMESPACE, repository.personalizationBoundary.value.namespace)
        val providerId = withContext(Dispatchers.IO) {
            repository.saveProvider(ProviderProfile(name = "Telemetry held-lock fixture",
                type = ProviderType.CATALOG_SERVER, enabled = false, serverUrl = "http://127.0.0.1:1"),
                ProviderSecrets(), syncImmediately = false).providerId
        }
        val store = ViewModelStore()
        val origin = RecommendationPlaybackOrigin(providerId = providerId,
            profileId = LEGACY_PERSONALIZATION_NAMESPACE, itemId = "held-lock-item",
            localMediaId = "$providerId:movie:held-lock", canonicalWorkId = "held-lock-work",
            playableMediaId = "910044:movie:held-lock", deliveryId = "held-lock-delivery")
        val spec = PlaybackSpec(mediaId = origin.localMediaId, title = "Held account lock",
            uri = "https://telemetry.invalid/movie.mp4", playbackAttempt = 17L,
            playbackAttemptStartedAt = System.currentTimeMillis(), recommendationOrigin = origin)
        val scope = PersonalizationScope(providerId, LEGACY_PERSONALIZATION_NAMESPACE)
        val held = CountDownLatch(1)
        val release = CountDownLatch(1)
        val callbackReturned = CountDownLatch(1)
        val nextMainMessage = CountDownLatch(1)
        val holderFailure = AtomicReference<Throwable?>()
        var holder: Thread? = null
        var viewModel: AppViewModel? = null
        var responsive = false
        try {
            instrumentation.runOnMainSync {
                viewModel = AppViewModel(app).also { store.put("telemetry-held-lock", it) }
            }
            val active = requireNotNull(viewModel)
            withTimeout(15_000L) { active.state.first { it.initialized } }
            instrumentation.waitForIdleSync()
            val boundary = repository.personalizationBoundary.value
            val initialUiEpoch = active.state.value.accountBoundaryEpoch
            val field = IptvRepository::class.java.getDeclaredField("personalizationAccountLock")
                .apply { isAccessible = true }
            val lock = requireNotNull(field.get(repository))
            holder = Thread({
                try {
                    synchronized(lock) {
                        held.countDown()
                        check(release.await(10, TimeUnit.SECONDS))
                        if (changeBoundary) repository.activateAccountPersonalization(
                            "acct-" + "b".repeat(48), boundary.epoch + 1L,
                            seedFromLegacyIfNew = false, recoverSchedules = false)
                    }
                } catch (error: Throwable) {
                    holderFailure.set(error)
                }
            }, "telemetry-account-lock-holder").apply { start() }
            assertTrue(held.await(2, TimeUnit.SECONDS))
            val main = Handler(Looper.getMainLooper())
            main.post {
                // These are the same public callbacks invoked by PlayerScreen. Channel.trySend
                // can resume its waiting consumer inline on this Main thread.
                active.recordRecommendationPlaybackSignal(spec,
                    RecommendationPlaybackSignal.QualifiedPlay(30_000L), boundary)
                active.recordRecommendationPlaybackSignal(spec,
                    RecommendationPlaybackSignal.Progress(50, 50_000L, 100_000L, 35_000L), boundary)
                callbackReturned.countDown()
                main.post { nextMainMessage.countDown() }
            }
            responsive = callbackReturned.await(2, TimeUnit.SECONDS) &&
                nextMainMessage.await(2, TimeUnit.SECONDS)
            release.countDown()
            holder.join(5_000L)
            holderFailure.get()?.let { throw AssertionError("Account-lock fixture failed", it) }
            assertTrue(callbackReturned.await(5, TimeUnit.SECONDS))
            if (changeBoundary) {
                val changedUiEpoch = withTimeout(5_000L) {
                    active.state.first { it.accountBoundaryEpoch > initialUiEpoch }.accountBoundaryEpoch
                }
                withContext(Dispatchers.IO) { repository.restoreLegacyPersonalization() }
                val current = repository.personalizationBoundary.value
                withTimeout(5_000L) { active.state.first { it.accountBoundaryEpoch > changedUiEpoch } }
                instrumentation.runOnMainSync {
                    active.recordRecommendationPlaybackSignal(spec.copy(playbackAttempt = 18L,
                        playbackAttemptStartedAt = spec.playbackAttemptStartedAt + 100_000L),
                        RecommendationPlaybackSignal.QualifiedPlay(30_000L), current)
                }
            }
            val events = withContext(Dispatchers.IO) {
                withTimeout(5_000L) {
                    var pending = repository.database.pendingPersonalizationInteractions(scope)
                    val expectedCount = if (changeBoundary) 1 else 2
                    while (pending.size < expectedCount) {
                        delay(25L)
                        pending = repository.database.pendingPersonalizationInteractions(scope)
                    }
                    pending.map { it.event }
                }
            }
            if (changeBoundary) {
                assertEquals("Only the new account-boundary signal may persist", 1, events.size)
                assertEquals(spec.playbackAttemptStartedAt + 130_000L, events.single().occurredAt)
            } else {
                assertEquals(listOf(PersonalizationInteractionType.QUALIFIED_PLAY,
                    PersonalizationInteractionType.PROGRESS), events.map { it.type })
            }
        } finally {
            release.countDown()
            holder?.join(5_000L)
            instrumentation.runOnMainSync { store.clear() }
            withContext(Dispatchers.IO) {
                if (repository.personalizationBoundary.value.namespace != LEGACY_PERSONALIZATION_NAMESPACE) {
                    repository.restoreLegacyPersonalization()
                }
                repository.deleteProvider(providerId)
            }
        }
        assertTrue("Player callbacks and the next Main message must finish while sync still holds the account lock", responsive)
    }
}

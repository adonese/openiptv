package dev.mohamed.openiptv.data

import java.io.File
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class AccountPullScheduleTest {
    private var now = 1_000_000L
    private val schedule = AccountPullSchedule({ now })
    private val scope = PersonalizationScope(7L, "acct-" + "a".repeat(48))
    private var pulls = 0

    private suspend fun pullIfDue(
        target: PersonalizationScope = scope,
        revision: Long = 1L,
    ): Boolean = schedule.pullIfDue(target, revision) { pulls += 1 }

    @Test
    fun firstDrainInAProcessPullsAndASecondDrainWithinTheIntervalDoesNot() = runTest {
        assertTrue(pullIfDue())
        now += ACCOUNT_PULL_INTERVAL_MS - 1L

        assertFalse(pullIfDue())
        assertEquals(1, pulls)
    }

    @Test
    fun drainAfterTheIntervalPullsAgain() = runTest {
        assertTrue(pullIfDue())
        now += ACCOUNT_PULL_INTERVAL_MS

        assertTrue(pullIfDue())
        assertEquals(2, pulls)
        now += 1L
        assertFalse("The interval restarts at the latest successful pull", pullIfDue())
    }

    @Test
    fun forcedPullIgnoresTheIntervalOnce() = runTest {
        assertTrue(pullIfDue())
        now += 1L
        schedule.force(scope)

        assertTrue(pullIfDue())
        assertEquals(2, pulls)
        assertFalse("A force is consumed by the pull it requested", pullIfDue())
    }

    @Test
    fun failedPullRecordsNoSuccessAndLeavesTheNextDrainDue() = runTest {
        assertFailingPull()
        assertTrue("A pull that never succeeded stays due", pullIfDue())
        assertEquals(1, pulls)

        now += 1L
        schedule.force(scope)
        assertFailingPull()
        now += 1L
        assertTrue("A failed forced pull must not fall back to the older success", pullIfDue())
        assertEquals(2, pulls)
        assertFalse(pullIfDue())
    }

    @Test
    fun providerConfigurationOrAccountChangeMakesThePullDue() = runTest {
        assertTrue(pullIfDue(revision = 1L))
        now += 1L

        assertTrue(pullIfDue(revision = 2L))
        assertTrue(pullIfDue(target = scope.copy(profileId = "acct-" + "b".repeat(48)), revision = 2L))
        assertFalse(pullIfDue(revision = 2L))
        assertEquals(3, pulls)
    }

    @Test
    fun forceArrivingDuringAPullKeepsTheNextDrainDue() = runTest {
        assertTrue(schedule.pullIfDue(scope, 1L) { pulls += 1; schedule.force(scope) })
        now += 1L

        assertTrue(pullIfDue())
        assertEquals(2, pulls)
    }

    @Test
    fun isDueReportsAPendingForceWithoutConsumingIt() = runTest {
        assertTrue("A process starts due", schedule.isDue(scope, 1L))
        assertTrue(pullIfDue())
        assertFalse(schedule.isDue(scope, 1L))
        assertTrue("A provider edit makes the pull due", schedule.isDue(scope, 2L))

        schedule.force(scope)
        assertTrue(schedule.isDue(scope, 1L))
        assertTrue("Checking leaves the force for the pull", schedule.isDue(scope, 1L))
        assertTrue(pullIfDue())
        assertFalse(schedule.isDue(scope, 1L))

        now += ACCOUNT_PULL_INTERVAL_MS
        assertTrue(schedule.isDue(scope, 1L))
        assertEquals(2, pulls)
    }

    @Test
    fun accountDrainsHoldADuePullWhilePlaybackIsActive() {
        val drain = appFile("src/main/java/dev/mohamed/openiptv/data/IptvRepository.kt").readText()
            .substringAfter("private suspend fun synchronizeAccountOutboxes(")
            .substringBefore("private suspend fun syncAccountFavorites(")
        val playing = drain.indexOf("val playing = PlaybackActivity.active")
        val gate = drain.indexOf("!playing && accountPullSchedule.pullIfDue(")
        assertTrue("The pull must be gated on playback", playing in 0 until gate)
        assertTrue(
            "A pull held for playback must be scheduled for when it ends",
            "if (playing && accountPullSchedule.isDue(scope, configurationRevision)) pullAccountAfterPlayback(scope)" in drain,
        )
    }

    @Test
    fun accountDrainsUploadFirstAndGateEveryFullPull() {
        val repository = appFile("src/main/java/dev/mohamed/openiptv/data/IptvRepository.kt").readText()
        val pullNames = listOf(
            "syncAccountFavorites(",
            "syncAccountHiddenChannels(",
            "syncAccountProgress(",
            "syncAccountSubtitlePreferences(",
        )
        val drain = repository.substringAfter("private suspend fun synchronizeAccountOutboxes(")
            .substringBefore("private suspend fun syncAccountFavorites(")
        val upload = drain.indexOf("syncClient.postRecoveringMissingTargets(")
        val gate = drain.indexOf("accountPullSchedule.pullIfDue(")
        assertTrue("Uploads must run before, and independently of, the pull gate", upload in 0 until gate)
        val gated = drain.substring(gate).substringBefore("\n        }\n")
        pullNames.forEach { name ->
            assertTrue("$name must run inside the pull gate", name in gated)
            assertEquals(
                "$name must have no ungated caller",
                1,
                Regex(Regex.escape(name)).findAll(repository).count() - 1,
            )
        }
        val refresh = repository.substringAfter("internal fun scheduleAccountPersonalizationRefresh(")
            .substringBefore("internal fun activePersonalizationNamespace()")
        val force = refresh.indexOf("accountPullSchedule.force(scope)")
        assertTrue("Account refreshes must force the pull they schedule", force in 0 until refresh.indexOf("enqueuePersonalizationSync(scope)"))
    }

    private suspend fun assertFailingPull() {
        try {
            schedule.pullIfDue(scope, 1L) { error("pull failed") }
            fail("The pull failure must reach the drain")
        } catch (expected: IllegalStateException) {
            assertEquals("pull failed", expected.message)
        }
    }

    private fun appFile(relativePath: String): File {
        var directory: File? = File(requireNotNull(System.getProperty("user.dir"))).canonicalFile
        while (directory != null) {
            File(directory, relativePath).takeIf(File::isFile)?.let { return it }
            File(directory, "app/$relativePath").takeIf(File::isFile)?.let { return it }
            directory = directory.parentFile
        }
        error("Could not find $relativePath")
    }
}

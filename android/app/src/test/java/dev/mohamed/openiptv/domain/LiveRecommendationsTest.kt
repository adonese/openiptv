package dev.mohamed.openiptv.domain

import org.junit.Assert.*
import org.junit.Test

class LiveRecommendationsTest {
    private val now = 1_800_000_000_000L
    private val day = 86_400_000L
    private fun channel(id: String, category: String = "", provider: Long = 1L) =
        MediaEntry(id, provider, id, ContentType.LIVE, name = id, categoryRemoteId = category)
    private fun rank(vararg entries: MediaEntry, limit: Int = 30) =
        LiveRecommendations.rank(entries.toList(), now = now, limit = limit)

    @Test fun favoritesAndRecentViewingBeatProviderOrderAndVodRatings() {
        val first = channel("provider-first").copy(rating = 10.0)
        val recent = channel("recent").copy(lastPlayedAt = now - day)
        val favorite = channel("favorite").copy(favorite = true)
        assertEquals(listOf(favorite, recent, first), rank(first, recent, favorite))
    }

    @Test fun oldAndFutureHistoryCannotDisplaceRecentChoices() {
        val ancient = channel("ancient").copy(lastPlayedAt = now - 100 * day)
        val future = channel("future").copy(lastPlayedAt = now + day)
        val recent = channel("recent").copy(lastPlayedAt = now - day)
        assertEquals(recent, rank(ancient, future, recent).first())
        assertEquals(listOf(ancient, future), rank(ancient, future))
    }

    @Test fun familiarCategoriesAreProviderScopedAndDoNotRequireTheSeedInCandidates() {
        val seed = channel("seed", "sports").copy(favorite = true)
        val unrelated = channel("unrelated", "news")
        val otherProvider = channel("different-taxonomy", "sports", 2)
        val related = channel("related", "sports")
        val result = LiveRecommendations.rank(listOf(unrelated, otherProvider, related),
            signals = listOf(seed), now = now)
        assertEquals(related, result.first())
    }

    @Test fun repeatedZappingDoesNotMultiplyCategoryAffinity() {
        val candidates = listOf(channel("sports", "sports"), channel("news", "news"))
        val sports = channel("sports-seed", "sports").copy(lastPlayedAt = now)
        val news = channel("news-seed", "news").copy(favorite = true)
        val single = LiveRecommendations.rank(candidates, listOf(sports, news), now = now)
        val many = LiveRecommendations.rank(candidates,
            (1..50).map { sports.copy(id = "zap-" + it) } + news, now = now)
        assertEquals(single, many)
        assertEquals("news", single.first().id)
    }

    @Test fun coldStartDiversifiesCategoriesWithoutDroppingUnclassifiedChannels() {
        val a = (1..20).map { channel("sports-" + it, "sports") }
        val news = channel("news", "news")
        val unknown = channel("unknown")
        val picks = LiveRecommendations.rank(a + news + unknown, now = now, limit = 3)
        assertEquals(listOf(a.first(), news, unknown), picks)
    }

    @Test fun hiddenLockedAndNonLiveEntriesNeitherAppearNorTrainTaste() {
        val hidden = channel("hidden", "sports").copy(userHidden = true, favorite = true)
        val providerHidden = channel("removed").copy(hidden = true, favorite = true)
        val locked = channel("locked", "sports").copy(locked = true, favorite = true)
        val movie = channel("movie", "sports").copy(type = ContentType.MOVIE, favorite = true)
        val news = channel("news", "news")
        val sports = channel("sports", "sports")
        val result = LiveRecommendations.rank(listOf(hidden, providerHidden, locked, movie, news, sports),
            now = now, includeLocked = false)
        assertEquals(listOf(news, sports), result)
    }

    @Test fun healthyAlternativeWinsWithoutGivingUpTheFavoriteChannel() {
        val failed = channel("favorite-broken").copy(favorite = true, epgChannelId = "news",
            metadata = mapOf("openiptv:health_status" to "error"))
        val alternative = channel("alternative").copy(epgChannelId = "news")
        assertEquals(listOf(alternative), rank(failed, alternative))
    }

    @Test fun deduplicationUsesProviderScopedGuideIdsNotTitlesOrMissingIds() {
        val original = channel("original").copy(epgChannelId = "news", name = "News")
        val copy = original.copy(id = "copy")
        val anotherProvider = original.copy(id = "other-provider", providerId = 2)
        val anotherLanguage = original.copy(id = "other-language", epgChannelId = "news.fr")
        val unknown = original.copy(id = "unknown", epgChannelId = "")
        val otherUnknown = unknown.copy(id = "unknown-two")
        val result = rank(original, copy, anotherProvider, anotherLanguage, unknown, otherUnknown)
        assertEquals(5, result.size)
        assertFalse(result.any { it.id == "copy" })
        assertTrue(result.containsAll(listOf(anotherProvider, anotherLanguage, unknown, otherUnknown)))
    }

    @Test fun currentProgramWithTimeLeftBeatsExpiredUpcomingAndNearlyOverPrograms() {
        val entries = listOf("ended", "upcoming", "nearly-over", "on-now", "no-guide").map { channel(it) }
        fun program(id: String, start: Long, end: Long) =
            Program(id, 1, id, title = id, startAt = start, endAt = end)
        val guide = mapOf(
            "ended" to listOf(program("ended", now - 2 * day, now)),
            "upcoming" to listOf(program("upcoming", now + 60_000, now + day)),
            "nearly-over" to listOf(program("nearly-over", now - 3_000_000, now + 30_000)),
            "on-now" to listOf(program("on-now", now - 600_000, now + 3_000_000)),
        )
        val result = LiveRecommendations.rank(entries, programs = guide, now = now)
        assertEquals("on-now", result.first().id)
        assertTrue(result.any { it.id == "no-guide" })
    }

    @Test fun missingOrExpiredGuideCannotOutweighAnExplicitFavorite() {
        val favorite = channel("favorite").copy(favorite = true)
        val other = channel("other")
        val current = Program("p", 1, "other", "Show", startAt = now - 60_000, endAt = now + day)
        assertEquals(favorite, LiveRecommendations.rank(listOf(other, favorite),
            programs = mapOf(other.id to listOf(current)), now = now).first())
    }

    @Test fun outputIsBoundedDeterministicAndNeverRepeatsMediaIds() {
        val entries = (1..90).map { channel("channel-" + it, "category-" + (it % 5)) }
        val a = LiveRecommendations.rank(entries + entries, now = now, limit = 12)
        assertEquals(12, a.size)
        assertEquals(a, LiveRecommendations.rank(entries + entries, now = now, limit = 12))
        assertEquals(12, a.map { it.id }.toSet().size)
        assertTrue(rank(*entries.toTypedArray(), limit = 0).isEmpty())
    }

    @Test fun currentProgrammesMatchWhatWasActuallyOnDuringRecentViewing() {
        val watchedAt = now - day
        val seed = channel("watched").copy(lastPlayedAt = watchedAt)
        val candidates = listOf(channel("unrelated"), channel("same-genre"), channel("same-show"), channel("ended-show"))
        val historical = Program("historical", 1, seed.remoteId, "Evening debate",
            startAt = watchedAt - 60_000, endAt = watchedAt + 60_000, category = "News / Politics")
        fun airing(id: String, title: String, category: String, end: Long = now + 3_600_000) =
            listOf(Program(id, 1, id, title, startAt = now - 60_000, endAt = end, category = category))
        val guide = mapOf(
            "unrelated" to airing("unrelated", "Cooking show", "Food"),
            "same-genre" to airing("same-genre", "World report", "News"),
            "same-show" to airing("same-show", "Evening debate", "Politics"),
            "ended-show" to airing("ended-show", "Evening debate", "Politics", end = now),
        )
        val result = LiveRecommendations.rank(candidates, signals = listOf(seed), programs = guide,
            watchedPrograms = mapOf(seed.id to historical), now = now)
        assertEquals(listOf("same-show", "same-genre"), result.take(2).map { it.id })
        assertEquals("ended-show", result.last().id)
        val mismatchedHistory = historical.copy(startAt = watchedAt + 1)
        val withoutHistory = LiveRecommendations.rank(candidates, signals = listOf(seed), programs = guide,
            watchedPrograms = mapOf(seed.id to mismatchedHistory), now = now)
        assertEquals("unrelated", withoutHistory.first().id)
    }

    @Test fun programmeMatchesNearTheirEndYieldToMatchesWithTimeToWatch() {
        val seed = channel("saved").copy(favorite = true, genre = "Documentary")
        val ending = channel("ending")
        val useful = channel("useful")
        fun airing(entry: MediaEntry, remaining: Long) = listOf(
            Program(entry.id, entry.providerId, entry.remoteId, "Nature", startAt = now - 600_000,
                endAt = now + remaining, category = "Documentary"))
        assertEquals(useful, LiveRecommendations.rank(listOf(ending, useful), signals = listOf(seed),
            programs = mapOf(ending.id to airing(ending, 20_000), useful.id to airing(useful, 1_800_000)),
            now = now).first())
    }


    @Test fun placeholderProgrammeTitlesDoNotCreateViewingAffinity() {
        val viewedAt = now - day
        val seed = channel("seed").copy(lastPlayedAt = viewedAt)
        val other = channel("other")
        val placeholder = channel("placeholder")
        listOf("Program", "No programme information available", "Unknown").forEach { title ->
            val historical = Program("old", 1, seed.remoteId, title,
                startAt = viewedAt - 60_000, endAt = viewedAt + 60_000)
            fun airing(entry: MediaEntry, programmeTitle: String) = listOf(
                Program(entry.id, 1, entry.remoteId, programmeTitle,
                    startAt = now - 60_000, endAt = now + 3_600_000))
            val picks = LiveRecommendations.rank(listOf(other, placeholder), signals = listOf(seed),
                programs = mapOf(other.id to airing(other, "Cooking"), placeholder.id to airing(placeholder, title)),
                watchedPrograms = mapOf(seed.id to historical), now = now)
            assertEquals(other, picks.first())
        }
    }

    private fun labelled(id: String, kind: String, category: String = "") =
        channel(id, category).copy(metadata = mapOf(METADATA_LIVE_KIND to kind))

    private fun airing(entry: MediaEntry, title: String = "On now") = entry.id to listOf(
        Program(entry.id, entry.providerId, entry.remoteId, title, startAt = now - 60_000, endAt = now + 3_600_000))

    @Test fun loopsSceneryAndRadioAreSuggestedOnlyWhenTheViewerChoseThem() {
        val seed = labelled("seed", "linear", "shows").copy(favorite = true)
        val loop = labelled("loop", "loop", "shows")
        val scenery = labelled("scenery", "ambient", "shows")
        val radio = labelled("radio", "radio", "shows")
        val real = labelled("real", "linear", "shows")
        // Neither a familiar category nor a programme on now makes a loop worth suggesting.
        assertEquals(listOf(real), LiveRecommendations.rank(listOf(loop, scenery, radio, real),
            signals = listOf(seed), programs = mapOf(airing(loop)), now = now))
        val favoriteLoop = loop.copy(favorite = true)
        val watchedScenery = scenery.copy(lastPlayedAt = now - day)
        val zappedLongAgo = radio.copy(lastPlayedAt = now - 60 * day)
        assertEquals(setOf(favoriteLoop, watchedScenery, real),
            rank(favoriteLoop, watchedScenery, zappedLongAgo, real).toSet())
    }

    @Test fun labelledChannelsWithoutEvidenceDoNotFillTheShelf() {
        val real = labelled("real", "linear")
        val undecided = labelled("undecided", "unknown")
        val idleEvent = labelled("idle-event", "event")
        val liveEvent = labelled("live-event", "event")
        // A second source that does not label its channels keeps filling the row as before.
        val unlabelled = channel("unlabelled", provider = 2L)
        val picks = LiveRecommendations.rank(listOf(real, undecided, idleEvent, liveEvent, unlabelled),
            programs = mapOf(airing(liveEvent, "Final")), now = now)
        assertEquals(liveEvent, picks.first())
        assertEquals(setOf(real, liveEvent, unlabelled), picks.toSet())
        // A familiar category is evidence for a channel the catalog could not place.
        val seed = labelled("seed", "linear", "news").copy(favorite = true)
        val sameCategory = labelled("same-category", "unknown", "news")
        assertEquals(listOf(sameCategory), LiveRecommendations.rank(listOf(sameCategory, undecided),
            signals = listOf(seed), now = now))
    }

    @Test fun anUnlabelledSourceIsJudgedByTheChannelName() {
        val loop = channel("24/7: 30 ROCK", provider = 2L)
        val scenery = channel("RX: RELAX MOROCCO ᵁᴴᴰ 3840P", provider = 2L)
        val partTime = channel("IT: TVL HD [NOT 24/7]", provider = 2L)
        val labelledReal = channel("UK: 24/7 NEWS").copy(metadata = mapOf(METADATA_LIVE_KIND to "linear"))
        assertEquals(setOf(partTime, labelledReal), rank(loop, scenery, partTime, labelledReal).toSet())
    }

    @Test fun aCopyCachedBeforeItsSourceLabelledChannelsNeedsEvidence() {
        val labelledReal = labelled("labelled-real", "linear")
        val stale = channel("stale-copy")
        val otherSource = channel("other-source", provider = 2L)
        assertEquals(setOf(labelledReal, otherSource), rank(labelledReal, stale, otherSource).toSet())
        assertFalse(LiveRecommendations.discoverable(stale, labelled = true))
        assertTrue(LiveRecommendations.discoverable(otherSource, labelled = false))
        assertTrue(LiveRecommendations.discoverable(labelledReal, labelled = true))
    }

    @Test fun anOldPlayDoesNotChooseAStaleCopyButRecentViewingOrEvidenceDoes() {
        val labelledReal = labelled("labelled-real", "linear", "news")
        val playedLongAgo = channel("played-long-ago", "shows").copy(lastPlayedAt = now - 60 * day)
        val playedYesterday = channel("played-yesterday", "drama").copy(lastPlayedAt = now - day)
        val familiar = channel("familiar", "news")
        val seed = labelled("seed", "linear", "news").copy(favorite = true)
        val picks = LiveRecommendations.rank(listOf(labelledReal, playedLongAgo, playedYesterday, familiar),
            signals = listOf(seed, playedLongAgo, playedYesterday), now = now)
        assertEquals(setOf(labelledReal, playedYesterday, familiar), picks.toSet())
    }

    @Test fun copiesWhoseGuideIdsDifferOnlyInCaseAreOneChannel() {
        val hd = channel("hd").copy(epgChannelId = "SkySportsMainEvent.uk", favorite = true)
        val raw = channel("raw").copy(epgChannelId = "skysportsmainevent.uk", favorite = true)
        assertEquals(listOf(hd), rank(hd, raw))
    }

    @Test fun knownFailedStreamsDoNotReturnJustToFillTheShelf() {
        val broken = channel("broken").copy(favorite = true, lastPlayedAt = now,
            metadata = mapOf("openiptv:health_status" to "error"))
        val unknownHealth = channel("unknown-health")
        assertEquals(listOf(unknownHealth), rank(broken, unknownHealth))
        assertTrue(rank(broken).isEmpty())
    }

}

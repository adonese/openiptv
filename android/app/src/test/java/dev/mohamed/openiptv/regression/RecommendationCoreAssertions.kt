package dev.mohamed.openiptv.regression

import dev.mohamed.openiptv.data.*
import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.FeedContinuationType
import dev.mohamed.openiptv.domain.FeedItem
import dev.mohamed.openiptv.domain.FeedSection
import dev.mohamed.openiptv.domain.FeedSectionSemantic
import dev.mohamed.openiptv.domain.MediaEntry
import dev.mohamed.openiptv.domain.PersonalizedFeed
import dev.mohamed.openiptv.playback.*
import dev.mohamed.openiptv.ui.*
import kotlinx.coroutines.*
import java.util.concurrent.atomic.AtomicInteger

/** Executable assertions against real production Kotlin files. No Android or JUnit stubs. */
private var assertions = 0
private fun expect(condition: Boolean, message: String = "assertion failed") {
    assertions++
    check(condition) { message }
}
private fun rejects(block: () -> Unit) {
    assertions++
    try { block() } catch (_: IllegalArgumentException) { return }
    error("Expected IllegalArgumentException")
}
private fun media(id: String, provider: Long = 1) = MediaEntry(
    id = "$provider:movie:$id", providerId = provider, remoteId = id,
    type = ContentType.MOVIE, name = "Movie $id",
)
private fun pick(id: String, itemId: String = "delivery-item-$id", provider: Long = 1) = FeedItem(
    id = itemId, continuationType = FeedContinuationType.START, media = media(id, provider),
    canonicalWorkId = "work-$id", offerId = "offer-$id", deliveryId = "delivery",
    sectionId = "recommended_for_you", rowIndex = 2, rank = 0,
)
private const val ACCOUNT = "acct-0123456789abcdef0123456789abcdef0123456789abcdef"

private fun cacheContract() {
    val a = pick("a")
    val resume = pick("resume").copy(continuationType = FeedContinuationType.CONTINUE,
        canonicalWorkId = "", deliveryId = "")
    val semantic = FeedSectionSemantic("GENRE", "Drama", ContentType.MOVIE)
    val source = PersonalizedFeed(1_000, listOf(
        FeedSection("continue_watching", "Continue", listOf(resume)),
        FeedSection("personalized", "For you", listOf(resume, a)),
        FeedSection("recommended_for_you", "Recommended", listOf(a)),
        FeedSection("genre-drama", "Drama", listOf(a), "page+2/=", semantic),
    ), ACCOUNT, "snapshot", "revision", "model", 1_000_000)
    val snapshot = requireNotNull(source.toCachedRecommendationSnapshotOrNull(1))
    expect(snapshot.sections.size == 3)
    expect(snapshot.sections.all { it.items.single().canonicalWorkId == "work-a" })
    expect(snapshot.sections.last().semantic == semantic)
    expect(snapshot.sections.last().nextCursor == "page+2/=")
    val lookups = AtomicInteger(); val suppressions = AtomicInteger()
    val stored = StoredRecommendationSnapshot(snapshot, 1_100, false)
    val restored = stored.materializeRecommendationFeed(false, 30,
        { lookups.incrementAndGet(); a.media }, { suppressions.incrementAndGet(); false })
    expect(lookups.get() == 1, "duplicate shelf projections must share the media lookup")
    expect(suppressions.get() == 1)
    expect(restored.profileId == ACCOUNT)
    expect(restored.sections.last().semantic == semantic)
    expect(restored.sections.last().items.single().let {
        it.sectionId == "recommended_for_you" && it.rowIndex == 2 && it.personalizationNamespace == ACCOUNT
    })
    listOf(a.media.copy(hidden = true), a.media.copy(userHidden = true),
        a.media.copy(locked = true), a.media.copy(providerId = 2), null).forEach { missing ->
        var reads = 0
        val filtered = stored.materializeRecommendationFeed(false, 30, { reads++; missing }, { false })
        expect(filtered.sections.flatMap { it.items }.isEmpty())
        expect(filtered.sections.single().nextCursor == "page+2/=", "filtered pages retain their continuation cursor")
        expect(reads == 1, "cache misses must also be memoized")
    }
    expect(stored.materializeRecommendationFeed(true, 30, { a.media.copy(locked = true) }, { false })
        .sections.flatMap { it.items }.size == 3)
    expect(stored.materializeRecommendationFeed(true, 30, { error("suppressed lookup") }, { true })
        .sections.flatMap { it.items }.isEmpty())
    expect(stored.materializeRecommendationFeed(true, 0, { error("zero limit") }, { false }).sections.isEmpty())
    rejects { source.copy(profileId = "raw-user-email@example.test").toCachedRecommendationSnapshotOrNull(1) }
    rejects { source.copy(snapshotId = "").toCachedRecommendationSnapshotOrNull(1) }
    rejects { source.toCachedRecommendationSnapshotOrNull(2) }
    expect(PersonalizedFeed(0, emptyList()).toCachedRecommendationSnapshotOrNull(1) == null)
}

private fun freshnessContract() {
    val query = recommendationQueryKey(false, 30, 7)
    val state = RecommendationRefreshState(query, "snapshot", 10_000, 10_000, 0)
    expect(state.canReuse(query, "snapshot", 1_000_000, 10_001))
    expect(state.canReuse(query, "snapshot", 1_000_000, 10_000 + RECOMMENDATION_FRESH_MS - 1))
    expect(!state.canReuse(query, "snapshot", 1_000_000, 10_000 + RECOMMENDATION_FRESH_MS))
    expect(!state.canReuse(query, "snapshot", 10_001, 10_001))
    expect(!state.canReuse(query, "snapshot", 1_000_000, 9_999), "clock rollback is not freshness")
    expect(!state.canReuse(query, "different", 1_000_000, 10_001))
    expect(!state.canReuse(recommendationQueryKey(true, 30, 7), "snapshot", 1_000_000, 10_001))
    expect(!state.canReuse(recommendationQueryKey(false, 20, 7), "snapshot", 1_000_000, 10_001))
    expect(!state.canReuse(recommendationQueryKey(false, 30, 8), "snapshot", 1_000_000, 10_001))
    val failure = state.copy(validatedAt = 0, retryAfterMs = RECOMMENDATION_FAILURE_BACKOFF_MS)
    expect(!failure.canReuse(query, "snapshot", 1_000_000, 10_001))
    expect(failure.shouldBackOff(query, 10_000))
    expect(failure.shouldBackOff(query, 10_000 + RECOMMENDATION_FAILURE_BACKOFF_MS - 1))
    expect(!failure.shouldBackOff(query, 10_000 + RECOMMENDATION_FAILURE_BACKOFF_MS))
    expect(!failure.shouldBackOff(query, 9_999))
    expect(!failure.shouldBackOff("other", 10_001))
    val key = RecommendationRequestKey(1, 7, ACCOUNT, 3, false, 30, null)
    expect(key != key.copy(accountEpoch = 4), "same-account relogin must fence in-flight writes")
    expect(key != key.copy(namespace = "legacy-local"))
    expect(key != key.copy(providerId = 2))
    expect(key != key.copy(configurationRevision = 8))
    expect(key != key.copy(includeLocked = true))
}

private fun cursorContract() {
    val owners = (1L..32L).map { RecommendationCursorOwner(it, 7, "opaque.$it+/%=\nعربي") }
    owners.forEach { expect(decodeRecommendationCursor(encodeRecommendationCursor(it)) == it) }
    expect(decodeRecommendationCursor("legacy-opaque") == null)
    expect(recommendationCursorOwners("legacy-opaque") == null)
    val first = encodeRecommendationCursor(owners[0]); val second = encodeRecommendationCursor(owners[1])
    expect(mergeRecommendationCursors(listOf(first, first)) == first)
    expect(mergeRecommendationCursors(emptyList()) == null)
    val batch = requireNotNull(mergeRecommendationCursors(owners.map(::encodeRecommendationCursor)))
    expect(recommendationCursorOwners(batch) == owners)
    expect(mergeRecommendationCursors(listOf("legacy-1", "legacy-2")) == null)
    rejects { mergeRecommendationCursors(listOf(first, encodeRecommendationCursor(owners[0].copy(serverCursor = "changed")))) }
    rejects { encodeRecommendationCursor(owners[0].copy(providerId = 0)) }
    rejects { encodeRecommendationCursor(owners[0].copy(serverCursor = "x".repeat(2049))) }
    listOf("oprec1.", "oprec1.1.-1.x", "oprec1.1.0.%xx", "oprec1.-1.0.a", "oprecm1.%00").forEach {
        rejects { recommendationCursorOwners(it) }
    }
    val feed = PersonalizedFeed(1, listOf(FeedSection("row", "Row", emptyList(), "opaque")))
        .withRecommendationCursorOwner(1, 9)
    expect(decodeRecommendationCursor(requireNotNull(feed.sections.single().nextCursor)) == RecommendationCursorOwner(1, 9, "opaque"))
    expect(recommendationCursorOwners(requireNotNull(mergeRecommendationCursors(listOf(first, second))))?.size == 2)
}

private fun focusContract() {
    val a = pick("a"); val b = pick("b"); val c = pick("c")
    expect(a.tvPersonalizedFocusKey() == a.copy(id = "new-snapshot-item").tvPersonalizedFocusKey())
    expect(a.tvPersonalizedFocusKey() != pick("a", provider = 2).tvPersonalizedFocusKey())
    val series = media("series").copy(type = ContentType.SERIES)
    expect(a.copy(parentSeries = series).tvPersonalizedFocusKey() == b.copy(parentSeries = series).tvPersonalizedFocusKey())
    expect(tvBrowseStableKey("kind", "ab", "c") != tvBrowseStableKey("kind", "a", "bc"))
    val previous = listOf(FeedSection("row", "Old", listOf(a,b)), FeedSection("gone", "Gone", listOf(c)))
    val latestA = a.copy(id = "fresh-a", reason = "new attribution")
    val incoming = listOf(FeedSection("new", "New", listOf(c)),
        FeedSection("row", "Updated", listOf(b,latestA,c), "page-next"),
        FeedSection("continue_watching", "Continue", listOf(b,a)))
    val stable = stablePersonalizedRefresh(previous, incoming)
    expect(stable.map { it.id } == listOf("continue_watching", "row", "new"))
    expect(stable[1].items.map { it.media.remoteId } == listOf("a", "b", "c"))
    expect(stable[1].items.first().id == "fresh-a")
    expect(stable[1].items.first().reason == "new attribution")
    expect(stable[1].nextCursor == "page-next")
    expect(stable.first().items == listOf(b,a))
    expect(stablePersonalizedRefresh(emptyList(), incoming) == incoming)
    expect(stablePersonalizedRefresh(previous, listOf(FeedSection("row", "Row", listOf(b)))).single().items == listOf(b))
}

private fun bufferContract() {
    BufferProfile.values().forEach { profile ->
        listOf(false,true).forEach { tile ->
            val d = bufferDurationsMs(profile, tile)
            expect(d.minBufferMs <= d.maxBufferMs, "$profile tile=$tile: invalid min/max")
            expect(d.bufferForPlaybackMs in 0..d.minBufferMs)
            expect(d.bufferForPlaybackAfterRebufferMs in 0..d.minBufferMs)
            if (tile) expect(d.maxBufferMs <= 15_000)
        }
    }
    expect(bufferDurationsMs(BufferProfile.STABLE).maxBufferMs == 120_000)
    expect(streamingTargetBufferBytes(false) == null)
    expect(streamingTargetBufferBytes(true, false, 192L * 1024 * 1024) == 48 * 1024 * 1024)
    expect(streamingTargetBufferBytes(true, false, 384L * 1024 * 1024) == 96 * 1024 * 1024)
    expect(streamingTargetBufferBytes(true, false, Long.MAX_VALUE) == 96 * 1024 * 1024)
    expect(streamingTargetBufferBytes(true, true) == 3 * 1024 * 1024)
}

private suspend fun coalescerContract() = coroutineScope {
    val workerScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    try {
        val cache = GuideRequestCoalescer<String, Int>(workerScope, 0, 40, 8)
        val calls = AtomicInteger()
        val started = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
        val jobs = (1..20).map { async(start = CoroutineStart.UNDISPATCHED) {
            cache.load("same") { calls.incrementAndGet(); started.complete(Unit); release.await(); 42 }
        } }
        started.await(); expect(calls.get() == 1); release.complete(Unit)
        expect(jobs.awaitAll().all { it == 42 }); expect(calls.get() == 1)
        expect(cache.load("same") { calls.incrementAndGet(); 43 } == 43)
        expect(calls.get() == 2, "TTL=0 must not retain a completed request even in the same clock tick")

        val held = CompletableDeferred<Unit>(); val unlock = CompletableDeferred<Unit>()
        val one = async(start = CoroutineStart.UNDISPATCHED) { cache.load("cancel-one") { held.complete(Unit); unlock.await(); 7 } }
        held.await()
        val two = async(start = CoroutineStart.UNDISPATCHED) { cache.load("cancel-one") { error("duplicate loader") } }
        one.cancelAndJoin(); unlock.complete(Unit)
        expect(two.await() == 7, "one canceled caller must not cancel another caller's network request")

        val orphanStarted = CompletableDeferred<Unit>(); val canceled = CompletableDeferred<Unit>()
        val orphan = async(start = CoroutineStart.UNDISPATCHED) {
            cache.load("orphan") { orphanStarted.complete(Unit); try { awaitCancellation() } finally { canceled.complete(Unit) } }
        }
        orphanStarted.await(); orphan.cancelAndJoin(); withTimeout(2_000) { canceled.await() }
        expect(cache.load("orphan") { 9 } == 9)
        try { cache.load("failure") { throw IllegalStateException("injected") } } catch (_: IllegalStateException) { }
        expect(cache.load("failure") { 10 } == 10, "failed deferred must not poison a later request")
    } finally { workerScope.cancel() }
}

fun runRecommendationCoreAssertions() = runBlocking {
    assertions = 0
    cacheContract(); println("PASS cache: semantic projection, attribution, account scope, visibility, lookup deduplication")
    freshnessContract(); println("PASS freshness: TTL, expiry, query/revision partition, failure backoff, epoch identity")
    cursorContract(); println("PASS cursors: ownership, composite providers, escaping, malformed input")
    focusContract(); println("PASS focus: stable logical keys, surviving order, fresh payloads, removals")
    bufferContract(); println("PASS playback: every profile, tile min/max invariants, heap targets")
    coalescerContract(); println("PASS coalescing: concurrent callers, cancellation, failure cleanup, zero-TTL semantics")
    println("PASS $assertions executable assertions against production Kotlin sources")
}

fun main() { runRecommendationCoreAssertions() }

package dev.mohamed.openiptv.ui

import dev.mohamed.openiptv.account.RecentSearch
import dev.mohamed.openiptv.account.SearchAssistance
import dev.mohamed.openiptv.domain.ContentType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.isActive

/** Only explicit actions enter the ordered mutation queue; typing never records history. */
internal class SearchAssistanceController<Owner>(
    private val scope: CoroutineScope,
    initialOwner: Owner,
    private val fetch: suspend (String, ContentType?, Owner) -> SearchAssistance,
    private val record: suspend (String, ContentType?, Owner) -> Unit,
    private val remove: suspend (RecentSearch?, Owner) -> Unit,
    /** A removal the server refused: the history is shown again, and the viewer is told. */
    private val onRemoveFailed: (RecentSearch?) -> Unit = {},
) {
    private var owner = initialOwner
    private var generation = 0L
    private var query = ""
    private var type: ContentType? = null
    private var providerId: Long? = null
    private var readJob: Job? = null
    private val pendingMutations = mutableMapOf<Owner, Int>()
    private val mutableState = MutableStateFlow(SearchAssistance())
    val state = mutableState.asStateFlow()
    private data class Mutation<Owner>(
        val owner: Owner,
        val query: String? = null,
        val type: ContentType? = null,
        val recent: RecentSearch? = null,
        /** The recent searches on screen before a removal hid them, to show again if it fails. */
        val shownBefore: List<RecentSearch> = emptyList(),
    )
    private val mutations = Channel<Mutation<Owner>>(Channel.UNLIMITED)

    init {
        scope.launch {
            for (mutation in mutations) {
                var succeeded = false
                var removalFailed = false
                try {
                    if (mutation.owner != owner) continue
                    if (mutation.query != null) record(mutation.query, mutation.type, mutation.owner)
                    else remove(mutation.recent, mutation.owner)
                    succeeded = true
                } catch (error: CancellationException) {
                    if (!kotlinx.coroutines.currentCoroutineContext().isActive) throw error
                } catch (_: Exception) {
                    // Optional assistance never blocks normal search, but a removal the viewer
                    // asked for must not look done when the server still has the search.
                    removalFailed = mutation.query == null
                }
                finally {
                    val remaining = (pendingMutations[mutation.owner] ?: 1) - 1
                    if (remaining == 0) pendingMutations.remove(mutation.owner)
                    else pendingMutations[mutation.owner] = remaining
                    if (mutation.owner == owner) {
                        if (removalFailed) onRemoveFailed(mutation.recent)
                        // Do not publish a GET between an earlier save and a queued deletion.
                        if (remaining == 0 && (succeeded || removalFailed)) {
                            if (removalFailed && query.isBlank()) {
                                mutableState.value = mutableState.value.copy(recentSearches = mutation.shownBefore)
                            }
                            request(query, type, immediate = true, providerId = providerId)
                        }
                    }
                }
            }
        }
    }

    fun changeOwner(next: Owner) {
        if (next == owner) return
        owner = next
        generation++
        readJob?.cancel()
        query = ""
        type = null
        providerId = null
        mutableState.value = SearchAssistance()
    }

    fun request(text: String, filter: ContentType?, immediate: Boolean = false, providerId: Long? = null) {
        val normalizedType = filter?.takeUnless { it == ContentType.EPISODE }
        val changed = query != text || type != normalizedType || this.providerId != providerId
        query = text
        type = normalizedType
        this.providerId = providerId
        val requestedOwner = owner
        val requestedGeneration = ++generation
        readJob?.cancel()
        if (changed) mutableState.value = SearchAssistance()
        // The account-wide endpoint has no provider-filter contract. Never suggest offers from
        // another provider while ordinary Search is explicitly scoped to one provider.
        if (providerId != null || text.any { Character.isISOControl(it) } || (pendingMutations[owner] ?: 0) > 0) return
        readJob = scope.launch {
            if (!immediate) delay(250)
            val result = try { fetch(text, normalizedType, requestedOwner) }
            catch (error: CancellationException) { throw error }
            catch (_: Exception) { return@launch }
            if (generation == requestedGeneration && owner == requestedOwner) mutableState.value = result
        }
    }

    private fun enqueue(mutation: Mutation<Owner>) {
        pendingMutations[mutation.owner] = (pendingMutations[mutation.owner] ?: 0) + 1
        if (mutations.trySend(mutation).isFailure) {
            val remaining = pendingMutations.getValue(mutation.owner) - 1
            if (remaining == 0) pendingMutations.remove(mutation.owner) else pendingMutations[mutation.owner] = remaining
        }
    }

    fun submit(text: String) {
        if (text.isNotBlank()) enqueue(Mutation(owner, query = text, type = type))
    }

    /**
     * Replaying a recent search restores its type filter before the search is submitted, so it
     * is saved again under that type rather than as a second, unfiltered entry.
     */
    fun useFilter(filter: ContentType?) {
        type = filter?.takeUnless { it == ContentType.EPISODE }
    }

    fun delete(recent: RecentSearch?) {
        generation++
        readJob?.cancel()
        val shown = mutableState.value.recentSearches
        mutableState.value = mutableState.value.copy(recentSearches = if (recent == null) emptyList() else shown - recent)
        enqueue(Mutation(owner, recent = recent, shownBefore = shown))
    }
}

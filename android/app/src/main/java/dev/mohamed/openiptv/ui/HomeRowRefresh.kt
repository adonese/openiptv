package dev.mohamed.openiptv.ui

import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.MediaEntry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope

internal data class HomeRowSource(
    val title: String,
    val type: ContentType,
    val loadItems: suspend () -> List<MediaEntry>,
)

internal data class HomeRowRefresh(val row: HomeRow, val failed: Boolean = false)

/** A failed shelf is different from an authoritative, successfully empty shelf. */
internal suspend fun loadHomeRowsIndependently(sources: List<HomeRowSource>): List<HomeRowRefresh> =
    coroutineScope {
        sources.map { source ->
            async {
                try {
                    HomeRowRefresh(
                        HomeRow(
                            source.title,
                            source.loadItems().distinctBy(MediaEntry::id).take(30),
                            source.type,
                        ),
                    )
                } catch (error: CancellationException) {
                    throw error
                } catch (_: Exception) {
                    HomeRowRefresh(HomeRow(source.title, emptyList(), source.type), failed = true)
                }
            }
        }.awaitAll()
    }

internal fun List<HomeRowRefresh>.retainFailedRows(published: List<HomeRow>): List<HomeRow> {
    val previous = published.associateBy { it.title to it.type }
    return map { result ->
        if (result.failed) previous[result.row.title to result.row.type] ?: result.row else result.row
    }.filter { it.items.isNotEmpty() }
}

/** Saved shelves must obey the current visibility policy even while their refresh is held. */
internal fun AppUiState.filterHomeRowsForVisibility(): AppUiState {
    val visibleRows = homeRows.mapNotNull { row ->
        val items = row.items.visibleItems(settings, parentalUnlocked)
        when {
            items.isEmpty() -> null
            items.size == row.items.size -> row
            else -> row.copy(items = items)
        }
    }
    val visibleIds = visibleRows.flatMap { it.items }.mapTo(mutableSetOf(), MediaEntry::id)
    val visiblePrograms = homePrograms.filterKeys { it in visibleIds }
    return if (visibleRows == homeRows && visiblePrograms == homePrograms) this else copy(
        homeRows = visibleRows,
        homePrograms = visiblePrograms,
    )
}

internal fun AppUiState.applyHomeRowsRefresh(
    request: RowScreenLoadRequest,
    results: List<HomeRowRefresh>,
): AppUiState? {
    // The route/provider guard in applyRowScreenResult also protects retained cached rows.
    val refreshed = applyRowScreenResult(request, results.retainFailedRows(homeRows))
        ?.filterHomeRowsForVisibility() ?: return null
    if (results.none(HomeRowRefresh::failed)) return refreshed
    return refreshed.copy(
        rowScreenError = if (refreshed.homeRows.isEmpty()) {
            "Some home rows could not load. Try again."
        } else {
            "Some home rows could not refresh. Showing saved titles where available."
        },
    )
}

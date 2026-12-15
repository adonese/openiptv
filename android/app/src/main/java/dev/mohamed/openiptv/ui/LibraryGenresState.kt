package dev.mohamed.openiptv.ui

import dev.mohamed.openiptv.domain.MediaEntry
import dev.mohamed.openiptv.domain.MediaGenre
import dev.mohamed.openiptv.domain.MediaGenres

/** One genre's titles as read so far this session, in the catalog's order. */
data class LibraryGenreTitles(
    val items: List<MediaEntry> = emptyList(),
    val nextCursor: String? = null,
    val loading: Boolean = false,
    val loadingMore: Boolean = false,
    /** The first page failed and nothing is shown. */
    val error: String? = null,
    /** A further page failed; the titles read so far stay. */
    val loadMoreError: String? = null,
    val loaded: Boolean = false,
    val loadedAtElapsedMs: Long = 0L,
) {
    /** A first page replaces the titles; a further page adds the ones not listed yet, after them. */
    fun withPage(page: List<MediaEntry>, nextCursor: String?, more: Boolean, now: Long): LibraryGenreTitles {
        val titles = if (more) {
            val listed = items.mapTo(HashSet(), MediaEntry::id)
            items + page.filter { listed.add(it.id) }
        } else {
            page.distinctBy(MediaEntry::id)
        }
        return copy(
            items = titles,
            nextCursor = nextCursor,
            loading = false,
            loadingMore = false,
            error = null,
            loadMoreError = null,
            loaded = true,
            loadedAtElapsedMs = now,
        )
    }
}

/**
 * The genre rail of a TV Movies or Series tab: the catalog's genres, the viewer's choice and each
 * genre's titles read this session. [selected] null is For you, the tab's recommendation rows.
 * Nothing here is saved, so every launch opens on For you.
 */
data class LibraryGenresState(
    val providerId: Long? = null,
    val includeLocked: Boolean = false,
    val boundaryEpoch: Long = -1L,
    /** In the catalog's order; empty when it has none or the read failed, which hides the rail. */
    val genres: List<MediaGenre> = emptyList(),
    val loaded: Boolean = false,
    /** When the last read, successful or not, finished; 0 before any. */
    val readAtElapsedMs: Long = 0L,
    val selected: String? = null,
    val titles: Map<String, LibraryGenreTitles> = emptyMap(),
) {
    fun ownedBy(providerId: Long?, includeLocked: Boolean, boundaryEpoch: Long): Boolean =
        this.providerId == providerId && this.includeLocked == includeLocked && this.boundaryEpoch == boundaryEpoch

    fun titlesOf(genre: String): LibraryGenreTitles = titles[genre] ?: LibraryGenreTitles()

    fun withTitles(genre: String, update: (LibraryGenreTitles) -> LibraryGenreTitles): LibraryGenresState =
        copy(titles = titles + (genre to update(titlesOf(genre))))
}

/** The rail's genres in the catalog's order. A Kids viewer browses kids, family and animation only. */
internal fun libraryGenreRail(genres: List<MediaGenre>, kidsViewer: Boolean): List<MediaGenre> =
    genres.filter { it.count > 0 && (!kidsViewer || it.id in MediaGenres.KIDS_VIEWER) }

/** The genre on screen: the viewer's choice while the rail lists it, otherwise For you (null). */
internal fun LibraryGenresState.shownGenre(rail: List<MediaGenre>): String? =
    selected?.takeIf { id -> rail.any { it.id == id } }

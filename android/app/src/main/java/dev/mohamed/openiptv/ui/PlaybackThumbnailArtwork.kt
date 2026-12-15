package dev.mohamed.openiptv.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import dev.mohamed.openiptv.OpenIptvApplication
import dev.mohamed.openiptv.data.PersonalizationBoundary
import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.Episode
import dev.mohamed.openiptv.domain.MediaEntry
import dev.mohamed.openiptv.domain.PlaybackProgressSourceSnapshot
import dev.mohamed.openiptv.domain.playbackProgressSourceSnapshot
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private data class ThumbnailArtwork(val boundary: PersonalizationBoundary, val source: PlaybackProgressSourceSnapshot, val uri: String)

@Composable
internal fun rememberPlaybackThumbnail(entry: MediaEntry, episode: Episode? = null): String {
    if (entry.locked || (episode == null && entry.type !in setOf(ContentType.MOVIE, ContentType.EPISODE))) return ""
    val app = LocalContext.current.applicationContext as? OpenIptvApplication ?: return ""
    val store = app.container.playbackThumbnails
    val boundary by app.container.repository.personalizationBoundary.collectAsState()
    val revision by store.revision.collectAsState()
    val source = remember(entry, episode) { runCatching { entry.playbackProgressSourceSnapshot(episode) }.getOrNull() } ?: return ""
    val result by produceState<ThumbnailArtwork?>(null, source, boundary, revision) {
        // Keep the previous frame visible while a newer revision is read. Identity gates below
        // prevent retaining it across account/media changes.
        val uri = withContext(Dispatchers.IO) { store.find(boundary, source) }
        value = uri?.let { ThumbnailArtwork(boundary, source, it) }
    }
    return result?.takeIf { it.boundary == boundary && it.source == source }?.uri.orEmpty()
}

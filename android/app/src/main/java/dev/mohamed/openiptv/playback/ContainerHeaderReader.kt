package dev.mohamed.openiptv.playback

import android.content.Context
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.MetadataRetriever
import androidx.media3.exoplayer.source.TrackGroupArray
import com.google.common.util.concurrent.MoreExecutors
import dev.mohamed.openiptv.domain.ContainerTrack
import dev.mohamed.openiptv.domain.MeasuredTracks
import dev.mohamed.openiptv.domain.PlaybackSpec
import dev.mohamed.openiptv.domain.measuredTracks
import java.util.concurrent.ExecutionException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Reads one copy's container header with Media3's MetadataRetriever: the track list only, with
 * no frames decoded and no player. It uses playback's request headers and redirect handling.
 * Cancelling the caller closes the retriever, which stops its connection, so the provider's single
 * connection per account is free again at once.
 */
internal class ContainerHeaderReader(
    private val context: Context,
    private val mediaSourceFactory: () -> androidx.media3.exoplayer.source.MediaSource.Factory = {
        PlayerFactory.headerReadMediaSourceFactory(context)
    },
) {
    @OptIn(UnstableApi::class)
    suspend fun read(spec: PlaybackSpec): MeasuredTracks = withContext(Dispatchers.Main.immediate) {
        val retriever = MetadataRetriever.Builder(context.applicationContext, spec.toMediaItem())
            .setMediaSourceFactory(mediaSourceFactory())
            .build()
        try {
            val future = retriever.retrieveTrackGroups()
            suspendCancellableCoroutine { continuation ->
                continuation.invokeOnCancellation {
                    future.cancel(true)
                    runCatching { retriever.close() }
                }
                future.addListener({
                    try {
                        continuation.resume(future.get().containerTracks().measuredTracks())
                    } catch (error: ExecutionException) {
                        continuation.resumeWithException(error.cause ?: error)
                    } catch (error: Exception) {
                        continuation.resumeWithException(error)
                    }
                }, MoreExecutors.directExecutor())
            }
        } finally {
            runCatching { retriever.close() }
        }
    }
}

/** Every track the container lists, in group order, as the measurement rules expect. */
@OptIn(UnstableApi::class)
internal fun TrackGroupArray.containerTracks(): List<ContainerTrack> = (0 until length).flatMap { index ->
    val group = get(index)
    (0 until group.length).map { track -> group.getFormat(track).containerTrack(group.type) }
}

@OptIn(UnstableApi::class)
internal fun Format.containerTrack(trackType: Int): ContainerTrack = ContainerTrack(
    kind = when (trackType) {
        C.TRACK_TYPE_VIDEO -> ContainerTrack.Kind.VIDEO
        C.TRACK_TYPE_AUDIO -> ContainerTrack.Kind.AUDIO
        C.TRACK_TYPE_TEXT -> ContainerTrack.Kind.TEXT
        else -> ContainerTrack.Kind.OTHER
    },
    language = language,
    width = width.coerceAtLeast(0),
    height = height.coerceAtLeast(0),
    default = selectionFlags and C.SELECTION_FLAG_DEFAULT != 0,
    forced = selectionFlags and C.SELECTION_FLAG_FORCED != 0,
)

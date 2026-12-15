package dev.mohamed.openiptv.playback

import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.core.net.toUri
import dev.mohamed.openiptv.domain.PlaybackSpec

fun launchExternalPlayer(context: Context, spec: PlaybackSpec): Boolean {
    val headers = spec.externalPlaybackRequestHeaders()
    val streamIntent = Intent(Intent.ACTION_VIEW).apply {
        setDataAndType(spec.uri.toUri(), spec.mimeType ?: "video/*")
        putExtra(Intent.EXTRA_TITLE, spec.title)
        if (headers.isNotEmpty()) {
            putExtra("android.media.intent.extra.HTTP_HEADERS", Bundle().apply {
                headers.forEach { (key, value) -> putString(key, value) }
            })
        }
    }
    return runCatching {
        context.startActivity(Intent.createChooser(streamIntent, "Open stream with").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        true
    }.getOrDefault(false)
}

internal fun PlaybackSpec.externalPlaybackRequestHeaders(): Map<String, String> =
    playbackRequestHeaders()

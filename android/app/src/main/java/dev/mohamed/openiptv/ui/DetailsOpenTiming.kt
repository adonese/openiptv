package dev.mohamed.openiptv.ui

import android.os.SystemClock
import dev.mohamed.openiptv.BuildConfig

/**
 * Debug-only Details open timing for paired before/after comparisons on an emulator: from the
 * open request to the first frame drawn after the complete episode list was composed. It logs
 * no title, id or provider data, and release-like builds never record anything.
 */
internal object DetailsOpenTiming {
    @Volatile private var pending: Pair<String, Long>? = null

    fun markRequested(mediaId: String) {
        if (!BuildConfig.DEBUG) return
        pending = mediaId to SystemClock.elapsedRealtime()
    }

    fun reportFirstCompleteFrame(mediaId: String, episodeCount: Int) {
        if (!BuildConfig.DEBUG) return
        val (requested, startedAt) = pending ?: return
        if (requested != mediaId) return
        pending = null
        runCatching {
            android.util.Log.i(
                "DetailsTiming",
                "episodes=$episodeCount firstCompleteFrameMs=${SystemClock.elapsedRealtime() - startedAt}",
            )
        }
    }
}

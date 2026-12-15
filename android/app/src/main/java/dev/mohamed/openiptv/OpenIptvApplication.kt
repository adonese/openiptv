package dev.mohamed.openiptv

import android.app.Application
import android.content.Context
import coil3.ImageLoader
import coil3.SingletonImageLoader
import coil3.bitmapFactoryMaxParallelism
import coil3.memory.MemoryCache
import coil3.request.allowRgb565
import dev.mohamed.openiptv.recording.NotificationChannels

class OpenIptvApplication : Application(), SingletonImageLoader.Factory {
    val container: AppContainer by lazy { AppContainer(this) }

    override fun newImageLoader(context: Context): ImageLoader =
        ImageLoader.Builder(context)
            .bitmapFactoryMaxParallelism(2)
            .allowRgb565(false)
            // The Fire TV reports a large enough memory class for Coil's percentage-based
            // default to retain far more browse art than its 1.7 GB physical RAM can sustain.
            // Four visible cards plus a small look-ahead fit comfortably inside this ceiling.
            .memoryCache {
                MemoryCache.Builder()
                    .maxSizeBytes(24L * 1024L * 1024L)
                    .build()
            }
            .build()

    override fun onCreate() {
        super.onCreate()
        NotificationChannels.create(this)
    }
}

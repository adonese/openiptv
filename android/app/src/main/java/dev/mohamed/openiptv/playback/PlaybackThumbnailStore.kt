package dev.mohamed.openiptv.playback

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import dev.mohamed.openiptv.data.PersonalizationBoundary
import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.PlaybackProgressSourceSnapshot
import dev.mohamed.openiptv.domain.compatiblePlaybackProgressSnapshots
import java.io.File
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject

/** Local, disposable viewing frames. No stream URLs or credentials enter this cache. */
internal class PlaybackThumbnailStore(
    private val directory: File,
    private val currentBoundary: () -> PersonalizationBoundary,
    private val maxBytes: Long = 128L * 1024 * 1024,
    private val maxEntries: Int = 256,
) {
    private val writer = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Mutex()
    private val pendingWrite = AtomicBoolean(false)
    private val mutableRevision = MutableStateFlow(0L)
    val revision = mutableRevision.asStateFlow()

    /** Takes ownership of bitmap, including when this write is rejected. */
    fun enqueue(boundary: PersonalizationBoundary, source: PlaybackProgressSourceSnapshot, positionMs: Long, bitmap: Bitmap) {
        if (!pendingWrite.compareAndSet(false, true)) { bitmap.recycle(); return }
        writer.launch {
            try { save(boundary, source, positionMs, bitmap) }
            finally { bitmap.recycle(); pendingWrite.set(false) }
        }
    }

    suspend fun save(boundary: PersonalizationBoundary, source: PlaybackProgressSourceSnapshot, positionMs: Long, bitmap: Bitmap): Boolean = lock.withLock {
        if (boundary != currentBoundary() || positionMs < 0 || !usableThumbnail(bitmap)) return@withLock false
        if (source.mediaType !in setOf(ContentType.MOVIE, ContentType.EPISODE)) return@withLock false
        directory.mkdirs()
        val key = thumbnailCacheKey(boundary.namespace, source)
        val image = File(directory, "$key-${UUID.randomUUID()}.jpg")
        val index = File(directory, "$key.json")
        val pending = File(directory, "$key.pending")
        try {
            image.outputStream().buffered().use { if (!bitmap.compress(Bitmap.CompressFormat.JPEG, 92, it)) return@withLock false }
            if (boundary != currentBoundary()) return@withLock false
            val metadata = JSONObject().put("image", image.name).put("positionMs", positionMs)
                .put("width", bitmap.width).put("height", bitmap.height).put("source", source.toThumbnailJson())
            pending.writeText(metadata.toString())
            if (boundary != currentBoundary() || !pending.renameTo(index)) return@withLock false
            directory.listFiles()?.filter { it.name.startsWith("$key-") && it != image }?.forEach(File::delete)
            prune()
            mutableRevision.update { it + 1 }
            true
        } catch (_: Exception) {
            false
        } finally {
            pending.delete()
            val committed = runCatching { JSONObject(index.readText()).optString("image") == image.name }.getOrDefault(false)
            if (!committed) image.delete()
        }
    }

    /** Call on IO. The UI also gates results against its current account and media identity. */
    suspend fun find(boundary: PersonalizationBoundary, source: PlaybackProgressSourceSnapshot): String? = lock.withLock {
        if (boundary != currentBoundary()) return@withLock null
        val key = thumbnailCacheKey(boundary.namespace, source)
        val index = File(directory, "$key.json")
        runCatching {
            val metadata = JSONObject(index.readText())
            if (!compatiblePlaybackProgressSnapshots(metadata.getJSONObject("source").thumbnailSource(), source)) return@withLock null
            val name = metadata.getString("image")
            if (!name.startsWith("$key-") || name.contains('/') || name.contains('\\')) return@withLock null
            val image = File(directory, name)
            val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(image.path, options)
            if (options.outWidth <= 0 || options.outHeight <= 0 || boundary != currentBoundary()) return@withLock null
            index.setLastModified(System.currentTimeMillis())
            image.toURI().toString()
        }.getOrNull()
    }

    private fun prune() {
        val indices = directory.listFiles()?.filter { it.extension == "json" }?.sortedByDescending(File::lastModified).orEmpty()
        var bytes = 0L
        val retained = mutableSetOf<String>()
        indices.forEachIndexed { i, index ->
            val name = runCatching { JSONObject(index.readText()).getString("image") }.getOrNull()
            val image = name?.takeIf { '/' !in it && '\\' !in it }?.let { File(directory, it) }
            val length = image?.length() ?: 0L
            if (i >= maxEntries || length == 0L || bytes + length > maxBytes) {
                index.delete(); image?.delete()
            } else { bytes += length; retained += image!!.name }
        }
        directory.listFiles()?.filter { it.extension == "jpg" && it.name !in retained }?.forEach(File::delete)
    }
}

internal fun thumbnailCacheKey(namespace: String, source: PlaybackProgressSourceSnapshot): String =
    MessageDigest.getInstance("SHA-256").digest("$namespace\u0000${source.providerId}\u0000${source.mediaId}".toByteArray())
        .joinToString("") { "%02x".format(it) }

internal fun usableThumbnail(bitmap: Bitmap): Boolean {
    if (bitmap.isRecycled || bitmap.width < 160 || bitmap.height < 90) return false
    var min = 255; var max = 0; var sum = 0
    // Reject blank decoder output and fades while retaining dark scenes with useful detail.
    for (y in 1..8) for (x in 1..12) {
        val pixel = bitmap.getPixel(x * (bitmap.width - 1) / 13, y * (bitmap.height - 1) / 9)
        val luma = (((pixel shr 16) and 255) * 3 + ((pixel shr 8) and 255) * 6 + (pixel and 255)) / 10
        min = minOf(min, luma); max = maxOf(max, luma); sum += luma
    }
    return max - min >= 12 && sum / 96 >= 8
}

private fun PlaybackProgressSourceSnapshot.toThumbnailJson() = JSONObject()
    .put("mediaId", mediaId).put("providerId", providerId).put("rootMediaId", rootMediaId)
    .put("type", mediaType.name).put("title", canonicalTitle).put("year", year)
    .put("ids", JSONObject(externalIds)).put("season", seasonNumber).put("episode", episodeNumber)
    .put("providerRevision", providerConfigurationRevision)

private fun JSONObject.thumbnailSource() = PlaybackProgressSourceSnapshot(
    mediaId = getString("mediaId"), providerId = getLong("providerId"), rootMediaId = getString("rootMediaId"),
    mediaType = ContentType.valueOf(getString("type")), canonicalTitle = getString("title"),
    year = if (has("year")) getInt("year") else null,
    externalIds = getJSONObject("ids").let { ids -> ids.keys().asSequence().associateWith(ids::getString) },
    seasonNumber = if (has("season")) getInt("season") else null,
    episodeNumber = if (has("episode")) getInt("episode") else null,
    providerConfigurationRevision = if (has("providerRevision")) getLong("providerRevision") else null,
)

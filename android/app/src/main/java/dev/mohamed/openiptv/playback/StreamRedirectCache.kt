@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package dev.mohamed.openiptv.playback

import android.net.Uri
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import dev.mohamed.openiptv.domain.isLiveOffAirRedirect
import dev.mohamed.openiptv.domain.PlaybackSpec
import java.io.IOException
import java.io.InterruptedIOException
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.net.URI
import java.util.Locale
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request

/** An in-memory authorization context; never persist or log its URL or headers. */
internal data class StreamRedirectKey(
    val url: String,
    val headers: Map<String, String> = emptyMap(),
    val accountNamespace: String = "",
    val accountEpoch: Long = -1L,
    val providerId: Long? = null,
    val providerConfigurationRevision: Long? = null,
    val mediaId: String = "",
) {
    override fun toString(): String = "StreamRedirectKey(redacted)"
}

/** Unscoped previews/multiview must use upstream authorization on every open. */
internal fun PlaybackSpec?.canReuseStreamRedirect(): Boolean =
    this != null && progressAccountNamespace.isNotBlank() && progressAccountEpoch >= 0L &&
        progressSourceSnapshot?.providerConfigurationRevision != null

/** Match Media3's effective header precedence, including its default user agent. */
internal fun streamRedirectKey(
    url: String,
    spec: PlaybackSpec?,
    vararg headerLayers: Map<String, String>,
): StreamRedirectKey {
    val headers = buildMap {
        put("user-agent", StreamRedirectPrewarmer.DEFAULT_USER_AGENT)
        headerLayers.forEach { layer ->
            layer.forEach { (name, value) -> put(name.lowercase(Locale.ROOT), value) }
        }
        put("accept-encoding", "identity")
    }
    return StreamRedirectKey(
        url = url, headers = headers,
        accountNamespace = spec?.progressAccountNamespace.orEmpty(),
        accountEpoch = spec?.progressAccountEpoch ?: -1L,
        providerId = spec?.progressSourceSnapshot?.providerId,
        providerConfigurationRevision = spec?.progressSourceSnapshot?.providerConfigurationRevision,
        mediaId = spec?.mediaId.orEmpty(),
    )
}

/** Remembers reusable redirect targets within the exact playback authorization context. */
internal class StreamRedirectCache(
    private val ttlMs: Long = DEFAULT_TTL_MS,
    private val maxEntries: Int = DEFAULT_MAX_ENTRIES,
    private val nowMs: () -> Long = { System.nanoTime() / 1_000_000L },
) {
    private class Entry(val target: String, val storedAtMs: Long)
    internal class Resolution internal constructor(val key: StreamRedirectKey, val startedAtMs: Long)

    private val lock = ReentrantLock()
    private val changed = lock.newCondition()
    private val targets = object : LinkedHashMap<StreamRedirectKey, Entry>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<StreamRedirectKey, Entry>?): Boolean = size > maxEntries
    }
    private val resolving = mutableMapOf<StreamRedirectKey, Resolution>()
    private val redirectingOrigins = object : LinkedHashMap<String, Long>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Long>?): Boolean = size > maxEntries
    }

    /** Origins alone may be persisted; paths, query strings and user info never are. */
    @Volatile
    var onRedirectingOriginLearned: ((String) -> Unit)? = null

    fun seedRedirectingOrigins(origins: Collection<String>) {
        if (origins.isEmpty()) return
        lock.withLock {
            val now = nowMs()
            origins.take(maxEntries).forEach { origin -> redirectingOrigins.getOrPut(origin) { now } }
        }
    }

    fun target(key: StreamRedirectKey): String? = lock.withLock { freshTargetLocked(key) }

    fun remember(key: StreamRedirectKey, targetUrl: String) {
        if (!cacheableRedirect(key, targetUrl)) return
        val learned = lock.withLock {
            // A real successful open supersedes any still-running speculative probe.
            resolving.remove(key)
            rememberLocked(key, targetUrl)
        }
        if (learned) originOf(key.url)?.let { onRedirectingOriginLearned?.invoke(it) }
    }

    private fun rememberLocked(key: StreamRedirectKey, targetUrl: String): Boolean {
        val now = nowMs()
        targets[key] = Entry(targetUrl, now)
        val origin = originOf(key.url)
        val known = origin != null && redirectingOrigins.containsKey(origin)
        origin?.let { redirectingOrigins[it] = now }
        changed.signalAll()
        return origin != null && !known
    }

    fun forget(key: StreamRedirectKey, targetUrl: String) = lock.withLock {
        if (targets[key]?.target == targetUrl) targets.remove(key)
    }

    /** A handle owns one resolution; a late completion cannot replace its successor. */
    fun beginResolution(key: StreamRedirectKey): Resolution? {
        if (!isRedirectCacheable(key.url)) return null
        val origin = originOf(key.url) ?: return null
        return lock.withLock {
            val now = nowMs()
            val knownRedirecting = redirectingOrigins[origin]?.let { now - it in 0 until ORIGIN_MEMORY_MS } == true
            if (!knownRedirecting || freshTargetLocked(key) != null) return@withLock null
            val started = resolving[key]?.startedAtMs
            if (started != null && now - started in 0 until MAX_RESOLUTION_WAIT_MS) return@withLock null
            Resolution(key, now).also { resolving[key] = it }
        }
    }

    fun finishResolution(resolution: Resolution, targetUrl: String?) {
        val key = resolution.key
        val learned = lock.withLock {
            if (resolving[key] !== resolution) return
            resolving.remove(key)
            changed.signalAll()
            if (targetUrl != null && cacheableRedirect(key, targetUrl)) rememberLocked(key, targetUrl) else false
        }
        if (learned) originOf(key.url)?.let { onRedirectingOriginLearned?.invoke(it) }
    }

    @Throws(InterruptedIOException::class)
    fun awaitTarget(key: StreamRedirectKey): String? = lock.withLock {
        var target = freshTargetLocked(key)
        var started = resolving[key]?.startedAtMs
        while (target == null && started != null) {
            val remainingMs = started + MAX_RESOLUTION_WAIT_MS - nowMs()
            if (remainingMs <= 0) break
            try {
                changed.await(remainingMs, TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                throw InterruptedIOException("Stream redirect wait cancelled")
            }
            target = freshTargetLocked(key)
            started = resolving[key]?.startedAtMs
        }
        target
    }

    private fun freshTargetLocked(key: StreamRedirectKey): String? {
        val entry = targets[key] ?: return null
        val age = nowMs() - entry.storedAtMs
        if (age in 0 until ttlMs) return entry.target
        targets.remove(key)
        return null
    }

    // A live channel's "nothing on" clip must not be replayed once its event starts.
    private fun cacheableRedirect(key: StreamRedirectKey, targetUrl: String): Boolean =
        isRedirectCacheable(key.url) && isRedirectCacheable(targetUrl) && key.url != targetUrl &&
            !isLiveOffAirRedirect(key.url, targetUrl)

    companion object {
        /** A measured provider target survived five minutes but failed at ten; retain for four. */
        const val DEFAULT_TTL_MS = 4 * 60 * 1_000L
        const val DEFAULT_MAX_ENTRIES = 32
        const val MAX_RESOLUTION_WAIT_MS = 2_000L
        private const val ORIGIN_MEMORY_MS = 6 * 60 * 60 * 1_000L
        val shared = StreamRedirectCache()
    }
}

/** One HTTP open of the same request (range, headers) against a given URL. */
internal interface RedirectOpenAttempt {
    @Throws(IOException::class)
    fun open(url: String): Long

    /** Final URL of the last successful [open], after the upstream followed any redirects. */
    fun resolvedUrl(): String?

    /** Releases a failed attempt before the next one. */
    fun abandon()
}

/**
 * Opens [StreamRedirectKey.url] through a remembered target when available, falling back to
 * the original URL (and its normal redirect) if that target fails for any reason other than
 * cancellation. Successful redirects are remembered for later opens.
 */
@Throws(IOException::class)
internal fun StreamRedirectCache.openWithRedirectReuse(key: StreamRedirectKey, attempt: RedirectOpenAttempt): Long {
    val originalUrl = key.url
    if (!isRedirectCacheable(originalUrl)) return attempt.open(originalUrl)
    val target = target(key) ?: awaitTarget(key)
    if (target != null) {
        try {
            return attempt.open(target)
        } catch (error: IOException) {
            if (error.isPlaybackCancellation()) throw error
            forget(key, target)
            attempt.abandon()
        }
    }
    val length = attempt.open(originalUrl)
    attempt.resolvedUrl()?.let { remember(key, it) }
    return length
}

/**
 * Headers Media3's progressive loader puts on a request by itself: `Icy-MetaData` on every open,
 * and `If-Range` with the last response's ETag when it reopens within one load (the Cues, the
 * seek back). Neither authorizes anything and the prewarmer cannot know them, so the key leaves
 * them out; the request itself still carries them.
 */
private val MEDIA3_PER_REQUEST_HEADERS = setOf("icy-metadata", "if-range")

/** Media3 adapter: the redirect decision lives in [openWithRedirectReuse]. */
internal class RedirectReusingHttpDataSource(
    private val upstream: HttpDataSource,
    private val defaultHeaders: Map<String, String>,
    private val spec: PlaybackSpec?,
    private val cache: StreamRedirectCache = StreamRedirectCache.shared,
) : HttpDataSource by upstream {
    private val requestProperties = mutableMapOf<String, String>()

    override fun setRequestProperty(name: String, value: String) {
        upstream.setRequestProperty(name, value)
        requestProperties[name] = value
    }

    override fun clearRequestProperty(name: String) {
        upstream.clearRequestProperty(name)
        requestProperties.remove(name)
    }

    override fun clearAllRequestProperties() {
        upstream.clearAllRequestProperties()
        requestProperties.clear()
    }

    override fun open(dataSpec: DataSpec): Long {
        if (dataSpec.httpMethod != DataSpec.HTTP_METHOD_GET || !spec.canReuseStreamRedirect()) return upstream.open(dataSpec)
        val requestHeaders = dataSpec.httpRequestHeaders.filterKeys { it.lowercase(Locale.ROOT) !in MEDIA3_PER_REQUEST_HEADERS }
        val key = streamRedirectKey(dataSpec.uri.toString(), spec, defaultHeaders, requestProperties, requestHeaders)
        return cache.openWithRedirectReuse(key, object : RedirectOpenAttempt {
            override fun open(url: String): Long =
                upstream.open(if (url == dataSpec.uri.toString()) dataSpec else dataSpec.withUri(Uri.parse(url)))

            override fun resolvedUrl(): String? = upstream.uri?.toString()

            override fun abandon() {
                try {
                    upstream.close()
                } catch (_: IOException) {
                }
            }
        })
    }
}

/**
 * Whether openPlayer resolves the redirect while the player starts: HLS only. The probe starts a
 * few hundred ms before a progressive first open, which would then wait up to
 * [StreamRedirectCache.MAX_RESOLUTION_WAIT_MS] for it and, when the redirector is slow, still pay
 * the redirector itself. A target stored earlier (the credits card's, a reopen's) needs no probe.
 */
internal fun prewarmsRedirectAtOpen(playsAsHls: Boolean, livePreviewPending: Boolean): Boolean =
    playsAsHls && !livePreviewPending

/**
 * Resolves a stream's redirect off the main thread ahead of its first open: when an HLS play
 * starts (in parallel with route composition, playback-service creation and controller
 * connection) and when the credits card announces the next episode. It never follows the
 * redirect and never reads a body; it only runs for origins already observed redirecting.
 */
internal class StreamRedirectPrewarmer(
    private val client: Call.Factory,
    private val cache: StreamRedirectCache = StreamRedirectCache.shared,
    private val executor: Executor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "StreamRedirectPrewarm").apply { isDaemon = true }
    },
    private val resolveHost: (String) -> Unit = { host -> InetAddress.getAllByName(host) },
) {
    private class Probe(val key: StreamRedirectKey) {
        var cancelled = false
        var resolution: StreamRedirectCache.Resolution? = null
        var call: Call? = null
    }

    private val guard = Any()
    private var active: Probe? = null
    private var pending: Probe? = null
    private var workerScheduled = false

    /** At most one active probe and one latest pending selection; no per-selection executor queue. */
    fun prewarm(spec: PlaybackSpec) {
        if (!spec.canReuseStreamRedirect()) {
            cancel()
            return
        }
        val probe = Probe(streamRedirectKey(spec.uri, spec, spec.playbackRequestHeaders()))
        val schedule = synchronized(guard) {
            cancelLocked(active)
            cancelLocked(pending)
            pending = probe
            if (workerScheduled) false else {
                workerScheduled = true
                true
            }
        }
        if (!schedule) return
        try {
            executor.execute(::drain)
        } catch (_: RuntimeException) {
            synchronized(guard) {
                cancelLocked(pending)
                pending = null
                workerScheduled = false
            }
        }
    }

    /** Called for playback/route cancellation and account teardown, including while connecting. */
    fun cancel() = synchronized(guard) {
        cancelLocked(active)
        cancelLocked(pending)
        pending = null
    }

    private fun cancelLocked(probe: Probe?) {
        if (probe == null || probe.cancelled) return
        probe.cancelled = true
        probe.call?.cancel()
        probe.resolution?.let { cache.finishResolution(it, null) }
    }

    private fun drain() {
        while (true) {
            val probe = synchronized(guard) {
                val next = pending
                if (next == null) {
                    workerScheduled = false
                    return
                }
                pending = null
                active = next
                next
            }
            try {
                resolve(probe)
            } finally {
                synchronized(guard) { if (active === probe) active = null }
            }
        }
    }

    private fun resolve(probe: Probe) {
        // Queued work is not joinable. If an obsolete HTTP/DNS operation is still unwinding,
        // the current player goes directly to its provider without a two-second queue penalty.
        val resolution = synchronized(guard) {
            if (probe.cancelled) return
            cache.beginResolution(probe.key)?.also { probe.resolution = it }
        } ?: return // A normal playback open may already have populated this target.
        val url = probe.key.url
        var target: String? = null
        try {
            val request = Request.Builder().url(url).get().apply {
                probe.key.headers.forEach { (name, value) -> header(name, value) }
            }.build()
            val call = client.newCall(request)
            synchronized(guard) {
                if (probe.cancelled) {
                    call.cancel()
                    return
                }
                probe.call = call
            }
            call.execute().use { response ->
                if (response.isRedirect) target = redirectTarget(url, response.header("Location"))
            }
        } catch (_: Exception) {
            // Playback follows the redirect itself.
        } finally {
            synchronized(guard) {
                cache.finishResolution(resolution, target.takeUnless { probe.cancelled })
                probe.call = null
                probe.resolution = null
            }
        }
        val warmHost = synchronized(guard) { target.takeUnless { probe.cancelled }?.let(::hostOf) }
        warmHost?.let { host -> runCatching { resolveHost(host) } }
    }

    companion object {
        const val DEFAULT_USER_AGENT = "OpenIPTV/0.1 Android"

        /** A client that reports redirects instead of following them and never caches. */
        fun redirectProbeClient(base: OkHttpClient): OkHttpClient = base.newBuilder()
            .cache(null)
            .followRedirects(false)
            .followSslRedirects(false)
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(5, TimeUnit.SECONDS)
            .callTimeout(6, TimeUnit.SECONDS)
            .build()
    }
}

internal fun isRedirectCacheable(url: String): Boolean =
    url.startsWith("http://", ignoreCase = true) || url.startsWith("https://", ignoreCase = true)

/** Absolute redirect target for a Location header, or null when it is missing or not HTTP(S). */
internal fun redirectTarget(requestUrl: String, location: String?): String? {
    val value = location?.trim()?.takeIf(String::isNotEmpty) ?: return null
    return try {
        URI(requestUrl).resolve(value).toString().takeIf(::isRedirectCacheable)
    } catch (_: Exception) {
        null
    }
}

/** scheme://host[:port]; user info is never part of an origin key (it can carry credentials). */
internal fun originOf(url: String): String? = try {
    URI(url).let { uri ->
        val scheme = uri.scheme?.lowercase() ?: return@let null
        val host = uri.host?.lowercase()?.takeIf(String::isNotBlank) ?: return@let null
        if (uri.port >= 0) "$scheme://$host:${uri.port}" else "$scheme://$host"
    }
} catch (_: Exception) {
    null
}

private fun hostOf(url: String): String? = try {
    URI(url).host?.takeIf(String::isNotBlank)
} catch (_: Exception) {
    null
}

/** Loader cancellation (thread interrupt) rather than a provider/network failure. */
internal fun IOException.isPlaybackCancellation(): Boolean {
    if (Thread.currentThread().isInterrupted) return true
    val causes = generateSequence<Throwable>(this) { it.cause }.take(8).toList()
    return causes.none { it is SocketTimeoutException } && causes.any { it is InterruptedIOException }
}

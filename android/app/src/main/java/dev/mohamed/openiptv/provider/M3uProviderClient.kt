package dev.mohamed.openiptv.provider

import android.content.Context
import android.net.Uri
import dev.mohamed.openiptv.core.M3U_ENTRY_HEADER_KEYS_METADATA
import dev.mohamed.openiptv.core.M3uParser
import dev.mohamed.openiptv.core.UrlTools
import dev.mohamed.openiptv.core.XmlTvParser
import dev.mohamed.openiptv.domain.CatalogBundle
import dev.mohamed.openiptv.domain.MediaEntry
import dev.mohamed.openiptv.domain.PlaybackSpec
import dev.mohamed.openiptv.domain.Program
import dev.mohamed.openiptv.domain.ProviderProfile
import dev.mohamed.openiptv.domain.ProviderSecrets
import dev.mohamed.openiptv.domain.ProviderValidation
import dev.mohamed.openiptv.domain.SeriesDetails
import dev.mohamed.openiptv.network.HttpClient
import dev.mohamed.openiptv.network.ProviderRequestScope
import java.io.InputStream
import java.io.InputStreamReader
import java.util.zip.GZIPInputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

class M3uProviderClient(
    private val context: Context,
    private val profile: ProviderProfile,
    private val secrets: ProviderSecrets,
    private val http: HttpClient,
    private val epgOffsetMinutes: Int,
    private val requestScope: ProviderRequestScope? = null,
) : StreamingProviderClient {
    override suspend fun validate(): ProviderValidation = runCatching {
        val hasPlayableEntry = openPlaylist { stream, _ -> M3uParser().hasPlayableEntry(InputStreamReader(stream)) }
        require(hasPlayableEntry) { "The playlist did not contain playable entries" }
        ProviderValidation(true, "Playlist loaded", "Playable entries found")
    }.getOrElse { ProviderValidation(false, it.message ?: "Unable to load playlist") }

    override suspend fun fetchCatalog(progress: (String, Int, Int) -> Unit): CatalogBundle {
        progress("Downloading playlist", 0, 1)
        val parsed = openPlaylist { stream, source -> M3uParser().parse(profile.id, InputStreamReader(stream), requestHeaders(), source) }
        progress("Parsing playlist", parsed.media.size, parsed.media.size)
        val epgUrl = profile.epgUrl.ifBlank { parsed.epgUrl }
        var epgProgramsAuthoritative = true
        val programs = if (epgUrl.isNotBlank()) {
            progress("Downloading guide", 0, 1)
            try {
                openUrl(epgUrl) { input, _ ->
                    XmlTvParser(profile.id, epgOffsetMinutes).parse(gzipIfNeeded(input))
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                epgProgramsAuthoritative = false
                emptyList()
            }
        } else emptyList()
        progress("Completed", parsed.media.size, parsed.media.size)
        return CatalogBundle(
            parsed.categories,
            parsed.media,
            programs,
            epgProgramsAuthoritative = epgProgramsAuthoritative,
        )
    }

    override suspend fun syncCatalog(
        replaceCatalog: (writeCatalog: CatalogWriter) -> Unit,
        replacePrograms: (writeProgram: ((Program) -> Unit) -> Unit) -> Unit,
        progress: (phase: String, current: Int, total: Int) -> Unit,
    ) {
        val syncContext = currentCoroutineContext()
        fun checkCancelled() {
            syncContext.ensureActive()
            if (requestScope != null && http.isScopeCancelled(requestScope)) {
                throw CancellationException("Provider synchronization was cancelled")
            }
        }
        var summary: M3uParser.Summary? = null
        progress("Downloading playlist", 0, 1)
        replaceCatalog { insertCategory, insertMedia ->
            summary = openPlaylist { stream, source ->
                M3uParser().parseStreaming(
                    providerId = profile.id,
                    reader = InputStreamReader(stream),
                    onCategory = insertCategory,
                    onMedia = insertMedia,
                    defaultHeaders = requestHeaders(),
                    baseUrl = source,
                    checkCancelled = ::checkCancelled,
                )
            }
            val mediaCount = requireNotNull(summary).mediaCount
            require(mediaCount > 0) {
                "${profile.type.label} returned no playable channels, movies, or series"
            }
            progress("Parsing playlist", mediaCount, mediaCount)
        }

        val parsed = requireNotNull(summary)
        val epgUrl = profile.epgUrl.ifBlank { parsed.epgUrl }
        if (epgUrl.isBlank()) {
            replacePrograms { }
        } else {
            progress("Downloading guide", 0, 1)
            try {
                replacePrograms { insertProgram ->
                    try {
                        openUrl(epgUrl) { input, _ ->
                            XmlTvParser(profile.id, epgOffsetMinutes).parse(
                                input = gzipIfNeeded(input),
                                checkCancelled = ::checkCancelled,
                                onProgram = { program ->
                                    try {
                                        insertProgram(program)
                                    } catch (cancelled: CancellationException) {
                                        throw cancelled
                                    } catch (error: Exception) {
                                        throw GuideSinkException(error)
                                    }
                                },
                            )
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        checkCancelled()
                        error.causeOfType<CancellationException>()?.let { throw it }
                        error.causeOfType<GuideSinkException>()?.let { sink ->
                            throw sink.cause ?: sink
                        }
                        throw GuideLoadException(error)
                    }
                }
            } catch (error: GuideLoadException) {
                val cause = error.cause
                progress("Guide skipped: ${cause?.message ?: cause?.javaClass?.simpleName ?: "unknown error"}", 0, 0)
            }
        }
        progress("Completed", parsed.mediaCount, parsed.mediaCount)
    }

    override fun supportsProgramArchivePlayback(entry: MediaEntry, program: Program): Boolean =
        entry.isLive && entry.hasCatchup && entry.catchupSource.ifBlank { entry.streamUrl }
            .containsArchivePlaceholder()

    override suspend fun resolvePlayback(entry: MediaEntry, program: Program?): PlaybackSpec {
        if (program != null && !supportsProgramArchivePlayback(entry, program)) programArchiveUnavailable()
        val uri = if (program != null) catchupUrl(entry, program) else entry.streamUrl
        return PlaybackSpec(
            mediaId = entry.id,
            title = entry.name,
            subtitle = program?.title.orEmpty(),
            uri = uri,
            artworkUri = entry.logoUrl,
            mimeType = UrlTools.playbackMimeType(uri, entry.containerExtension),
            headers = m3uPlaybackHeaders(requestHeaders(), entry.headers, entry.m3uEntryHeaderKeys()),
            isLive = program == null && entry.isLive,
            startPositionMs = entry.resumePositionMs,
        )
    }

    override suspend fun seriesDetails(entry: MediaEntry): SeriesDetails? = null

    private fun catchupUrl(entry: MediaEntry, program: Program): String {
        val duration = ((program.endAt - program.startAt).coerceAtLeast(60_000L) / 1_000L)
        val template = entry.catchupSource.ifBlank { entry.streamUrl }
        return template
            .replace("{utc}", (program.startAt / 1_000L).toString())
            .replace("{utcend}", (program.endAt / 1_000L).toString())
            .replace("{start}", (program.startAt / 1_000L).toString())
            .replace("{end}", (program.endAt / 1_000L).toString())
            .replace("{duration}", duration.toString())
    }

    private fun String.containsArchivePlaceholder(): Boolean =
        listOf("{utc}", "{utcend}", "{start}", "{end}", "{duration}").any(::contains)

    private fun requestHeaders(): Map<String, String> = buildMap {
        putAll(secrets.customHeaders)
        if (profile.userAgent.isNotBlank()) put("User-Agent", profile.userAgent)
        if (secrets.username.isNotBlank() || secrets.password.isNotBlank()) {
            val raw = "${secrets.username}:${secrets.password}"
            put("Authorization", "Basic ${android.util.Base64.encodeToString(raw.toByteArray(), android.util.Base64.NO_WRAP)}")
        }
    }

    private fun <T> openPlaylist(block: (InputStream, String) -> T): T {
        val source = profile.playlistUrl.ifBlank { profile.serverUrl }
        require(source.isNotBlank()) { "Playlist URL or file is required" }
        return openUrl(source, block)
    }

    private fun <T> openUrl(source: String, block: (InputStream, String) -> T): T {
        val uri = Uri.parse(source)
        return when (uri.scheme?.lowercase()) {
            "content" -> context.contentResolver.openInputStream(uri)?.use { block(it, "") } ?: error("Unable to open selected file")
            "file" -> java.io.FileInputStream(requireNotNull(uri.path)).use { block(it, source) }
            null, "" -> {
                val file = java.io.File(source)
                require(file.exists()) { "M3U URL must include http://, https://, or select a local file" }
                java.io.FileInputStream(file).use { block(it, file.toURI().toString()) }
            }
            else -> http.response(source, requestHeaders(), requestScope = requestScope).use { response ->
                block(response.body?.byteStream() ?: error("Empty response"), response.request.url.toString())
            }
        }
    }

    private fun gzipIfNeeded(input: InputStream): InputStream {
        val buffered = if (input.markSupported()) input else input.buffered()
        buffered.mark(2)
        val first = buffered.read(); val second = buffered.read(); buffered.reset()
        return if (first == 0x1f && second == 0x8b) GZIPInputStream(buffered) else buffered
    }

}

private class GuideLoadException(cause: Exception) : RuntimeException(cause)
private class GuideSinkException(cause: Exception) : RuntimeException(cause)

private inline fun <reified T : Throwable> Throwable.causeOfType(): T? {
    var current: Throwable? = this
    while (current != null) {
        if (current is T) return current
        current = current.cause
    }
    return null
}

internal fun m3uPlaybackHeaders(
    providerHeaders: Map<String, String>,
    entryHeaders: Map<String, String>,
    entrySpecificHeaderKeys: Set<String>? = null,
): Map<String, String> {
    val explicitKeys = entrySpecificHeaderKeys.orEmpty().map { it.lowercase() }.toSet()
    val providerKeyByLowercase = providerHeaders.keys.associateBy { it.lowercase() }
    return buildMap {
        putAll(providerHeaders)
        entryHeaders.forEach { (key, value) ->
            val lowerKey = key.lowercase()
            val providerKey = providerKeyByLowercase[lowerKey]
            when {
                providerKey == null -> put(key, value)
                lowerKey in explicitKeys -> put(providerKey, value)
            }
        }
    }
}

private fun MediaEntry.m3uEntryHeaderKeys(): Set<String>? =
    metadata[M3U_ENTRY_HEADER_KEYS_METADATA]
        ?.split(',')
        ?.map(String::trim)
        ?.filter(String::isNotBlank)
        ?.toSet()

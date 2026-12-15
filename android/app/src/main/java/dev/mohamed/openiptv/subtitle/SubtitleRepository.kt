package dev.mohamed.openiptv.subtitle

import dev.mohamed.openiptv.account.StaleAccountGenerationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap
import java.util.Collections
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

class SubtitleRepository internal constructor(
    private val credentialStore: SubtitleCredentialStore,
    private val client: OpenSubtitlesClient,
    private val cache: SubtitleCache,
    private val selectionStore: SubtitleSelectionStore,
    private val preferenceStore: SubtitlePreferenceStore,
    private val semanticRestoreDownload: (suspend (SubtitleSearchResult) -> SubtitleDownloadArtifact)? = null,
    private val adoptedPreferenceSink: (SubtitlePreference, () -> Boolean) -> Boolean = { _, _ -> false },
    private val seriesOnlineStore: SeriesOnlineSubtitleStore? = null,
    private val automaticSelections: SubtitleSelectionStore? = null,
    private val translationService: SubtitleTranslationService? = null,
    private val translationPollIntervalMs: Long = TRANSLATION_POLL_INTERVAL_MS,
    private val translationMaxPolls: Int = TRANSLATION_MAX_POLLS,
    private val liveTranslationMarkers: LiveTranslationMarkerStore? = null,
    /** Other versions (same work, season and episode) of a movie, series or episode media id. */
    versionPeers: (String) -> List<String> = { emptyList() },
    private val elapsedRealtimeMs: () -> Long = { System.nanoTime() / 1_000_000L },
) {
    /**
     * OpenSubtitles accounts have a daily download quota (20 on a free account). Background
     * next-episode preparation can use up to three downloads per episode, so it stops once the
     * account is down to [PREPARATION_DOWNLOAD_RESERVE], leaving the rest for the viewer's own picks.
     */
    private val preparationQuota = SubtitlePreparationQuota(elapsedRealtimeMs)
    private val legacyAdoptionScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val pendingLegacyAdoptions = Collections.newSetFromMap(
        ConcurrentHashMap<Pair<String, String>, Boolean>(),
    )
    private val syncedSelectionRestoreMutex = Mutex()
    private val versionFollower = SubtitleVersionFollower(
        preferences = preferenceStore,
        selections = selectionStore,
        cache = cache,
        seriesPolicies = seriesOnlineStore,
        liveMarkers = liveTranslationMarkers,
        versions = versionPeers,
    )
    private val automaticDownloader = AutomaticEpisodeSubtitleDownloader(
        isCurrent = ::isAutomaticRequestCurrent,
        cached = { request ->
            withContext(Dispatchers.IO) {
                automaticSelections?.selection(request.cacheId, request.namespace)?.let(cache::restore)
            }
        },
        search = ::search,
        download = ::download,
        save = { request, artifact ->
            withContext(Dispatchers.IO) {
                automaticSelections?.select(request.cacheId, artifact, namespace = request.namespace)
            }
        },
        translate = { request, source, targetLanguage ->
            translate(request.mediaId, request.namespace, source, targetLanguage, request.identity)
        },
        savedTranslation = ::savedEpisodeTranslation,
        downloadsReserved = preparationQuota::reserved,
    )
    val supportedFormats: Set<SubtitleFormat> = setOf(SubtitleFormat.SRT, SubtitleFormat.WEBVTT)

    /** Returns only safe status fields; API keys and passwords never leave this backend. */
    fun configuration(namespace: String = credentialStore.namespace()): SubtitleConfigurationStatus = credentialStore.load(namespace).toStatus()

    /**
     * Saves OpenSubtitles configuration. A blank API key preserves the saved key. A blank password
     * preserves the saved password only when [username] still names the same account.
     */
    fun configure(
        apiKey: String = "",
        username: String = "",
        password: String = "",
        namespace: String = credentialStore.namespace(),
    ): SubtitleConfigurationStatus {
        val current = try {
            credentialStore.load(namespace)
        } catch (error: SubtitleProviderException) {
            if (error.code != SubtitleProviderErrorCode.AUTHENTICATION) throw error
            // A restored backup or invalidated Keystore key must not prevent the user from
            // replacing credentials with a fresh value.
            SubtitleCredentials()
        }
        val cleanUsername = username.trim()
        val effectiveApiKey = apiKey.trim().ifBlank { current.apiKey }
        val effectivePassword = when {
            cleanUsername.isBlank() -> ""
            cleanUsername == current.username && password.isBlank() -> current.password
            else -> password
        }
        validateCredentialField("API key", effectiveApiKey, MAX_API_KEY_LENGTH, required = true)
        validateCredentialField("username", cleanUsername, MAX_USERNAME_LENGTH, required = cleanUsername.isNotBlank())
        validateCredentialField(
            "password",
            effectivePassword,
            MAX_PASSWORD_LENGTH,
            required = cleanUsername.isNotBlank(),
        )
        val updated = SubtitleCredentials(
            apiKey = effectiveApiKey,
            username = cleanUsername,
            password = effectivePassword,
        )
        credentialStore.save(updated, namespace)
        client.invalidateSession()
        return updated.toStatus()
    }

    fun clearConfiguration(namespace: String = credentialStore.namespace()) {
        credentialStore.clear(namespace)
        client.invalidateSession()
    }

    suspend fun search(
        identity: SubtitleMediaIdentity,
        languages: List<String> = emptyList(),
    ): List<SubtitleSearchResult> {
        val namespace = credentialStore.namespace()
        val credentials = withContext(Dispatchers.IO) { credentialStore.load(namespace) }
        requireCurrentCredentialNamespace(namespace)
        return client.search(credentials, identity, languages).also { requireCurrentCredentialNamespace(namespace) }
    }

    /**
     * Downloads [result]. A catalog translation shares its source's file id, so it is fetched from
     * the catalog for [mediaId] and never from OpenSubtitles.
     */
    suspend fun download(
        result: SubtitleSearchResult,
        mediaId: String? = null,
        namespace: String? = null,
    ): SubtitleDownloadArtifact {
        subtitleTranslationId(result.id)?.let { id ->
            return downloadTranslation(id, result.fileId, result.language, result.displayLabel, mediaId, namespace)
        }
        withContext(Dispatchers.IO) { cache.downloaded(result) }?.let { return it }
        val namespace = credentialStore.namespace()
        val credentials = withContext(Dispatchers.IO) { credentialStore.load(namespace) }
        requireCurrentCredentialNamespace(namespace)
        val payload = try {
            client.download(credentials, result)
        } catch (error: SubtitleProviderException) {
            if (error.code == SubtitleProviderErrorCode.QUOTA_EXCEEDED) preparationQuota.record(0)
            throw error
        }
        preparationQuota.record(payload.remainingDownloads)
        requireCurrentCredentialNamespace(namespace)
        return withContext(Dispatchers.IO) {
            requireCurrentCredentialNamespace(namespace)
            cache.store(result, payload.bytes, payload.fileName)
        }
    }

    private suspend fun downloadTranslation(
        translationId: String,
        sourceFileId: Long,
        language: String,
        label: String,
        mediaId: String?,
        namespace: String?,
    ): SubtitleDownloadArtifact {
        withContext(Dispatchers.IO) { cache.storedTranslation(translationId, sourceFileId, language, label) }
            ?.let { return it }
        val service = translationService
        if (service == null || mediaId.isNullOrBlank() || namespace.isNullOrBlank()) {
            throw SubtitleTranslationException(
                SubtitleTranslationErrorCode.UNAVAILABLE,
                "This translated subtitle isn't available on this device.",
            )
        }
        val text = service.content(mediaId, namespace, translationId)
        return withContext(Dispatchers.IO) { cache.storeTranslation(translationId, sourceFileId, language, label, text) }
    }

    /**
     * Has the catalog translate [source] into [targetLanguage] and saves the result on this device.
     * The catalog keeps every finished translation, so a file translated before comes back at once.
     * [onProgress] receives each status while the catalog works; nothing is selected here.
     */
    internal suspend fun translate(
        mediaId: String,
        namespace: String,
        source: SubtitleDownloadArtifact,
        targetLanguage: String,
        identity: SubtitleMediaIdentity?,
        onProgress: (SubtitleTranslation) -> Unit = {},
    ): SubtitleDownloadArtifact {
        val service = translationService ?: throw SubtitleTranslationException(
            SubtitleTranslationErrorCode.UNAVAILABLE,
            "Subtitle translation isn't available.",
        )
        if (source.format != SubtitleFormat.SRT || source.fileId <= 0L || targetLanguage.isBlank()) {
            throw SubtitleTranslationException(SubtitleTranslationErrorCode.UNSUPPORTED, "This subtitle can't be translated.")
        }
        val text = withContext(Dispatchers.IO) { cache.originalText(source) }
        val request = SubtitleTranslationRequest(
            serverMediaId = "",
            targetLanguage = targetLanguage,
            sourceLanguage = source.language,
            sourceSubtitleId = source.resultId,
            sourceFileId = source.fileId,
            sourceLabel = source.label,
            content = text,
            title = identity?.title.orEmpty(),
            seasonNumber = identity?.seasonNumber.takeIf { identity?.type == SubtitleMediaType.EPISODE },
            episodeNumber = identity?.episodeNumber.takeIf { identity?.type == SubtitleMediaType.EPISODE },
        )
        if (request.toJson().toString().toByteArray(Charsets.UTF_8).size > MAX_TRANSLATION_REQUEST_BYTES) {
            throw SubtitleTranslationException(SubtitleTranslationErrorCode.TOO_LARGE, "This subtitle is too long to translate.")
        }
        var translation = service.start(mediaId, namespace, request)
        onProgress(translation)
        var polls = 0
        while (translation.status == SubtitleTranslationStatus.RUNNING) {
            if (++polls > translationMaxPolls) {
                throw SubtitleTranslationException(
                    SubtitleTranslationErrorCode.TIMEOUT,
                    "Translation is taking too long. Try again in a few minutes.",
                )
            }
            delay(translationPollIntervalMs)
            translation = service.status(mediaId, namespace, translation.id)
            onProgress(translation)
        }
        if (translation.status == SubtitleTranslationStatus.FAILED) {
            throw SubtitleTranslationException(
                SubtitleTranslationErrorCode.FAILED,
                translation.error.ifBlank { "Translation didn't work. Try again." },
            )
        }
        val language = translation.targetLanguage.ifBlank { targetLanguage }
        val label = subtitleTranslationLabel(language, translation.sourceLanguage.ifBlank { source.language })
        return downloadTranslation(translation.id, source.fileId, language, label, mediaId, namespace)
    }

    /** Translates a batch of a built-in track's lines; the catalog saves every line it returns. */
    internal suspend fun translateLiveCues(
        mediaId: String,
        namespace: String,
        request: SubtitleCueTranslationRequest,
    ): SubtitleCueTranslations {
        val service = translationService ?: throw SubtitleTranslationException(
            SubtitleTranslationErrorCode.UNAVAILABLE,
            "Subtitle translation isn't available.",
        )
        return service.translateCues(mediaId, namespace, request)
    }

    /** The lines of a built-in track the catalog has already translated. */
    internal suspend fun savedLiveCues(
        mediaId: String,
        namespace: String,
        trackKey: String,
        targetLanguage: String,
    ): SubtitleCueTranslations =
        translationService?.savedCues(mediaId, namespace, trackKey, targetLanguage)
            ?: SubtitleCueTranslations("", emptyList())

    /** The viewer's request to translate this title's (or else its series') built-in track. */
    internal fun liveTranslationMarker(namespace: String, mediaId: String, seriesId: String?): LiveTranslationMarker? =
        liveTranslationMarkers?.marker(namespace, mediaId)
            ?: seriesId?.let { liveTranslationMarkers?.marker(namespace, it) }

    internal fun rememberLiveTranslation(namespace: String, mediaId: String, seriesId: String?, marker: LiveTranslationMarker) {
        liveTranslationMarkers?.remember(namespace, mediaId, marker)
        seriesId?.let { liveTranslationMarkers?.remember(namespace, it, marker) }
    }

    internal fun clearLiveTranslation(namespace: String, mediaId: String, seriesId: String?) {
        liveTranslationMarkers?.clear(namespace, mediaId)
        seriesId?.let { liveTranslationMarkers?.clear(namespace, it) }
    }

    /** Complete translations the catalog saved for [mediaId]; empty when it cannot say. */
    internal suspend fun savedTranslations(
        mediaId: String,
        namespace: String,
        targetLanguage: String,
    ): List<SubtitleTranslation> {
        val service = translationService ?: return emptyList()
        return service.saved(mediaId, namespace, targetLanguage)
            .filter { it.status == SubtitleTranslationStatus.COMPLETE }
    }

    private fun requireCurrentCredentialNamespace(namespace: String) {
        if (credentialStore.namespace() != namespace) throw StaleAccountGenerationException()
    }

    suspend fun downloadAndSelect(
        mediaId: String,
        result: SubtitleSearchResult,
        namespace: String = DEFAULT_SUBTITLE_PREFERENCE_NAMESPACE,
    ): SubtitleDownloadArtifact {
        val artifact = download(result, mediaId, namespace)
        withContext(Dispatchers.IO) { select(mediaId, artifact, namespace) }
        return artifact
    }

    fun selection(
        mediaId: String,
        namespace: String = DEFAULT_SUBTITLE_PREFERENCE_NAMESPACE,
    ): SubtitleSelection? = selectionStore.selection(mediaId, namespace)

    fun select(
        mediaId: String,
        artifact: SubtitleDownloadArtifact,
        namespace: String = DEFAULT_SUBTITLE_PREFERENCE_NAMESPACE,
    ): SubtitleSelection {
        val selection = selectionStore.select(mediaId, artifact, namespace = namespace)
        preferenceStore.selectOpenSubtitles(namespace, mediaId, selection)
        return selection
    }

    suspend fun selectedArtifact(
        mediaId: String,
        namespace: String = DEFAULT_SUBTITLE_PREFERENCE_NAMESPACE,
    ): SubtitleDownloadArtifact? {
        return syncedSelectionRestoreMutex.withLock {
            repeat(MAX_SEMANTIC_RESTORE_ATTEMPTS) {
                val preference = preference(mediaId, namespace)
                    ?.takeIf { it.kind == SubtitlePreferenceKind.OPEN_SUBTITLES }
                    ?: return@withLock null
                val cached = withContext(Dispatchers.IO) {
                    selectionStore.selection(mediaId, namespace)
                        ?.takeIf { it.canReuseFileFor(preference) }
                        ?.let(cache::restore)
                }
                if (cached != null) {
                    val latest = preferenceStore.preference(namespace, mediaId)
                    if (latest == preference) {
                        val reconciled = cached.reconciledWith(preference)
                        val restored = if (reconciled == cached) {
                            cached
                        } else {
                            persistDeviceSelection(mediaId, namespace, reconciled)
                        }
                        if (preferenceStore.preference(namespace, mediaId) == preference) {
                            return@withLock restored
                        }
                    }
                    return@repeat
                }
                val result = preference.openSubtitlesRestoreResult() ?: return@withLock null
                val downloaded = if (subtitleTranslationId(result.id) != null) {
                    download(result, mediaId, namespace)
                } else {
                    semanticRestoreDownload?.invoke(result) ?: download(result)
                }
                val latest = preferenceStore.preference(namespace, mediaId)
                if (latest == preference) {
                    val restored = persistDeviceSelection(
                        mediaId = mediaId,
                        namespace = namespace,
                        artifact = downloaded.reconciledWith(preference),
                    )
                    if (preferenceStore.preference(namespace, mediaId) == preference) {
                        return@withLock restored
                    }
                }
            }
            null
        }
    }

    private suspend fun persistDeviceSelection(
        mediaId: String,
        namespace: String,
        artifact: SubtitleDownloadArtifact,
    ): SubtitleDownloadArtifact {
        // Recreate only the device-local file selection. The synced LWW event is deliberately
        // left untouched so a restore cannot beat a newer choice from another device.
        withContext(Dispatchers.IO) {
            selectionStore.select(
                mediaId = mediaId,
                artifact = artifact,
                delayMs = artifact.delayMs,
                namespace = namespace,
            )
        }
        return artifact
    }

    fun updateDelay(
        mediaId: String,
        delayMs: Long,
        namespace: String = DEFAULT_SUBTITLE_PREFERENCE_NAMESPACE,
    ): SubtitleSelection? {
        val selection = selectionStore.updateDelay(mediaId, delayMs, namespace) ?: return null
        preferenceStore.selectOpenSubtitles(namespace, mediaId, selection)
        return selection
    }

    fun clearSelection(mediaId: String, namespace: String = DEFAULT_SUBTITLE_PREFERENCE_NAMESPACE) {
        selectionStore.clear(mediaId, namespace)
    }

    fun preference(
        mediaId: String,
        namespace: String = DEFAULT_SUBTITLE_PREFERENCE_NAMESPACE,
    ): SubtitlePreference? {
        // Claim an unscoped pre-account selection for the first account even when a remote OFF or
        // EMBEDDED preference already exists. Otherwise a later account could inherit that file.
        val legacySelection = selectionStore.selection(mediaId, namespace)
            ?.takeIf { it.fileId > 0L }
        val preference = preferenceStore.preference(namespace, mediaId)
            ?: legacySelection?.let { selection ->
                preferenceStore.migrateLegacyOpenSubtitles(namespace, mediaId, selection)
            }
            ?: return null
        scheduleLegacyAdoption(namespace, mediaId)
        return preference
    }

    private fun scheduleLegacyAdoption(namespace: String, mediaId: String) {
        if (!preferenceStore.hasPendingLegacyAdoption(namespace, mediaId)) return
        val key = namespace to mediaId
        if (!pendingLegacyAdoptions.add(key)) return
        legacyAdoptionScope.launch {
            try {
                preferenceStore.retryPendingLegacyAdoption(namespace, mediaId) { preference ->
                    // Recheck after the sink acquires its account publication lock. A newer
                    // manual/remote choice must win even if adoption waited behind catalog work.
                    adoptedPreferenceSink(preference) {
                        preferenceStore.preference(namespace, mediaId) == preference
                    }
                }
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                // The local pending marker survives failed writes and process interruption.
            } finally {
                pendingLegacyAdoptions.remove(key)
            }
        }
    }

    fun selectEmbedded(
        mediaId: String,
        track: SubtitleTrackDescriptor,
        namespace: String = DEFAULT_SUBTITLE_PREFERENCE_NAMESPACE,
    ): SubtitlePreference = preferenceStore.selectEmbedded(namespace, mediaId, track)

    internal fun rememberSeriesOnlineSubtitle(
        seriesId: String,
        result: SubtitleSearchResult,
        namespace: String,
    ): SubtitlePreference {
        val current = preference(seriesId, namespace)
        val policy = seriesOnlineStore?.policy(namespace, seriesId)
        // A choice followed from another version becomes this version's own once the viewer picks here.
        if (current?.kind == SubtitlePreferenceKind.EMBEDDED && !current.isVersionCopy() &&
            current.eventId == policy?.preferenceEventId &&
            automaticSubtitleLanguage(policy.language) == automaticSubtitleLanguage(result.language) &&
            policy.hearingImpaired == result.hearingImpaired && policy.translated == result.isCatalogTranslation
        ) return current
        val preference = selectEmbedded(seriesId, SubtitleTrackDescriptor(language = result.language), namespace)
        seriesOnlineStore?.remember(preference, result)
        return preference
    }

    internal fun automaticEpisodeRequest(
        mediaId: String,
        seriesId: String?,
        identity: SubtitleMediaIdentity?,
        namespace: String,
        allowEmbeddedFallback: Boolean = false,
    ): AutomaticEpisodeSubtitleRequest? {
        seriesId ?: return null
        return automaticEpisodeSubtitleRequest(
            mediaId, identity, preference(mediaId, namespace), preference(seriesId, namespace),
            seriesOnlineStore?.policy(namespace, seriesId),
            allowEmbeddedFallback = allowEmbeddedFallback,
        )
    }

    internal suspend fun prepareAutomaticEpisodeSubtitle(request: AutomaticEpisodeSubtitleRequest): SubtitleDownloadArtifact? =
        automaticDownloader.prepare(request)

    /**
     * Prepares [request]'s episode subtitle ahead of play (see [NextEpisodeSubtitlePlan]) and keeps
     * it where opening that episode finds it. Nothing is selected until the episode opens, so a
     * newer choice still wins.
     */
    internal suspend fun prepareNextEpisodeSubtitle(
        request: AutomaticEpisodeSubtitleRequest,
        plan: NextEpisodeSubtitlePlan,
    ): PreparedEpisodeSubtitle = automaticDownloader.prepareAhead(request, plan)

    /** The newest complete translation the catalog keeps for [request]'s episode in its language. */
    private suspend fun savedEpisodeTranslation(request: AutomaticEpisodeSubtitleRequest): SubtitleDownloadArtifact? {
        val language = automaticSubtitleLanguage(request.policy.language)
        val saved = savedTranslations(request.mediaId, request.namespace, targetLanguage = "").firstOrNull {
            it.sourceFileId > 0L && automaticSubtitleLanguage(it.targetLanguage) == language
        } ?: return null
        return download(saved.toSearchResult(saved.sourceFileId), request.mediaId, request.namespace)
    }

    internal fun selectAutomaticEpisodeSubtitle(
        request: AutomaticEpisodeSubtitleRequest,
        artifact: SubtitleDownloadArtifact,
    ): SubtitleSelection? {
        if (!isAutomaticRequestCurrent(request)) return null
        return preferenceStore.selectAutomaticIfUnchanged(request.mediaId, request.seriesPreference) {
            selectionStore.select(request.mediaId, artifact, namespace = request.namespace)
        }
    }

    private fun isAutomaticRequestCurrent(request: AutomaticEpisodeSubtitleRequest): Boolean =
        credentialStore.namespace() == request.namespace && automaticEpisodeRequest(
            request.mediaId, request.seriesPreference.mediaId, request.identity, request.namespace,
            allowEmbeddedFallback = request.embeddedFallback,
        ) == request

    fun selectOff(
        mediaId: String,
        namespace: String = DEFAULT_SUBTITLE_PREFERENCE_NAMESPACE,
    ): SubtitlePreference = preferenceStore.selectOff(namespace, mediaId)

    /**
     * Lets [mediaId] (and its series [seriesId]) use the viewer's subtitles from another version of
     * the same title when they have not set this one up. Returns [mediaId]'s new copy, if any.
     * Following is a convenience: when it cannot be worked out, the version keeps its own state.
     */
    internal suspend fun followOtherVersions(
        mediaId: String,
        seriesId: String?,
        namespace: String,
    ): SubtitlePreference? = withContext(Dispatchers.IO) {
        try {
            versionFollower.follow(namespace, mediaId, seriesId)
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            null
        }
    }

    /** The files the viewer chose on other versions of [mediaId], newest first. */
    internal suspend fun otherVersionChoices(mediaId: String, namespace: String): List<SubtitlePreference> =
        withContext(Dispatchers.IO) {
            try {
                versionFollower.otherVersionChoices(namespace, mediaId)
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                emptyList()
            }
        }

    /**
     * Timing for [artifact] newly chosen on [mediaId], from timing the viewer already set on this
     * version or another one (aligned by dialogue when the file differs). [anchorMs] is where the
     * viewer is watching, so the alignment favours that part of the title.
     */
    internal suspend fun seedTiming(
        mediaId: String,
        namespace: String,
        artifact: SubtitleDownloadArtifact,
        anchorMs: Long?,
    ): SubtitleTimingSeed = withContext(Dispatchers.IO) {
        try {
            versionFollower.seedTiming(namespace, mediaId, artifact, anchorMs)
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            SubtitleTimingSeed.NONE
        }
    }

    suspend fun shifted(
        artifact: SubtitleDownloadArtifact,
        delayMs: Long,
    ): SubtitleDownloadArtifact = withContext(Dispatchers.IO) {
        cache.shifted(artifact, delayMs)
    }

    private fun SubtitleCredentials.toStatus(): SubtitleConfigurationStatus = SubtitleConfigurationStatus(
        configured = apiKey.isNotBlank(),
        username = username,
        accountConfigured = hasAccount,
    )

    private companion object {
        const val MAX_API_KEY_LENGTH = 2_048
        const val MAX_USERNAME_LENGTH = 256
        const val MAX_PASSWORD_LENGTH = 2_048
        const val MAX_SEMANTIC_RESTORE_ATTEMPTS = 3
        const val TRANSLATION_POLL_INTERVAL_MS = 2_000L
        /** About ten minutes of polling; a long episode takes one or two. */
        const val TRANSLATION_MAX_POLLS = 300
        /** The account transport's request limit, with room for the JSON envelope. */
        const val MAX_TRANSLATION_REQUEST_BYTES = 500 * 1024
    }
}

/** A translation shares its source's file id, so the translation id must match as well. */
internal fun SubtitleSelection.canReuseFileFor(preference: SubtitlePreference): Boolean =
    preference.kind == SubtitlePreferenceKind.OPEN_SUBTITLES && fileId == preference.fileId &&
        subtitleTranslationId(resultId) == subtitleTranslationId(preference.resultId)

internal fun SubtitleDownloadArtifact.reconciledWith(
    preference: SubtitlePreference,
): SubtitleDownloadArtifact = copy(
    resultId = preference.resultId.ifBlank { resultId },
    fileId = preference.fileId,
    language = preference.language.ifBlank { language },
    label = preference.label.ifBlank { label },
    delayMs = normalizeSubtitleDelayMs(preference.delayMs),
)

private fun validateCredentialField(
    label: String,
    value: String,
    maximumLength: Int,
    required: Boolean,
) {
    require(!required || value.isNotBlank()) { "OpenSubtitles $label is required" }
    require(value.length <= maximumLength) { "OpenSubtitles $label is too long" }
    require(value.none { it == '\r' || it == '\n' || it == '\u0000' }) {
        "OpenSubtitles $label contains unsupported characters"
    }
}

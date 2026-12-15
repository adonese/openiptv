package dev.mohamed.openiptv.subtitle

import android.content.Context
import dev.mohamed.openiptv.account.LEGACY_PERSONALIZATION_NAMESPACE
import java.util.Locale
import java.util.UUID
import org.json.JSONObject

enum class SubtitlePreferenceKind {
    OFF,
    EMBEDDED,
    OPEN_SUBTITLES,
}

/** A semantic track identity that survives Media3 group/index and manifest reordering. */
data class SubtitleTrackDescriptor(
    val trackId: String = "",
    val language: String = "",
    val label: String = "",
    val mimeType: String = "",
    val roleFlags: Int = 0,
    val selectionFlags: Int = 0,
    val accessibilityChannel: Int = -1,
) {
    internal fun normalized(): SubtitleTrackDescriptor = copy(
        trackId = trackId.trim().take(MAX_TRACK_METADATA_LENGTH),
        language = language.trim().lowercase(Locale.ROOT).take(MAX_TRACK_METADATA_LENGTH),
        label = label.trim().lowercase(Locale.ROOT).take(MAX_TRACK_LABEL_LENGTH),
        mimeType = mimeType.trim().lowercase(Locale.ROOT).take(MAX_TRACK_METADATA_LENGTH),
    )
}

/**
 * Media-scoped subtitle preference. Movies and episodes hold exact choices; a series can hold the
 * inheritable OFF or embedded-language policy for its episodes. No stream URL, provider header,
 * credential, download URL, or device-local path is present, so this payload is safe to synchronize
 * between devices.
 */
data class SubtitlePreference(
    val namespace: String,
    val mediaId: String,
    val kind: SubtitlePreferenceKind,
    val track: SubtitleTrackDescriptor? = null,
    val resultId: String = "",
    val fileId: Long = 0L,
    val language: String = "",
    val label: String = "",
    val format: SubtitleFormat? = null,
    val delayMs: Long = 0L,
    val changedAt: Long,
    val eventId: String,
) {
    init {
        require(namespace.isNotBlank() && namespace.length <= 128)
        require(mediaId.isNotBlank() && mediaId.length <= 512)
        require(eventId.isNotBlank() && eventId.length <= 128)
        require(fileId >= 0L)
        require(
            when (kind) {
                SubtitlePreferenceKind.OFF -> track == null && fileId == 0L
                SubtitlePreferenceKind.EMBEDDED -> track != null && fileId == 0L
                SubtitlePreferenceKind.OPEN_SUBTITLES -> track == null && fileId > 0L
            },
        )
    }
}

/** Builds the minimum provider input needed to rehydrate a synced selection on another device. */
internal fun SubtitlePreference.openSubtitlesRestoreResult(): SubtitleSearchResult? {
    if (kind != SubtitlePreferenceKind.OPEN_SUBTITLES || fileId <= 0L) return null
    val safeFormat = format ?: SubtitleFormat.SRT
    return SubtitleSearchResult(
        id = resultId.ifBlank { "opensubtitles:$fileId" },
        fileId = fileId,
        fileName = "subtitle-$fileId.${safeFormat.extension}",
        language = language,
        releaseName = label,
    )
}

/** True only for semantic selectors accepted by the account catalog wire contract. */
internal fun SubtitlePreference.isAccountSyncable(): Boolean =
    delayMs in -MAX_SUBTITLE_DELAY_MS..MAX_SUBTITLE_DELAY_MS && when (kind) {
        SubtitlePreferenceKind.OFF -> delayMs == 0L
        SubtitlePreferenceKind.EMBEDDED -> track?.let {
            it.trackId.isNotBlank() || it.language.isNotBlank()
        } == true
        SubtitlePreferenceKind.OPEN_SUBTITLES ->
            resultId.isNotBlank() && fileId > 0L && format == SubtitleFormat.SRT
    }

/** Returns a stable semantic match, or null when the best match is ambiguous. */
internal fun bestSubtitleTrackIndex(
    preference: SubtitleTrackDescriptor,
    candidates: List<SubtitleTrackDescriptor>,
): Int? {
    if (candidates.isEmpty()) return null
    val wanted = preference.normalized()
    val normalized = candidates.map(SubtitleTrackDescriptor::normalized)
    if (wanted.trackId.isNotBlank()) {
        val exactIds = normalized.indices.filter { normalized[it].trackId == wanted.trackId }
        if (exactIds.size == 1) return exactIds.single()
    }
    val scored = normalized.mapIndexed { index, candidate ->
        index to semanticSubtitleTrackScore(wanted, candidate)
    }
    val bestScore = scored.maxOfOrNull { it.second } ?: return null
    if (bestScore <= 0) return null
    val best = scored.filter { it.second == bestScore }
    return best.singleOrNull()?.first
}

/**
 * Resolves an episode's exact choice against its series policy. A downloaded provider file is
 * always exact to one episode and cannot be inherited or displaced by a series-level selector.
 */
internal fun resolvedSubtitlePreference(
    exact: SubtitlePreference?,
    series: SubtitlePreference?,
): SubtitlePreference? {
    if (exact?.kind == SubtitlePreferenceKind.OPEN_SUBTITLES) return exact
    val inheritableSeries = series?.takeUnless { it.kind == SubtitlePreferenceKind.OPEN_SUBTITLES }
    return listOfNotNull(exact, inheritableSeries).maxWithOrNull(
        compareBy<SubtitlePreference> { it.changedAt }.thenBy { it.eventId },
    )
}

/** Returns one deterministic candidate for the configured language, including regional variants. */
internal fun preferredSubtitleTrackIndex(
    preferredLanguage: String,
    candidates: List<SubtitleTrackDescriptor>,
): Int? {
    val wantedTag = normalizedLanguageTag(preferredLanguage)
    val wantedPrimary = primarySubtitleLanguage(wantedTag)
    if (wantedPrimary.isBlank()) return null
    return candidates
        .mapIndexedNotNull { index, candidate ->
            val candidateTag = normalizedLanguageTag(candidate.language)
            val candidatePrimary = primarySubtitleLanguage(candidateTag).ifBlank {
                subtitleLanguageFromLabel(candidate.label)
            }
            if (candidatePrimary != wantedPrimary) return@mapIndexedNotNull null
            val exactTagScore = if (candidateTag == wantedTag) 1 else 0
            Triple(index, exactTagScore, candidate.selectionFlags)
        }
        .maxWithOrNull(
            compareBy<Triple<Int, Int, Int>> { it.second }
                .thenBy { if (it.third and DEFAULT_TRACK_SELECTION_FLAG != 0) 1 else 0 }
                .thenByDescending { it.first },
        )
        ?.first
}

/** Track IDs belong to one episode; reusing an ID in another episode cannot change the language. */
internal fun inheritedSubtitleTrackIndex(
    wanted: SubtitleTrackDescriptor,
    candidates: List<SubtitleTrackDescriptor>,
): Int? {
    if (wanted.language.isBlank()) return bestSubtitleTrackIndex(wanted.copy(trackId = ""), candidates)
    val matching = candidates.indices.filter {
        preferredSubtitleTrackIndex(wanted.language, listOf(candidates[it])) != null
    }
    val tracks = matching.map(candidates::get)
    val selected = bestSubtitleTrackIndex(wanted.copy(trackId = ""), tracks)
        ?: preferredSubtitleTrackIndex(wanted.language, tracks)
        ?: return null
    return matching[selected]
}

private fun semanticSubtitleTrackScore(
    wanted: SubtitleTrackDescriptor,
    candidate: SubtitleTrackDescriptor,
): Int {
    var identityScore = 0
    if (wanted.language.isNotBlank() && wanted.language == candidate.language) {
        identityScore += 48
    } else if (
        primarySubtitleLanguage(wanted.language).isNotBlank() &&
        primarySubtitleLanguage(wanted.language) == primarySubtitleLanguage(candidate.language)
    ) {
        identityScore += 40
    }
    if (wanted.label.isNotBlank() && wanted.label == candidate.label) identityScore += 28
    if (wanted.roleFlags != 0 && wanted.roleFlags == candidate.roleFlags) identityScore += 16
    if (identityScore == 0) return 0
    var score = identityScore
    if (wanted.mimeType.isNotBlank() && wanted.mimeType == candidate.mimeType) score += 12
    if (wanted.selectionFlags != 0 && wanted.selectionFlags == candidate.selectionFlags) score += 4
    if (wanted.accessibilityChannel >= 0 && wanted.accessibilityChannel == candidate.accessibilityChannel) score += 8
    return score
}

private fun normalizedLanguageTag(raw: String): String = raw
    .trim()
    .replace('_', '-')
    .lowercase(Locale.ROOT)

internal fun primarySubtitleLanguage(raw: String): String {
    val primary = normalizedLanguageTag(raw).substringBefore('-')
    return SUBTITLE_LANGUAGE_ALIASES[primary] ?: primary
}

private fun subtitleLanguageFromLabel(raw: String): String {
    val label = raw.trim().lowercase(Locale.ROOT)
    return SUBTITLE_LANGUAGE_LABELS.entries.firstOrNull { (name) ->
        label == name || label.startsWith("$name ") || label.startsWith("$name (")
    }?.value.orEmpty()
}

internal class SubtitlePreferenceStore(context: Context) {
    private val preferences = context.applicationContext.getSharedPreferences(
        PREFERENCES_NAME,
        Context.MODE_PRIVATE,
    )

    fun preference(namespace: String, mediaId: String): SubtitlePreference? {
        if (namespace.isBlank() || mediaId.isBlank()) return null
        return synchronized(STORE_LOCK) { preferenceUnlocked(namespace, mediaId) }
    }

    fun migrateLegacyOpenSubtitles(
        namespace: String,
        mediaId: String,
        selection: SubtitleSelection,
        changedAt: Long = LEGACY_SUBTITLE_PREFERENCE_CHANGED_AT,
        eventId: String = legacySubtitlePreferenceEventId(namespace, mediaId, selection),
    ): SubtitlePreference = synchronized(STORE_LOCK) {
        preferenceUnlocked(namespace, mediaId) ?: selection
            .toOpenSubtitlesPreference(namespace, mediaId, changedAt, eventId)
            .let { adopted ->
                // Persist the local selection and retry marker before any account work. A player
                // can use this preference immediately, including offline or after process death.
                writeUnlocked(preference = adopted, pendingLegacySyncEventId = adopted.eventId)
            }
    }

    fun hasPendingLegacyAdoption(namespace: String, mediaId: String): Boolean = synchronized(STORE_LOCK) {
        preferences.contains(legacySyncKey(namespace, mediaId))
    }

    fun retryPendingLegacyAdoption(
        namespace: String,
        mediaId: String,
        queueForSync: (SubtitlePreference) -> Boolean,
    ): Boolean {
        val current = synchronized(STORE_LOCK) {
            val pendingEventId = preferences.getString(legacySyncKey(namespace, mediaId), null)
                ?: return false
            val captured = preferenceUnlocked(namespace, mediaId)
            if (captured?.eventId != pendingEventId) {
                check(preferences.edit().remove(legacySyncKey(namespace, mediaId)).commit()) {
                    "Unable to clear stale legacy subtitle synchronization state"
                }
                return false
            }
            captured
        }
        // Never hold STORE_LOCK while the account sink waits for catalog/progress publication.
        // Player reads and manual choices use this same store monitor on Main.
        if (!runCatching { queueForSync(current) }.getOrDefault(false)) return false
        synchronized(STORE_LOCK) {
            if (preferenceUnlocked(namespace, mediaId) == current &&
                preferences.getString(legacySyncKey(namespace, mediaId), null) == current.eventId
            ) {
                check(preferences.edit().remove(legacySyncKey(namespace, mediaId)).commit()) {
                    "Unable to acknowledge legacy subtitle synchronization"
                }
            }
        }
        return true
    }

    fun selectEmbedded(
        namespace: String,
        mediaId: String,
        track: SubtitleTrackDescriptor,
        changedAt: Long = System.currentTimeMillis(),
        eventId: String = UUID.randomUUID().toString(),
    ): SubtitlePreference = write(
        SubtitlePreference(
            namespace = namespace,
            mediaId = mediaId,
            kind = SubtitlePreferenceKind.EMBEDDED,
            track = track.normalized(),
            changedAt = changedAt,
            eventId = eventId,
        ),
    )

    fun selectOpenSubtitles(
        namespace: String,
        mediaId: String,
        selection: SubtitleSelection,
        changedAt: Long = System.currentTimeMillis(),
        eventId: String = UUID.randomUUID().toString(),
    ): SubtitlePreference = write(selection.toOpenSubtitlesPreference(namespace, mediaId, changedAt, eventId))

    /** A manual/remote choice made while downloading always wins over automatic selection. */
    fun selectAutomaticIfUnchanged(
        mediaId: String,
        seriesPreference: SubtitlePreference,
        select: () -> SubtitleSelection,
    ): SubtitleSelection? = synchronized(STORE_LOCK) {
        val namespace = seriesPreference.namespace
        if (preferenceUnlocked(namespace, mediaId) != null ||
            preferenceUnlocked(namespace, seriesPreference.mediaId) != seriesPreference
        ) return@synchronized null
        val selection = select()
        writeUnlocked(
            selection.toOpenSubtitlesPreference(namespace, mediaId, System.currentTimeMillis(), UUID.randomUUID().toString()),
        )
        selection
    }

    fun selectOff(
        namespace: String,
        mediaId: String,
        changedAt: Long = System.currentTimeMillis(),
        eventId: String = UUID.randomUUID().toString(),
    ): SubtitlePreference = write(
        SubtitlePreference(
            namespace = namespace,
            mediaId = mediaId,
            kind = SubtitlePreferenceKind.OFF,
            changedAt = changedAt,
            eventId = eventId,
        ),
    )

    fun updateOpenSubtitlesDelay(namespace: String, mediaId: String, delayMs: Long): SubtitlePreference? =
        synchronized(STORE_LOCK) {
            val current = preferenceUnlocked(namespace, mediaId)
                ?.takeIf { it.kind == SubtitlePreferenceKind.OPEN_SUBTITLES }
                ?: return@synchronized null
            writeUnlocked(
                current.copy(
                    delayMs = normalizeSubtitleDelayMs(delayMs),
                    changedAt = System.currentTimeMillis(),
                    eventId = UUID.randomUUID().toString(),
                ),
            )
        }

    /**
     * Saves [replacement] only while the saved choice is still [expected], so a choice made or
     * synchronized meanwhile is never overwritten. True when it was saved.
     */
    fun replaceIfUnchanged(expected: SubtitlePreference?, replacement: SubtitlePreference): Boolean =
        synchronized(STORE_LOCK) {
            if (preferenceUnlocked(replacement.namespace, replacement.mediaId) != expected) return@synchronized false
            writeUnlocked(replacement)
            true
        }

    fun merge(preference: SubtitlePreference): SubtitlePreference? = synchronized(STORE_LOCK) {
        val current = preferenceUnlocked(preference.namespace, preference.mediaId)
        val incomingWins = current == null ||
            // A choice the viewer made for this title replaces one followed from another version.
            (current.isVersionCopy() && !preference.isVersionCopy()) ||
            preference.changedAt > current.changedAt ||
            (preference.changedAt == current.changedAt && preference.eventId > current.eventId)
        if (incomingWins) writeUnlocked(preference) else null
    }

    private fun write(preference: SubtitlePreference): SubtitlePreference = synchronized(STORE_LOCK) {
        writeUnlocked(preference)
    }

    private fun writeUnlocked(
        preference: SubtitlePreference,
        pendingLegacySyncEventId: String? = null,
    ): SubtitlePreference {
        val track = preference.track
        val raw = JSONObject()
            .put("namespace", preference.namespace)
            .put("mediaId", preference.mediaId)
            .put("kind", preference.kind.name)
            .put("trackId", track?.trackId.orEmpty())
            .put("trackLanguage", track?.language.orEmpty())
            .put("trackLabel", track?.label.orEmpty())
            .put("trackMimeType", track?.mimeType.orEmpty())
            .put("roleFlags", track?.roleFlags ?: 0)
            .put("selectionFlags", track?.selectionFlags ?: 0)
            .put("accessibilityChannel", track?.accessibilityChannel ?: -1)
            .put("resultId", preference.resultId)
            .put("fileId", preference.fileId)
            .put("language", preference.language)
            .put("label", preference.label)
            .put("format", preference.format?.name.orEmpty())
            .put("delayMs", preference.delayMs)
            .put("changedAt", preference.changedAt)
            .put("eventId", preference.eventId)
            .toString()
        val editor = preferences.edit()
            .putString(key(preference.namespace, preference.mediaId), raw)
        if (pendingLegacySyncEventId == null) {
            editor.remove(legacySyncKey(preference.namespace, preference.mediaId))
        } else {
            editor.putString(legacySyncKey(preference.namespace, preference.mediaId), pendingLegacySyncEventId)
        }
        check(editor.commit()) {
            "Unable to save subtitle preference"
        }
        return preference
    }

    private fun preferenceUnlocked(namespace: String, mediaId: String): SubtitlePreference? {
        val raw = preferences.getString(key(namespace, mediaId), null) ?: return null
        return runCatching { decode(raw, namespace, mediaId) }.getOrNull()
    }

    private fun decode(raw: String, namespace: String, mediaId: String): SubtitlePreference {
        val root = JSONObject(raw)
        require(root.optString("namespace") == namespace)
        require(root.optString("mediaId") == mediaId)
        val kind = SubtitlePreferenceKind.valueOf(root.getString("kind"))
        val track = if (kind == SubtitlePreferenceKind.EMBEDDED) {
            SubtitleTrackDescriptor(
                trackId = root.optString("trackId"),
                language = root.optString("trackLanguage"),
                label = root.optString("trackLabel"),
                mimeType = root.optString("trackMimeType"),
                roleFlags = root.optInt("roleFlags"),
                selectionFlags = root.optInt("selectionFlags"),
                accessibilityChannel = root.optInt("accessibilityChannel", -1),
            ).normalized()
        } else {
            null
        }
        return SubtitlePreference(
            namespace = namespace,
            mediaId = mediaId,
            kind = kind,
            track = track,
            resultId = root.optString("resultId").take(MAX_TRACK_METADATA_LENGTH),
            fileId = root.optLong("fileId").coerceAtLeast(0L),
            language = root.optString("language").take(MAX_TRACK_METADATA_LENGTH),
            label = root.optString("label").take(MAX_TRACK_LABEL_LENGTH),
            format = root.optString("format").takeIf(String::isNotBlank)?.let(SubtitleFormat::valueOf),
            delayMs = normalizeSubtitleDelayMs(root.optLong("delayMs")),
            changedAt = root.getLong("changedAt"),
            eventId = root.getString("eventId"),
        )
    }

    private fun key(namespace: String, mediaId: String): String =
        "preference:${sha256Hex("$namespace\u0000$mediaId".toByteArray(Charsets.UTF_8))}"

    private fun legacySyncKey(namespace: String, mediaId: String): String =
        "legacy-sync:${sha256Hex("$namespace\u0000$mediaId".toByteArray(Charsets.UTF_8))}"

    private companion object {
        const val PREFERENCES_NAME = "subtitle_track_preferences_v1"
        val STORE_LOCK = Any()
    }
}

internal fun SubtitleSelection.toOpenSubtitlesPreference(
    namespace: String,
    mediaId: String,
    changedAt: Long,
    eventId: String,
): SubtitlePreference {
    require(this.mediaId == mediaId) { "A subtitle selection cannot migrate across media" }
    return SubtitlePreference(
        namespace = namespace,
        mediaId = mediaId,
        kind = SubtitlePreferenceKind.OPEN_SUBTITLES,
        resultId = resultId.take(MAX_TRACK_METADATA_LENGTH),
        fileId = fileId,
        language = language.trim().lowercase(Locale.ROOT).take(MAX_TRACK_METADATA_LENGTH),
        label = label.trim().take(MAX_TRACK_LABEL_LENGTH),
        format = format,
        delayMs = normalizeSubtitleDelayMs(delayMs),
        changedAt = changedAt,
        eventId = eventId,
    )
}

internal fun legacySubtitlePreferenceEventId(
    namespace: String,
    mediaId: String,
    selection: SubtitleSelection,
): String = "legacy:" + sha256Hex(
    listOf(
        namespace,
        mediaId,
        selection.resultId,
        selection.fileId.toString(),
        selection.language,
        selection.label,
        selection.format.name,
        normalizeSubtitleDelayMs(selection.delayMs).toString(),
    ).joinToString("\u0000").toByteArray(Charsets.UTF_8),
)

internal const val DEFAULT_SUBTITLE_PREFERENCE_NAMESPACE = LEGACY_PERSONALIZATION_NAMESPACE
internal const val LEGACY_SUBTITLE_PREFERENCE_CHANGED_AT = 0L
private const val DEFAULT_TRACK_SELECTION_FLAG = 1
private const val MAX_TRACK_METADATA_LENGTH = 256
private const val MAX_TRACK_LABEL_LENGTH = 256
private val SUBTITLE_LANGUAGE_ALIASES = mapOf(
    "eng" to "en",
    "ara" to "ar",
    "spa" to "es",
    "fra" to "fr",
    "fre" to "fr",
    "deu" to "de",
    "ger" to "de",
    "ita" to "it",
    "por" to "pt",
    "tur" to "tr",
    "fas" to "fa",
    "per" to "fa",
)
private val SUBTITLE_LANGUAGE_LABELS = mapOf(
    "english" to "en",
    "arabic" to "ar",
    "spanish" to "es",
    "french" to "fr",
    "german" to "de",
    "italian" to "it",
    "portuguese" to "pt",
    "turkish" to "tr",
    "persian" to "fa",
    "farsi" to "fa",
)

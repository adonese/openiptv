package dev.mohamed.openiptv.subtitle

import kotlin.math.abs

/**
 * Subtitles across versions of one title.
 *
 * A provider often lists the same movie or episode more than once (another language section,
 * quality or source). The viewer's subtitle work there — the file they picked, the catalog
 * translation they made, the timing they set — belongs to the title, so a version they have not
 * set up starts from their latest choice on another version. Versions are matched the way watch
 * progress is (same work, same season and episode).
 *
 * Timing belongs to the version: two versions can be cut differently (an extra intro, a recap,
 * another frame rate). A version's own timing is used when it has one; a file new to a version is
 * aligned against a file whose timing the viewer already set, by their dialogue rhythm; only then
 * does timing come from another version, marked so the player checks it against the stream.
 *
 * Copies made here are local. They are marked by their event id, never synchronized, and they keep
 * following the other version until the viewer changes something on this one.
 */
internal const val SUBTITLE_VERSION_COPY_EVENT_PREFIX = "version:"

internal fun SubtitlePreference.isVersionCopy(): Boolean = eventId.startsWith(SUBTITLE_VERSION_COPY_EVENT_PREFIX)

/** Where a subtitle's timing came from. */
internal enum class SubtitleTimingOrigin {
    /** Nothing to go on: the file's own timestamps. */
    NONE,

    /** The viewer's timing on this version, for this file or aligned from another file. */
    THIS_VERSION,

    /** The viewer's timing on another version of the title; this version may be cut differently. */
    OTHER_VERSION,
}

internal data class SubtitleTimingSeed(val delayMs: Long, val origin: SubtitleTimingOrigin) {
    val fromOtherVersion: Boolean get() = origin == SubtitleTimingOrigin.OTHER_VERSION && delayMs != 0L

    companion object {
        val NONE = SubtitleTimingSeed(0L, SubtitleTimingOrigin.NONE)
    }
}

private val newestChoiceFirst = compareByDescending<SubtitlePreference> { it.changedAt }.thenByDescending { it.eventId }

/**
 * The choice on another version that [mediaId] should follow, or null to keep its own. A choice the
 * viewer made on this version always stays; a copy follows the newest choice that [accepts].
 */
internal fun subtitleVersionChoiceToFollow(
    own: SubtitlePreference?,
    others: List<SubtitlePreference>,
    accepts: (SubtitlePreference) -> Boolean,
): SubtitlePreference? {
    if (own != null && !own.isVersionCopy()) return null
    return others.filter { !it.isVersionCopy() && accepts(it) }.sortedWith(newestChoiceFirst).firstOrNull()
}

/**
 * [source]'s choice saved for [mediaId]. It keeps [source]'s time so a later choice from any device
 * still wins, and its event id derives from [source], so following the same choice twice writes
 * nothing new.
 */
internal fun subtitleVersionCopy(source: SubtitlePreference, mediaId: String): SubtitlePreference {
    val digest = sha256Hex(
        listOf(
            source.eventId, mediaId, source.kind.name, source.resultId, source.fileId.toString(),
            source.delayMs.toString(), source.track?.language.orEmpty(),
        ).joinToString("\u0000").toByteArray(Charsets.UTF_8),
    )
    return source.copy(mediaId = mediaId, eventId = SUBTITLE_VERSION_COPY_EVENT_PREFIX + digest.take(48))
}

/** A subtitle file whose timing the viewer set, with the cues it was set on. */
internal class TimedSubtitleFile(
    val fileId: Long,
    val delayMs: Long,
    val origin: SubtitleTimingOrigin,
    /** Read only when an alignment needs them. */
    val cues: () -> List<SubtitleCue>?,
)

/**
 * Timing for [targetCues] (OpenSubtitles file [targetFileId], or a translation of it) from what the
 * viewer already timed. This version's timing ([own]) comes before any other version's ([others],
 * newest first), because versions can be cut differently. Within each, the same file's timing is
 * used as is, and otherwise another file of the same title is aligned against it. A zero offset on
 * another version is not evidence of timing.
 */
internal fun seedSubtitleTiming(
    targetFileId: Long,
    targetCues: () -> List<SubtitleCue>?,
    own: TimedSubtitleFile?,
    others: List<TimedSubtitleFile>,
    anchorMs: Long? = null,
): SubtitleTimingSeed {
    val target by lazy { targetCues().orEmpty() }
    for (group in listOf(listOfNotNull(own), others)) {
        // A translation keeps its source's timestamps, so its source's timing applies as is.
        group.firstOrNull { targetFileId > 0L && it.fileId == targetFileId && (it === own || it.delayMs != 0L) }
            ?.let { return SubtitleTimingSeed(it.delayMs, it.origin) }
        for (candidate in group) {
            if (candidate.delayMs == 0L) continue
            val reference = candidate.cues() ?: continue
            if (target.isEmpty()) return SubtitleTimingSeed.NONE
            alignedSubtitleDelayMs(reference, candidate.delayMs, target, anchorMs)
                ?.let { return SubtitleTimingSeed(it, candidate.origin) }
        }
    }
    return SubtitleTimingSeed.NONE
}

/**
 * The delay that puts [target] where [reference] plays with [referenceDelayMs], matched by speech
 * rhythm (so it works across languages). Null unless several points of the title agree on one plain
 * shift: a file for another frame rate or another cut is left to the viewer and the stream sync.
 */
internal fun alignedSubtitleDelayMs(
    reference: List<SubtitleCue>,
    referenceDelayMs: Long,
    target: List<SubtitleCue>,
    anchorMs: Long? = null,
): Long? {
    val referenceSpans = alignmentSpans(reference).mapNotNull { span ->
        val start = span.startMs + referenceDelayMs
        val end = span.endMs + referenceDelayMs
        if (start < 0L || end <= start) null else SubtitleTimeSpan(start, end)
    }
    if (referenceSpans.size < MIN_ALIGNMENT_CUES) return null
    val index = OnlineSubtitleTimingIndex.build(alignmentSpans(target))
    if (index.isEmpty) return null
    val first = referenceSpans.first().startMs
    val last = referenceSpans.last().endMs
    val anchors = buildList {
        anchorMs?.takeIf { it in first..last }?.let(::add)
        listOf(0.25, 0.5, 0.75).forEach { add(first + ((last - first) * it).toLong()) }
    }.distinct()
    val delays = anchors.mapNotNull { anchor ->
        val matched = SubtitleCueAligner.align(referenceSpans, index, anchor) as? SubtitleCueAlignmentResult.Matched
        matched?.alignment?.takeIf { it.rate == 1.0 }?.effectiveDelayMsAt(anchor)
    }
    val agreeing = delays.map { delay -> delays.filter { abs(it - delay) <= ALIGNMENT_AGREEMENT_MS } }
        .maxByOrNull { it.size } ?: return null
    if (agreeing.size < 2 || agreeing.size * 2 < delays.size) return null
    val delay = agreeing.sorted()[agreeing.size / 2]
    return delay.takeIf { it in -MAX_SUBTITLE_DELAY_MS..MAX_SUBTITLE_DELAY_MS }
}

/** Dialogue intervals of [cues], leaving out sound and music lines when there is dialogue enough. */
private fun alignmentSpans(cues: List<SubtitleCue>): List<SubtitleTimeSpan> {
    val all = ArrayList<SubtitleTimeSpan>(cues.size)
    val speech = ArrayList<SubtitleTimeSpan>(cues.size)
    for (cue in cues.sortedBy(SubtitleCue::startTimeMs)) {
        if (cue.startTimeMs < 0L || cue.endTimeMs <= cue.startTimeMs) continue
        val span = SubtitleTimeSpan(cue.startTimeMs, cue.endTimeMs)
        all += span
        if (!isNonSpeechSdhCue(cue.text)) speech += span
    }
    return if (speech.size >= MIN_ALIGNMENT_CUES && speech.size * 2 >= all.size) speech else all
}

private const val ALIGNMENT_AGREEMENT_MS = 300L

/**
 * Lets a version the viewer has not set up use their subtitles from another version of the same
 * title. Blocking: call it off the main thread.
 */
internal class SubtitleVersionFollower(
    private val preferences: SubtitlePreferenceStore,
    private val selections: SubtitleSelectionStore,
    private val cache: SubtitleCache,
    private val seriesPolicies: SeriesOnlineSubtitleStore?,
    private val liveMarkers: LiveTranslationMarkerStore?,
    private val versions: (String) -> List<String>,
) {
    /**
     * Brings [mediaId] (and its series [seriesId]) up to date with the viewer's choices on other
     * versions. Returns [mediaId]'s copy when it now follows another version's file.
     */
    fun follow(namespace: String, mediaId: String, seriesId: String?): SubtitlePreference? {
        seriesId?.takeIf(String::isNotBlank)?.let { followSeries(namespace, it) }
        return followTitle(namespace, mediaId)
    }

    /** The files the viewer chose on other versions of [mediaId], newest first. */
    fun otherVersionChoices(namespace: String, mediaId: String): List<SubtitlePreference> =
        otherPreferences(namespace, mediaId)
            .filter { it.kind == SubtitlePreferenceKind.OPEN_SUBTITLES && !it.isVersionCopy() }
            .sortedWith(newestChoiceFirst)

    /** Timing for [artifact] newly chosen on [mediaId]: see [seedSubtitleTiming]. */
    fun seedTiming(
        namespace: String,
        mediaId: String,
        artifact: SubtitleDownloadArtifact,
        anchorMs: Long? = null,
    ): SubtitleTimingSeed {
        val own = preferences.preference(namespace, mediaId)
            ?.takeIf { it.kind == SubtitlePreferenceKind.OPEN_SUBTITLES }
            ?.let { timedFile(namespace, mediaId, it, if (it.isVersionCopy()) SubtitleTimingOrigin.OTHER_VERSION else SubtitleTimingOrigin.THIS_VERSION) }
        val others = otherPreferences(namespace, mediaId)
            .filter { it.kind == SubtitlePreferenceKind.OPEN_SUBTITLES && !it.isVersionCopy() }
            .sortedWith(newestChoiceFirst)
            .map { timedFile(namespace, it.mediaId, it, SubtitleTimingOrigin.OTHER_VERSION) }
        return seedSubtitleTiming(artifact.fileId, { cuesOf(artifact) }, own, others, anchorMs)
    }

    private fun followTitle(namespace: String, mediaId: String): SubtitlePreference? {
        val own = preferences.preference(namespace, mediaId)
        if (own != null && !own.isVersionCopy()) return null
        val source = subtitleVersionChoiceToFollow(own, otherPreferences(namespace, mediaId)) {
            it.kind == SubtitlePreferenceKind.OPEN_SUBTITLES
        } ?: return null
        val copy = subtitleVersionCopy(source, mediaId)
        if (copy == own) return null
        return copy.takeIf { preferences.replaceIfUnchanged(own, copy) }
    }

    /** A series' automatic choice for its episodes (a language, a translation, or Off). */
    private fun followSeries(namespace: String, seriesId: String) {
        val own = preferences.preference(namespace, seriesId)
        if (own != null && !own.isVersionCopy()) return
        val source = subtitleVersionChoiceToFollow(own, otherPreferences(namespace, seriesId)) {
            it.kind != SubtitlePreferenceKind.OPEN_SUBTITLES
        } ?: return
        val copy = subtitleVersionCopy(source, seriesId)
        if (copy != own && !preferences.replaceIfUnchanged(own, copy)) return
        // What automatic episode subtitles fetch, and whether a built-in track is translated live,
        // go with the series choice.
        val policies = seriesPolicies
        if (policies != null) {
            val policy = policies.policy(namespace, source.mediaId)
                ?.takeIf { it.preferenceEventId == source.eventId }
                ?.copy(preferenceEventId = copy.eventId)
            if (policy != null && policy != policies.policy(namespace, seriesId)) {
                policies.rememberPolicy(namespace, seriesId, policy)
            }
        }
        val markers = liveMarkers
        if (markers != null) {
            val marker = markers.marker(namespace, source.mediaId)
            when {
                marker == markers.marker(namespace, seriesId) -> Unit
                marker != null -> markers.remember(namespace, seriesId, marker)
                else -> markers.clear(namespace, seriesId)
            }
        }
    }

    private fun otherPreferences(namespace: String, mediaId: String): List<SubtitlePreference> =
        runCatching { versions(mediaId) }.getOrDefault(emptyList())
            .asSequence()
            .filter { it != mediaId }
            .distinct()
            .take(MAX_FOLLOWED_VERSIONS)
            .mapNotNull { preferences.preference(namespace, it) }
            .toList()

    private fun timedFile(
        namespace: String,
        mediaId: String,
        preference: SubtitlePreference,
        origin: SubtitleTimingOrigin,
    ) = TimedSubtitleFile(preference.fileId, preference.delayMs, origin) {
        runCatching {
            val selected = selections.selection(mediaId, namespace)
                ?.takeIf { it.canReuseFileFor(preference) }
                ?.let(cache::restore)
            (selected ?: storedFile(preference))?.let(::cuesOf)
        }.getOrNull()
    }

    /** The file of [preference] when this device has it, without downloading anything. */
    private fun storedFile(preference: SubtitlePreference): SubtitleDownloadArtifact? {
        val result = preference.openSubtitlesRestoreResult() ?: return null
        val translationId = subtitleTranslationId(result.id)
        return if (translationId != null) {
            cache.storedTranslation(translationId, result.fileId, result.language, result.displayLabel)
        } else {
            cache.downloaded(result)
        }
    }

    private fun cuesOf(artifact: SubtitleDownloadArtifact): List<SubtitleCue>? = runCatching {
        SubtitleTextParser.parse(cache.originalText(artifact), artifact.format)
    }.getOrNull()

    private companion object {
        /** A title rarely has more than a handful; a provider listing it dozens of times is noise. */
        const val MAX_FOLLOWED_VERSIONS = 24
    }
}

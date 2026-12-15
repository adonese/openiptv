package dev.mohamed.openiptv.performance

import dev.mohamed.openiptv.domain.*
import dev.mohamed.openiptv.ui.*
import java.util.Locale

/** Frozen 4be867c card and subtitle preparation for same-APK comparisons. */
internal fun baselineTvBrowseMediaItem(
    routeKey: String,
    sourceShelfKey: String,
    entry: MediaEntry,
    programs: List<Program>,
    now: Long = System.currentTimeMillis(),
    metadataPrefix: String? = null,
    artworkBadgeLabel: String? = null,
    testTag: String = TvDiscoveryTestTags.card(entry.id),
): TvBrowseItem {
    val currentProgram = programs.firstOrNull { program -> program.isNow(now) }
    val nextProgram = programs.firstOrNull { program ->
        program.startAt >= (currentProgram?.endAt ?: now)
    }
    val isCurrentLive = entry.isLive && currentProgram != null
    val baseMetadata = if (isCurrentLive) {
        "Now · ${currentProgram.title}"
    } else {
        entry.baselineCardSubtitle(programs.firstOrNull()).takeUnless { entry.isLive && it == "Live TV" }
            ?: entry.baselineMediaPresentation().countryCode.orEmpty()
    }
    return TvBrowseItem(
        key = tvBrowseItemKey(routeKey, sourceShelfKey, entry.id),
        entry = entry,
        displayTitle = entry.baselineMediaPresentation().displayTitle,
        metadata = listOfNotNull(metadataPrefix?.takeIf(String::isNotBlank), baseMetadata.takeIf(String::isNotBlank))
            .distinct()
            .joinToString(" · "),
        artworkBadgeLabel = entry.vipBadgeLabel() ?: artworkBadgeLabel ?: entry.videoQualityBadgeLabel(),
        supportingText = if (entry.userHidden) {
            "Hidden channel"
        } else if (entry.isLive) {
            nextProgram?.title?.takeIf(String::isNotBlank)?.let { title -> "Next · $title" }
        } else {
            entry.discoveryResumeLabel()
        },
        progress = if (isCurrentLive) currentProgram.progress(now) else entry.discoveryResumeFraction(),
        progressTestTag = when {
            isCurrentLive -> TvDiscoveryTestTags.ProgramProgress
            entry.discoveryResumeFraction() != null -> TvDiscoveryTestTags.ResumeProgress
            else -> null
        },
        testTag = testTag,
    )
}

internal fun MediaEntry.baselineCardSubtitle(program: Program?): String {
    val programTitle = program?.title.orEmpty().trim()
    if (programTitle.isNotBlank()) return programTitle

    return buildList {
        if (!isLive) {
            baselineCardYearLabel()?.let(::add)
        }
        genre.trim().takeIf(String::isNotBlank)?.let(::add)
        if (!isLive) {
            rating?.takeIf { it > 0.0 }?.let { add("★ ${String.format(Locale.US, "%.1f", it)}") }
            durationMs?.takeIf { it > 0L }?.let { add(formatDuration(it)) }
        }
        if (isLive && hasCatchup) {
            add("Catch-up ${catchupDays.takeIf { it > 0 }?.let { "$it days" } ?: "available"}")
        }
    }.joinToString(" · ").ifBlank { type.baselineCardSubtitleFallback() }
}

internal fun MediaEntry.baselineCardYearLabel(): String? =
    baselineMediaPresentation().year?.takeIf { it > 0 }?.toString()
        ?: releaseYearRegex.find(releaseDate)?.value

private fun ContentType.baselineCardSubtitleFallback(): String =
    when (this) {
        ContentType.LIVE -> "Live TV"
        ContentType.MOVIE -> "Movie"
        ContentType.SERIES -> "Series"
        ContentType.EPISODE -> "Episode"
    }

private val releaseYearRegex = Regex("\\b(?:19|20)\\d{2}\\b")

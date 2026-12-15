package dev.mohamed.openiptv.domain

import java.util.Locale

internal const val MEDIA_TECHNICAL_VIDEO_WIDTH = "technical:video_width"
internal const val MEDIA_TECHNICAL_VIDEO_HEIGHT = "technical:video_height"
internal const val MEDIA_TECHNICAL_VIDEO_QUALITY = "technical:video_quality"
internal const val MEDIA_TECHNICAL_FRAME_RATE_FPS = "technical:frame_rate_fps"
internal const val MEDIA_TECHNICAL_SIZE_BYTES = "technical:size_bytes"
internal const val MEDIA_TECHNICAL_SOURCE = "technical:source"
internal const val MEDIA_TECHNICAL_OBSERVED_AT = "technical:observed_at"
internal const val MEDIA_TECHNICAL_SCOPE = "technical:scope"
internal const val MEDIA3_MANIFEST_SOURCE = "MEDIA3_MANIFEST"
internal const val MEDIA3_SINGLE_RENDITION_SOURCE = "MEDIA3_SINGLE_RENDITION"
internal const val MEDIA3_PREVIEW_SOURCE = "MEDIA3_PREVIEW"
internal const val PREVIEW_VIDEO_OBSERVATION_TTL_MS = 15L * 60L * 1_000L

/**
 * Parent-series technical facts describe either the series aggregate or its catalog row, never an
 * individual episode. Strip them before materializing an episode, then merge the episode's own
 * metadata so an unknown episode stays unknown.
 */
internal fun Map<String, String>.withoutMediaTechnicalMetadata(): Map<String, String> =
    filterKeys { key -> !key.startsWith(MEDIA_TECHNICAL_PREFIX) }

/** A deliberately small quality vocabulary suitable for artwork badges and player chrome. */
internal enum class VideoQualityTier(
    val badgeLabel: String,
    val detailLabel: String,
) {
    SD("SD", "SD"),
    HD("HD", "HD"),
    FULL_HD("FHD", "Full HD"),
    QHD("1440p", "1440p"),
    UHD_4K("4K", "4K UHD"),
    UHD_8K("8K", "8K UHD"),
}

/** The evidence used for the displayed quality, ordered from strongest to weakest. */
internal enum class VideoQualityEvidence {
    MEDIA3_OBSERVED,
    MANIFEST_ADVERTISED,
    DECLARED_DIMENSIONS,
    DECLARED_QUALITY,
}

internal enum class MediaTechnicalScope {
    MEDIA,
    EPISODE,
    EPISODE_AGGREGATE,
}

/**
 * Normalized, display-ready technical facts for one media item.
 *
 * A missing value remains missing. In particular, names, category labels, presentation tags, and
 * container extensions are never treated as evidence of resolution or file size.
 */
internal data class MediaTechnicalInfo(
    val width: Int?,
    val height: Int?,
    val qualityTier: VideoQualityTier?,
    val qualityEvidence: VideoQualityEvidence?,
    val frameRateFPS: Double?,
    val fileSizeBytes: Long?,
    val source: String,
    val scope: MediaTechnicalScope = MediaTechnicalScope.MEDIA,
    val declaredAtMillis: Long? = null,
    val isEpisodeAggregate: Boolean = false,
    val minimumEpisodeSizeBytes: Long? = null,
    val maximumEpisodeSizeBytes: Long? = null,
) {
    val qualityBadgeLabel: String?
        get() = qualityTier?.badgeLabel

    val qualityDetailLabel: String?
        get() = qualityTier?.detailLabel?.let { label ->
            when {
                isEpisodeAggregate || scope == MediaTechnicalScope.EPISODE_AGGREGATE -> "Up to $label"
                source == MEDIA3_MANIFEST_SOURCE -> "Up to $label"
                source == MEDIA3_PREVIEW_SOURCE -> "Preview: $label"
                else -> label
            }
        }

    val resolutionLabel: String?
        get() = when {
            width != null && height != null -> "$width × $height"
            height != null -> "${height}p"
            else -> null
        }

    val fileSizeLabel: String?
        get() = when {
            minimumEpisodeSizeBytes != null && maximumEpisodeSizeBytes != null -> {
                val minimum = formatByteSize(minimumEpisodeSizeBytes)
                val maximum = formatByteSize(maximumEpisodeSizeBytes)
                if (minimumEpisodeSizeBytes == maximumEpisodeSizeBytes) "$minimum / episode"
                else "$minimum–$maximum / episode"
            }
            fileSizeBytes != null -> formatByteSize(fileSizeBytes)
            else -> null
        }

    val frameRateLabel: String?
        get() = frameRateFPS?.let(::formatFrameRate)

    val compactLabel: String?
        get() = listOfNotNull(qualityBadgeLabel, frameRateLabel, fileSizeLabel)
            .takeIf(List<String>::isNotEmpty)
            ?.joinToString(" · ")

    val detailLabel: String?
        get() = buildList {
            qualityDetailLabel?.let(::add)
            resolutionLabel
                ?.takeUnless { qualityEvidence == VideoQualityEvidence.DECLARED_QUALITY }
                ?.let(::add)
            frameRateLabel?.let(::add)
            fileSizeLabel?.let(::add)
        }.distinct().takeIf(List<String>::isNotEmpty)?.joinToString(" · ")
}

/**
 * Media3-selected track dimensions remain authoritative. Structured provider/catalog declarations
 * are a pre-playback fallback; provider names and descriptive metadata are intentionally ignored.
 */
internal fun MediaEntry.videoQualityBadgeLabel(): String? =
    mediaTechnicalInfo()?.qualityBadgeLabel

internal fun MediaEntry.videoQualityDetailLabel(): String? =
    mediaTechnicalInfo()?.qualityDetailLabel

internal fun SeriesDetails.videoQualityDetailLabel(): String? =
    mediaTechnicalInfo()?.qualityDetailLabel

internal fun Episode.videoQualityBadgeLabel(): String? =
    mediaTechnicalInfo()?.qualityBadgeLabel

internal fun Episode.videoQualityDetailLabel(): String? =
    mediaTechnicalInfo()?.qualityDetailLabel

internal fun MediaEntry.technicalInfoCompactLabel(): String? = mediaTechnicalInfo()?.compactLabel

internal fun MediaEntry.technicalInfoDetailLabel(): String? = mediaTechnicalInfo()?.detailLabel

internal fun Episode.technicalInfoCompactLabel(): String? = mediaTechnicalInfo()?.compactLabel

internal fun Episode.technicalInfoDetailLabel(): String? = mediaTechnicalInfo()?.detailLabel

internal fun SeriesDetails.technicalInfoDetailLabel(): String? = mediaTechnicalInfo()?.detailLabel

/** Stable exact-value identity for variant deduplication; display rounding never enters this key. */
internal fun MediaEntry.technicalInfoIdentityKey(): String = mediaTechnicalInfo()?.identityKey().orEmpty()

internal fun Episode.technicalInfoIdentityKey(): String = mediaTechnicalInfo()?.identityKey().orEmpty()

internal fun MediaEntry.mediaTechnicalInfo(): MediaTechnicalInfo? = resolveMediaTechnicalInfo(
    metadata = metadata,
    observedWidth = observedVideoWidth,
    observedHeight = observedVideoHeight,
    observedSource = videoTrackVerificationScope,
    observedAt = videoTrackObservedAt,
)

internal fun Episode.mediaTechnicalInfo(): MediaTechnicalInfo? = resolveMediaTechnicalInfo(
    metadata = metadata,
    observedWidth = observedVideoWidth,
    observedHeight = observedVideoHeight,
    observedSource = videoTrackVerificationScope,
    observedAt = videoTrackObservedAt,
)

/**
 * Produces a show-level summary from episode facts without claiming that every episode is equal.
 * A size is shown only when every materialized episode reports an exact byte count and at least two
 * episodes establish a meaningful per-episode value or range.
 */
internal fun SeriesDetails.mediaTechnicalInfo(): MediaTechnicalInfo? {
    val episodes = seasons.values.flatten()
    val episodeInfo = episodes.mapNotNull(Episode::mediaTechnicalInfo)
    val seriesInfo = series.mediaTechnicalInfo()
    val bestQuality = (episodeInfo + listOfNotNull(seriesInfo))
        .filter { it.qualityTier != null }
        .maxWithOrNull(
            compareBy<MediaTechnicalInfo> { it.qualityTier?.ordinal ?: -1 }
                .thenBy { it.qualityEvidence.strength() }
                .thenBy { it.width ?: 0 }
                .thenBy { it.height ?: 0 }
                .thenBy { it.source.measurementStrength() }
                .thenBy { if (it.frameRateFPS != null) 1 else 0 },
        )
    val exactSizes = episodeInfo.mapNotNull(MediaTechnicalInfo::fileSizeBytes)
    val hasCompleteSizeRange = episodes.size >= 2 && exactSizes.size == episodes.size
    // A series-level byte count is not an episode size. Only a complete per-episode range is safe
    // to show in the hero, even if a provider happens to attach a size to the parent series row.
    if (bestQuality == null && !hasCompleteSizeRange) return null
    return MediaTechnicalInfo(
        width = bestQuality?.width,
        height = bestQuality?.height,
        qualityTier = bestQuality?.qualityTier,
        qualityEvidence = bestQuality?.qualityEvidence,
        frameRateFPS = bestQuality?.frameRateFPS,
        fileSizeBytes = null,
        source = bestQuality?.source.orEmpty().ifBlank { "EPISODE_AGGREGATE" },
        scope = MediaTechnicalScope.EPISODE_AGGREGATE,
        declaredAtMillis = bestQuality?.declaredAtMillis,
        isEpisodeAggregate = true,
        minimumEpisodeSizeBytes = exactSizes.minOrNull().takeIf { hasCompleteSizeRange },
        maximumEpisodeSizeBytes = exactSizes.maxOrNull().takeIf { hasCompleteSizeRange },
    )
}

internal fun MediaEntry.observedVideoQualityTier(): VideoQualityTier? =
    videoQualityTierForDimensions(
        width = observedVideoWidth ?: 0,
        height = observedVideoHeight ?: 0,
    )

internal fun videoQualityTierForDimensions(width: Int, height: Int): VideoQualityTier? {
    val safeWidth = width.coerceAtLeast(0)
    val safeHeight = height.coerceAtLeast(0)
    if (safeWidth == 0 && safeHeight == 0) return null
    return when {
        safeHeight >= 4_320 || safeWidth >= 7_680 -> VideoQualityTier.UHD_8K
        safeHeight >= 2_160 || safeWidth >= 3_840 -> VideoQualityTier.UHD_4K
        safeHeight >= 1_440 || safeWidth >= 2_560 -> VideoQualityTier.QHD
        safeHeight >= 1_080 || safeWidth >= 1_920 -> VideoQualityTier.FULL_HD
        safeHeight >= 720 || safeWidth >= 1_280 -> VideoQualityTier.HD
        else -> VideoQualityTier.SD
    }
}

/**
 * The player's top bar names the picture only where it stands out, 4K and above, as browse cards
 * do: nearly everything else is HD and the badge would be noise.
 */
internal fun playerQualityBadgeLabel(width: Int, height: Int): String? =
    videoQualityTierForDimensions(width, height)
        ?.takeIf { it == VideoQualityTier.UHD_4K || it == VideoQualityTier.UHD_8K }
        ?.badgeLabel

internal fun playerVideoQualityLabel(width: Int, height: Int): String? {
    val tier = videoQualityTierForDimensions(width, height) ?: return null
    val verticalResolution = height.takeIf { it > 0 }
    return when (tier) {
        VideoQualityTier.UHD_8K -> verticalResolution?.let { "${it}p · 8K" } ?: "8K"
        VideoQualityTier.UHD_4K -> verticalResolution?.let { "${it}p · 4K" } ?: "4K"
        VideoQualityTier.QHD,
        VideoQualityTier.FULL_HD,
        VideoQualityTier.HD,
        VideoQualityTier.SD,
        -> verticalResolution?.let { "${it}p" } ?: tier.badgeLabel
    }
}

/**
 * Produces the only metadata keys consumed by [mediaTechnicalInfo]. Provider adapters should call
 * this with native structured fields rather than copying arbitrary provider metadata through.
 */
internal fun declaredMediaTechnicalMetadata(
    width: Int? = null,
    height: Int? = null,
    resolution: String = "",
    quality: String = "",
    frameRateFPS: Double? = null,
    fileSizeBytes: Long? = null,
    source: String,
    scope: MediaTechnicalScope = MediaTechnicalScope.MEDIA,
    declaredAtMillis: Long? = null,
): Map<String, String> {
    val parsedResolution = parseDeclaredResolution(resolution)
    val safeWidth = width.validVideoDimension() ?: parsedResolution.first
    val safeHeight = height.validVideoDimension() ?: parsedResolution.second
    val qualityTier = declaredQualityTier(quality)
        ?: videoQualityTierForDimensions(safeWidth ?: 0, safeHeight ?: 0)
    val safeFrameRate = frameRateFPS.validFrameRate()
    val safeSize = fileSizeBytes?.takeIf { it in 1..MAX_DECLARED_FILE_SIZE_BYTES }
    if (safeWidth == null && safeHeight == null && qualityTier == null && safeFrameRate == null && safeSize == null) {
        return emptyMap()
    }
    return buildMap {
        safeWidth?.let { put(MEDIA_TECHNICAL_VIDEO_WIDTH, it.toString()) }
        safeHeight?.let { put(MEDIA_TECHNICAL_VIDEO_HEIGHT, it.toString()) }
        qualityTier?.let { put(MEDIA_TECHNICAL_VIDEO_QUALITY, it.name) }
        safeFrameRate?.let { put(MEDIA_TECHNICAL_FRAME_RATE_FPS, it.toString()) }
        safeSize?.let { put(MEDIA_TECHNICAL_SIZE_BYTES, it.toString()) }
        put(MEDIA_TECHNICAL_SOURCE, source.normalizedTechnicalSource())
        put(MEDIA_TECHNICAL_SCOPE, scope.name)
        declaredAtMillis?.takeIf { it >= 0L }?.let { put(MEDIA_TECHNICAL_OBSERVED_AT, it.toString()) }
    }
}

private fun resolveMediaTechnicalInfo(
    metadata: Map<String, String>,
    observedWidth: Int?,
    observedHeight: Int?,
    observedSource: String,
    observedAt: Long?,
): MediaTechnicalInfo? {
    val previewExpired = observedSource == MEDIA3_PREVIEW_SOURCE &&
        (observedAt == null || System.currentTimeMillis() - observedAt > PREVIEW_VIDEO_OBSERVATION_TTL_MS)
    val safeObservedWidth = observedWidth.validVideoDimension().takeUnless { previewExpired }
    val safeObservedHeight = observedHeight.validVideoDimension().takeUnless { previewExpired }
    val hasObservedDimensions = safeObservedWidth != null || safeObservedHeight != null
    val declaredWidth = metadata.technicalValue(
        MEDIA_TECHNICAL_VIDEO_WIDTH,
        "technical.video_width",
    ).toIntOrNull().validVideoDimension()
    val declaredHeight = metadata.technicalValue(
        MEDIA_TECHNICAL_VIDEO_HEIGHT,
        "technical.video_height",
    ).toIntOrNull().validVideoDimension()
    val declaredTier = declaredQualityTier(
        metadata.technicalValue(MEDIA_TECHNICAL_VIDEO_QUALITY, "technical.video_quality"),
    )
    val width = if (hasObservedDimensions) safeObservedWidth else declaredWidth
    val height = if (hasObservedDimensions) safeObservedHeight else declaredHeight
    val dimensionTier = videoQualityTierForDimensions(width ?: 0, height ?: 0)
    val evidence = when {
        hasObservedDimensions && dimensionTier != null && observedSource == MEDIA3_MANIFEST_SOURCE -> VideoQualityEvidence.MANIFEST_ADVERTISED
        hasObservedDimensions && dimensionTier != null -> VideoQualityEvidence.MEDIA3_OBSERVED
        dimensionTier != null -> VideoQualityEvidence.DECLARED_DIMENSIONS
        declaredTier != null -> VideoQualityEvidence.DECLARED_QUALITY
        else -> null
    }
    val tier = dimensionTier ?: declaredTier
    val size = metadata.technicalValue(MEDIA_TECHNICAL_SIZE_BYTES, "technical.size_bytes")
        .toLongOrNull()
        ?.takeIf { it in 1..MAX_DECLARED_FILE_SIZE_BYTES }
    val frameRateFPS = metadata.technicalValue(
        MEDIA_TECHNICAL_FRAME_RATE_FPS,
        "technical.frame_rate_fps",
    ).toDoubleOrNull().validFrameRate()
    if (tier == null && frameRateFPS == null && size == null) return null
    val declaredSource = metadata.technicalValue(MEDIA_TECHNICAL_SOURCE, "technical.source")
    val declaredScope = runCatching {
        MediaTechnicalScope.valueOf(
            metadata.technicalValue(MEDIA_TECHNICAL_SCOPE, "technical.scope").uppercase(Locale.ROOT),
        )
    }.getOrDefault(MediaTechnicalScope.MEDIA)
    return MediaTechnicalInfo(
        width = width,
        height = height,
        qualityTier = tier,
        qualityEvidence = evidence,
        // The preview may use a different rendition from the provider's declared frame rate.
        frameRateFPS = frameRateFPS.takeUnless { hasObservedDimensions && observedSource in setOf(MEDIA3_PREVIEW_SOURCE, MEDIA3_MANIFEST_SOURCE, MEDIA3_SINGLE_RENDITION_SOURCE) },
        fileSizeBytes = size,
        source = if (hasObservedDimensions) {
            observedSource.trim().ifBlank { "MEDIA3_SELECTED_TRACK" }
        } else {
            declaredSource.ifBlank { "PROVIDER_DECLARED" }
        },
        scope = declaredScope,
        declaredAtMillis = metadata.technicalValue(
            MEDIA_TECHNICAL_OBSERVED_AT,
            "technical.observed_at",
        ).toLongOrNull()?.takeIf { it >= 0L },
    )
}

private fun MediaTechnicalInfo.identityKey(): String = buildList {
    width?.let { add("w=$it") }
    height?.let { add("h=$it") }
    qualityTier?.let { add("q=${it.name}") }
    frameRateFPS?.let { add("fps=$it") }
    fileSizeBytes?.let { add("b=$it") }
    minimumEpisodeSizeBytes?.let { add("min=$it") }
    maximumEpisodeSizeBytes?.let { add("max=$it") }
}.joinToString(";")

private fun VideoQualityEvidence?.strength(): Int = when (this) {
    VideoQualityEvidence.MEDIA3_OBSERVED -> 4
    VideoQualityEvidence.MANIFEST_ADVERTISED -> 3
    VideoQualityEvidence.DECLARED_DIMENSIONS -> 2
    VideoQualityEvidence.DECLARED_QUALITY -> 1
    null -> 0
}

private fun String.measurementStrength(): Int = when (trim().uppercase(Locale.ROOT)) {
    "FFPROBE", "MEDIA3_SELECTED_TRACK" -> 1
    else -> 0
}

private fun declaredQualityTier(raw: String): VideoQualityTier? {
    val normalized = raw.trim().uppercase(Locale.ROOT)
        .replace("_", "")
        .replace("-", "")
        .replace(" ", "")
    return when (normalized) {
        "UHD8K", "8K", "4320P" -> VideoQualityTier.UHD_8K
        "UHD4K", "4K", "UHD", "ULTRAHD", "2160P" -> VideoQualityTier.UHD_4K
        "QHD", "1440P" -> VideoQualityTier.QHD
        "FULLHD", "FHD", "1080P" -> VideoQualityTier.FULL_HD
        "HD", "720P" -> VideoQualityTier.HD
        "SD", "576P", "480P" -> VideoQualityTier.SD
        else -> numericVerticalResolutionRegex
            .matchEntire(raw.trim().lowercase(Locale.ROOT))
            ?.groupValues
            ?.getOrNull(1)
            ?.toIntOrNull()
            ?.let { height -> videoQualityTierForDimensions(0, height) }
    }
}

private fun parseDeclaredResolution(raw: String): Pair<Int?, Int?> {
    val match = dimensionPairRegex.matchEntire(raw.trim())
    if (match != null) {
        return match.groupValues[1].toIntOrNull().validVideoDimension() to
            match.groupValues[2].toIntOrNull().validVideoDimension()
    }
    val height = numericVerticalResolutionRegex.matchEntire(raw.trim().lowercase(Locale.ROOT))
        ?.groupValues
        ?.getOrNull(1)
        ?.toIntOrNull()
        .validVideoDimension()
    return null to height
}

private fun Int?.validVideoDimension(): Int? = this?.takeIf { it in 1..MAX_DECLARED_VIDEO_DIMENSION }

private fun Double?.validFrameRate(): Double? = this
    ?.takeIf { it.isFinite() && it > 0.0 && it <= MAX_DECLARED_FRAME_RATE_FPS }
    ?.let { kotlin.math.round(it * 1_000.0) / 1_000.0 }

private fun Map<String, String>.technicalValue(vararg keys: String): String =
    keys.firstNotNullOfOrNull { key -> get(key)?.trim()?.takeIf(String::isNotBlank) }.orEmpty()

private fun String.normalizedTechnicalSource(): String = trim()
    .uppercase(Locale.ROOT)
    .replace(technicalSourceSeparatorsRegex, "_")
    .takeIf(technicalSourceRegex::matches)
    ?: "PROVIDER_DECLARED"

private fun formatByteSize(bytes: Long): String {
    val units = arrayOf("B", "KB", "MB", "GB", "TB")
    var value = bytes.toDouble()
    var unit = 0
    while (value >= 1_000.0 && unit < units.lastIndex) {
        value /= 1_000.0
        unit++
    }
    val rawFormatted = when {
        unit == 0 -> return "$bytes ${units[unit]}"
        value >= 100 -> String.format(Locale.US, "%.0f", value)
        value >= 10 -> String.format(Locale.US, "%.1f", value)
        else -> String.format(Locale.US, "%.2f", value)
    }
    val formatted = if ('.' in rawFormatted) rawFormatted.trimEnd('0').trimEnd('.') else rawFormatted
    return "$formatted ${units[unit]}"
}

private fun formatFrameRate(frameRateFPS: Double): String {
    val roundedInteger = kotlin.math.round(frameRateFPS)
    val value = if (kotlin.math.abs(frameRateFPS - roundedInteger) < 0.005) {
        roundedInteger.toLong().toString()
    } else {
        String.format(Locale.US, "%.2f", frameRateFPS).trimEnd('0').trimEnd('.')
    }
    return "$value fps"
}

private const val MAX_DECLARED_VIDEO_DIMENSION = 16_384
private const val MAX_DECLARED_FRAME_RATE_FPS = 240.0
private const val MAX_DECLARED_FILE_SIZE_BYTES = 1_125_899_906_842_624L // 1 PiB
private const val MEDIA_TECHNICAL_PREFIX = "technical:"
private val dimensionPairRegex = Regex("^(\\d{1,5})\\s*[x×]\\s*(\\d{1,5})$", RegexOption.IGNORE_CASE)
private val numericVerticalResolutionRegex = Regex("^(\\d{3,5})p$")
private val technicalSourceSeparatorsRegex = Regex("[^A-Za-z0-9]+")
private val technicalSourceRegex = Regex("^[A-Z0-9_]{1,64}$")

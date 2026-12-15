package dev.mohamed.openiptv.domain

import java.util.Locale
import kotlin.math.pow

/** Live channels are repeatable choices, not completed VOD works. No network or fuzzy title matching. */
internal object LiveRecommendations {
    private const val DAY_MS = 86_400_000L
    /**
     * Interest that counts as the viewer's own choice of a channel that is not television: a
     * favorite, or watching it within about two weeks. A zap months ago does not.
     */
    private const val CHOSEN_INTEREST = 0.75
    private const val HEALTH_STATUS = "openiptv:health_status"
    private val unknownGuideIds = setOf("0", "none", "null", "unknown")
    private val unknownProgrammeTitles = setOf(
        "program", "programme", "no information", "no information available",
        "no programme information", "no programme information available",
        "no program information", "no program information available", "no data", "unknown",
    )

    fun eligible(entry: MediaEntry, includeLocked: Boolean): Boolean =
        entry.isLive && !entry.hidden && !entry.userHidden && (includeLocked || !entry.locked) &&
            // Divider rows and empty event slots are listed as channels but show nothing.
            !LiveChannels.isPlaceholder(entry.name)

    private fun recency(entry: MediaEntry, now: Long): Double {
        val playedAt = entry.lastPlayedAt ?: return 0.0
        if (playedAt <= 0L || playedAt > now + 300_000L) return 0.0
        val days = (now - playedAt).coerceAtLeast(0L).toDouble() / DAY_MS
        return if (days > 90.0) 0.0 else 0.5.pow(days / 7.0)
    }

    private fun interest(entry: MediaEntry, now: Long): Double =
        (if (entry.favorite) 6.0 else 0.0) + 3.0 * recency(entry, now)

    /**
     * EPG identity is provider-scoped. Names alone never merge different feeds or languages. Guide
     * ids compare without case: providers write one id as "SkySportsMainEvent.uk" on some copies and
     * "skysportsmainevent.uk" on others.
     */
    private fun channelKey(entry: MediaEntry): Pair<Long, String> {
        val guideId = entry.epgChannelId.trim().lowercase(Locale.ROOT)
        val hasGuideId = guideId.isNotEmpty() && guideId !in unknownGuideIds
        return entry.providerId to if (hasGuideId) "epg:$guideId" else "media:${entry.id}"
    }

    /**
     * Whether a channel may be suggested. The viewer's own choice always counts. Otherwise a loop,
     * scenery, radio or adult channel never does; an event slot only while its guide shows something
     * on; a channel the catalog could not place only with evidence of its own (a familiar category or
     * a programme on now). Real channels, and sources the catalog does not label, fill the rest.
     *
     * A [stale] copy, cached before its source labelled channels, may be a loop: an old play does
     * not choose it, as for a loop, though evidence of its own still counts.
     */
    private fun suggestible(
        kind: LiveKind?,
        chosen: Double,
        evidence: Double,
        onNow: Boolean,
        stale: Boolean,
    ): Boolean = when {
        kind?.onlyWhenChosen == true -> chosen >= CHOSEN_INTEREST
        stale -> chosen >= CHOSEN_INTEREST || evidence > 0.0
        chosen > 0.0 || kind == null || kind == LiveKind.LINEAR -> true
        kind == LiveKind.EVENT -> onNow
        else -> evidence > 0.0
    }

    /**
     * Whether a category sample holds something worth discovering: a real channel, or any channel
     * from a source that does not label its channels ([labelled] false).
     */
    fun discoverable(entry: MediaEntry, labelled: Boolean): Boolean =
        entry.liveKind(labelled).let { it == null || it == LiveKind.LINEAR }

    fun preferredCategories(
        signals: List<MediaEntry>,
        now: Long,
        includeLocked: Boolean,
    ): List<Pair<Long, String>> = categoryAffinity(signals, now, includeLocked)
        .entries.sortedWith(compareByDescending<Map.Entry<Pair<Long, String>, Double>> { it.value }
            .thenBy { it.key.first }.thenBy { it.key.second })
        .map { it.key }

    private fun categoryAffinity(
        signals: List<MediaEntry>,
        now: Long,
        includeLocked: Boolean,
    ): Map<Pair<Long, String>, Double> = signals.asSequence()
        .filter { eligible(it, includeLocked) && it.categoryRemoteId.isNotBlank() }
        .groupBy { it.providerId to it.categoryRemoteId }
        // A burst of channel zapping or duplicate offers cannot multiply a category's influence.
        .mapValues { (_, entries) -> entries.maxOf { interest(it, now) } }
        .filterValues { it > 0.05 }

    private fun genres(value: String): List<String> = value.split('/', ',', ';', '|')
        .map { it.trim().lowercase(Locale.ROOT) }.filter { it.isNotEmpty() }.distinct().take(8)

    private fun programmeTitle(value: String): String = value.trim().lowercase(Locale.ROOT)
        .takeUnless { it.length < 4 || it in unknownProgrammeTitles }
        .orEmpty()

    private fun programmeAffinity(
        signals: List<MediaEntry>,
        watchedPrograms: Map<String, Program>,
        now: Long,
        includeLocked: Boolean,
    ): Map<String, Double> = buildMap {
        signals.filter { eligible(it, includeLocked) }.forEach { entry ->
            genres(entry.genre).forEach { genre ->
                val key = "genre:$genre"
                put(key, maxOf(get(key) ?: 0.0, (interest(entry, now) / 6.0).coerceAtMost(1.0)))
            }
            val viewedAt = entry.lastPlayedAt ?: return@forEach
            val programme = watchedPrograms[entry.id]?.takeIf {
                it.providerId == entry.providerId && it.isNow(viewedAt)
            } ?: return@forEach
            val weight = recency(entry, now)
            genres(programme.category).forEach { genre ->
                val key = "genre:$genre"
                put(key, maxOf(get(key) ?: 0.0, weight))
            }
            programmeTitle(programme.title).takeIf { it.isNotBlank() }?.let { title ->
                val key = "title:$title"
                put(key, maxOf(get(key) ?: 0.0, weight))
            }
        }
    }

    fun rank(
        candidates: List<MediaEntry>,
        signals: List<MediaEntry> = candidates,
        programs: Map<String, List<Program>> = emptyMap(),
        now: Long,
        watchedPrograms: Map<String, Program> = emptyMap(),
        includeLocked: Boolean = true,
        limit: Int = 30,
        /** A caller that keeps cards on screen filters off-air channels itself. */
        includeOffAir: Boolean = false,
    ): List<MediaEntry> {
        if (limit <= 0) return emptyList()
        val affinity = categoryAffinity(signals, now, includeLocked)
        val programmeTaste = programmeAffinity(signals, watchedPrograms, now, includeLocked)
        // A source that labels some channels labels all of them; its unlabelled copies are stale.
        val labelling = (candidates.asSequence() + signals.asSequence())
            .filter(MediaEntry::hasCatalogLiveKind).mapTo(hashSetOf(), MediaEntry::providerId)
        val directInterest = signals.asSequence().filter { eligible(it, includeLocked) }
            .groupBy(::channelKey).mapValues { (_, entries) -> entries.maxOf { interest(it, now) } }
        data class Candidate(val entry: MediaEntry, val score: Double)
        val remaining = candidates.asSequence().filter {
            eligible(it, includeLocked) && !it.metadata[HEALTH_STATUS].equals("error", ignoreCase = true) &&
                (includeOffAir || !it.isLiveOffAir(now))
        }
            .distinctBy(MediaEntry::id)
            .mapNotNull { entry ->
                val current = programs[entry.id].orEmpty().firstOrNull {
                    it.providerId == entry.providerId && it.isNow(now)
                }
                // A modest boost for programmes with time left; missing EPG is not a penalty.
                val guideBoost = current?.let {
                    val remaining = (it.endAt - now).toDouble()
                    val duration = (it.endAt - it.startAt).toDouble()
                    if (remaining >= 5 * 60_000L) 0.4 + 0.4 * (remaining / duration).coerceIn(0.0, 1.0)
                    else 0.0
                } ?: 0.0
                val programmeBoost = current?.let { programme ->
                    val genreMatch = genres(programme.category).maxOfOrNull { programmeTaste["genre:$it"] ?: 0.0 } ?: 0.0
                    val titleMatch = programmeTaste["title:" + programmeTitle(programme.title)] ?: 0.0
                    // Do not recommend joining the final seconds solely because a show matches.
                    (genreMatch + 2.0 * titleMatch) * ((programme.endAt - now) / 600_000.0).coerceIn(0.0, 1.0)
                } ?: 0.0
                val healthPenalty = when (entry.metadata[HEALTH_STATUS]?.lowercase(Locale.ROOT)) {
                    "warning" -> 1.5
                    else -> 0.0
                }
                val chosen = maxOf(interest(entry, now), directInterest[channelKey(entry)] ?: 0.0)
                val familiar = (affinity[entry.providerId to entry.categoryRemoteId] ?: 0.0).coerceAtMost(6.0) / 3.0
                val evidence = familiar + guideBoost + programmeBoost
                val labelled = entry.providerId in labelling
                val stale = labelled && !entry.hasCatalogLiveKind()
                val kind = entry.liveKind(labelled)
                if (!suggestible(kind, chosen, evidence, onNow = current != null, stale = stale)) return@mapNotNull null
                Candidate(entry, chosen + evidence - healthPenalty)
            }
            .sortedByDescending(Candidate::score)
            .distinctBy { channelKey(it.entry) }
            .toMutableList()
        val categoryCounts = mutableMapOf<Pair<Long, String>, Int>()
        val providerCounts = mutableMapOf<Long, Int>()
        return buildList {
            repeat(minOf(limit, remaining.size)) {
                val best = remaining.maxBy { candidate ->
                    val entry = candidate.entry
                    val categoryCount = if (entry.categoryRemoteId.isBlank()) 0
                        else categoryCounts[entry.providerId to entry.categoryRemoteId] ?: 0
                    candidate.score - 1.25 * categoryCount - 0.15 * (providerCounts[entry.providerId] ?: 0)
                }
                remaining.remove(best)
                add(best.entry)
                val key = best.entry.providerId to best.entry.categoryRemoteId
                categoryCounts[key] = (categoryCounts[key] ?: 0) + 1
                providerCounts[best.entry.providerId] = (providerCounts[best.entry.providerId] ?: 0) + 1
            }
        }
    }
}

package dev.mohamed.openiptv.domain

/**
 * The catalog's Live TV directory: every live stream grouped into one channel per country and
 * broadcaster ("TNT Sports 1" once, not its seventeen HD, RAW, HEVC and VIP copies), with a
 * clean name, a genre, its streams best first, and what is on now and next.
 *
 * The catalog builds it because only the catalog sees the whole lineup (tens of thousands of
 * streams), its guide and the kind of programming each stream carries.
 */
data class LiveDirectory(
    val providerId: Long,
    val version: String,
    val regions: List<LiveRegion>,
    val genres: List<LiveGenre>,
) {
    fun region(id: String?): LiveRegion? = id?.let { wanted -> regions.firstOrNull { it.id.equals(wanted, ignoreCase = true) } }
}

/** A country (or language) collection: "UK", "AR", "US". [genres] counts its channels per genre. */
data class LiveRegion(
    val id: String,
    val name: String,
    val flag: String = "",
    val channels: Int = 0,
    val genres: Map<String, Int> = emptyMap(),
)

data class LiveGenre(val id: String, val name: String)

/** One channel as the viewer knows it, with every copy the provider streams it under. */
data class LiveChannel(
    /** Opaque, stable across catalog publishes. */
    val id: String,
    val providerId: Long,
    val name: String,
    val region: String,
    val genre: String,
    /** The catalog's [LiveKind] wire value ("linear", "loop", ...). */
    val kind: String = "",
    /** "+1" and similar time-shifted copies of another channel. */
    val timeshift: Boolean = false,
    val logoUrl: String = "",
    /** Best first. A lookup by media id puts the matched stream first. */
    val streams: List<MediaEntry>,
    /** How many streams the catalog has for the channel; [streams] may hold only the best few. */
    val streamCount: Int = streams.size,
    /** The local media id a lookup by media id matched, when the request named one. */
    val matchedMediaId: String? = null,
    /** Now and next, start order; empty when the channel has no guide. */
    val programs: List<Program> = emptyList(),
) {
    /** The stream OK plays. */
    val best: MediaEntry get() = streams.first()

    fun nowProgram(now: Long): Program? = programs.firstOrNull { it.isNow(now) }

    /** The programme after the current one, or the first upcoming one between programmes. */
    fun nextProgram(now: Long): Program? = programs.firstOrNull { it.startAt > now }
}

internal val LiveChannel.liveKind: LiveKind? get() = LiveKind.fromWire(kind)

data class LiveChannelPage(
    val providerId: Long,
    val version: String,
    val items: List<LiveChannel>,
    val nextCursor: String?,
    val total: Int,
)

/** Genre ids the catalog uses; the directory names them. */
object LiveGenres {
    const val SPORTS = "sports"
    const val NEWS = "news"
    const val ENTERTAINMENT = "entertainment"
    const val MOVIES = "movies"
    const val KIDS = "kids"
    const val DOCUMENTARY = "documentary"
    const val MUSIC = "music"
    const val LIFESTYLE = "lifestyle"
    const val RELIGION = "religion"
    const val LOOPS = "loops"
    const val RADIO = "radio"
}

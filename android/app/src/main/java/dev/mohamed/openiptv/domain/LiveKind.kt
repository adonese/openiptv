package dev.mohamed.openiptv.domain

import java.text.Normalizer
import java.util.Locale

/**
 * What a live channel carries, as the catalog server labels it (`live_kind`). Large lineups list
 * "24/7" loops of one show, streaming libraries dressed as channels, relax scenery and radio beside
 * real channels. Only the catalog can tell them apart reliably: it sees the whole lineup, its guide
 * and the library the loops replay.
 */
internal const val METADATA_LIVE_KIND = "openiptv:live_kind"

internal enum class LiveKind(val wire: String) {
    LINEAR("linear"),
    EVENT("event"),
    LOOP("loop"),
    AMBIENT("ambient"),
    RADIO("radio"),
    ADULT("adult"),
    PLACEHOLDER("placeholder"),
    UNKNOWN("unknown"),
    ;

    /** Not television programming: suggested only when the viewer chose the channel themselves. */
    val onlyWhenChosen: Boolean
        get() = this == LOOP || this == AMBIENT || this == RADIO || this == ADULT || this == PLACEHOLDER

    companion object {
        fun fromWire(value: String?): LiveKind? {
            val wire = value?.trim()?.lowercase(Locale.ROOT) ?: return null
            return entries.firstOrNull { it.wire == wire }
        }
    }
}

private val loopName = Regex("""(^|[^\d/])24\s*/\s*7($|[^\d/])""")
private val partTimeName = Regex("""\bnot\s*24\s*/\s*7""")
private val ambientName = Regex("""\b(relax|fireplace|aquarium|ambient|ambience|screensaver)\b""")

/**
 * The catalog's label. A source the catalog does not label falls back to what the channel's own
 * name says ("24/7: 30 ROCK", "RX: RELAX MOROCCO"); "[NOT 24/7]" marks a part-time channel, not a
 * loop. Null when nothing is known.
 */
internal fun MediaEntry.hasCatalogLiveKind(): Boolean = metadata.containsKey(METADATA_LIVE_KIND)

/**
 * As [liveKind], for a channel whose source labels its channels ([labelled]). Such a channel
 * without a label is a copy cached before the source labelled it: it is undecided, not unlabelled.
 */
internal fun MediaEntry.liveKind(labelled: Boolean): LiveKind? =
    liveKind() ?: LiveKind.UNKNOWN.takeIf { labelled && isLive }

internal fun MediaEntry.liveKind(): LiveKind? {
    if (!isLive) return null
    LiveKind.fromWire(metadata[METADATA_LIVE_KIND])?.let { return it }
    val folded = Normalizer.normalize(name, Normalizer.Form.NFKC).lowercase(Locale.ROOT)
    return when {
        loopName.containsMatchIn(folded) && !partTimeName.containsMatchIn(folded) -> LiveKind.LOOP
        ambientName.containsMatchIn(folded) -> LiveKind.AMBIENT
        else -> null
    }
}

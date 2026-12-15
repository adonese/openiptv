package dev.mohamed.openiptv.provider

import dev.mohamed.openiptv.core.string
import dev.mohamed.openiptv.domain.EpisodeFillerKeys
import dev.mohamed.openiptv.domain.EpisodeFillerKind
import java.util.Locale
import org.json.JSONObject

/**
 * Reads the catalog server's optional `filler` episode object (anime filler labels, cross-checked
 * by the server) into [dev.mohamed.openiptv.domain.Episode.metadata] keys. An unknown kind drops
 * the whole label, and only an explicit `skippable: true` on a FILLER or RECAP episode may ever
 * let Skip filler pass over it: a canon episode must never be skipped by mistake.
 */
internal fun episodeFillerMetadata(json: JSONObject): Map<String, String> {
    val filler = json.optJSONObject("filler") ?: return emptyMap()
    val raw = filler.string("kind").trim().uppercase(Locale.ROOT)
    val kind = EpisodeFillerKind.entries.firstOrNull { it.name == raw } ?: return emptyMap()
    return buildMap {
        put(EpisodeFillerKeys.KIND, kind.name)
        if (filler.opt("skippable") == true && (kind == EpisodeFillerKind.FILLER || kind == EpisodeFillerKind.RECAP)) {
            put(EpisodeFillerKeys.SKIPPABLE, "true")
        }
        if (filler.has("number") && !filler.isNull("number")) {
            filler.optInt("number", 0).takeIf { it > 0 }?.let { put(EpisodeFillerKeys.NUMBER, it.toString()) }
        }
    }
}

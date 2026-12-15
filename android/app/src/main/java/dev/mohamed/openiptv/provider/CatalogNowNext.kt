package dev.mohamed.openiptv.provider

import dev.mohamed.openiptv.domain.Program
import dev.mohamed.openiptv.network.HttpException
import java.util.concurrent.ConcurrentHashMap
import org.json.JSONObject

/** Live ids per `GET /v1/media/now-next`; the catalog accepts at most 200. */
internal const val NOW_NEXT_BATCH_SIZE = 200

/**
 * Characters the encoded ids may take in one request. The signed-in transport refuses URLs over
 * 4,096 characters, and 200 ids such as `1:live:1537489` encode to about 4,200.
 */
internal const val NOW_NEXT_MAX_IDS_CHARS = 3_000

/** Splits ids into requests of at most [maxIds] whose encoded list stays within [maxChars]. */
internal fun nowNextBatches(
    serverIds: List<String>,
    encode: (String) -> String,
    maxIds: Int = NOW_NEXT_BATCH_SIZE,
    maxChars: Int = NOW_NEXT_MAX_IDS_CHARS,
): List<List<String>> {
    val separator = encode(",").length
    val batches = mutableListOf<List<String>>()
    var batch = mutableListOf<String>()
    var chars = 0
    serverIds.forEach { id ->
        val cost = encode(id).length
        if (batch.isNotEmpty() && (batch.size >= maxIds || chars + separator + cost > maxChars)) {
            batches += batch
            batch = mutableListOf()
            chars = 0
        }
        chars += if (batch.isEmpty()) cost else separator + cost
        batch += id
    }
    if (batch.isNotEmpty()) batches += batch
    return batches
}

/**
 * Reads a catalog now/next response: per server media id, the programme on now and the one after
 * it, in start order. A channel the catalog has nothing listed for is absent.
 */
internal fun parseNowNextResponse(
    raw: String,
    toProgram: (program: JSONObject, serverMediaId: String, index: Int) -> Program?,
): Map<String, List<Program>> {
    val items = JSONObject(raw).optJSONArray("items") ?: return emptyMap()
    val out = LinkedHashMap<String, List<Program>>()
    for (position in 0 until items.length()) {
        val item = items.optJSONObject(position) ?: continue
        val serverId = item.optString("media_id").trim()
        if (serverId.isEmpty()) continue
        val programs = listOfNotNull(item.optJSONObject("now"), item.optJSONObject("next"))
            .mapIndexedNotNull { index, program -> toProgram(program, serverId, index) }
            .sortedBy(Program::startAt)
        if (programs.isNotEmpty()) out[serverId] = programs
    }
    return out
}

/**
 * Remembers catalogs that cannot serve bulk now/next, so screens go straight to per-channel reads
 * instead of asking again on every refresh. A catalog without the endpoint (an older server) is
 * asked again after an hour, one without a current guide after five minutes, and one that failed
 * otherwise after a minute.
 */
internal class NowNextAvailability(private val clock: () -> Long = System::currentTimeMillis) {
    private val unavailableUntil = ConcurrentHashMap<Any, Long>()

    fun available(key: Any): Boolean = (unavailableUntil[key] ?: Long.MIN_VALUE) <= clock()

    fun recordSuccess(key: Any) {
        unavailableUntil.remove(key)
    }

    fun recordFailure(key: Any, error: Throwable) {
        unavailableUntil[key] = clock() + backoffAfter(error)
    }

    companion object {
        internal const val MISSING_ENDPOINT_BACKOFF_MS = 60L * 60L * 1_000L
        internal const val NO_GUIDE_BACKOFF_MS = 5L * 60L * 1_000L
        internal const val FAILURE_BACKOFF_MS = 60L * 1_000L

        fun backoffAfter(error: Throwable): Long = when ((error as? HttpException)?.statusCode) {
            404, 405, 501 -> MISSING_ENDPOINT_BACKOFF_MS
            503 -> NO_GUIDE_BACKOFF_MS
            else -> FAILURE_BACKOFF_MS
        }
    }
}

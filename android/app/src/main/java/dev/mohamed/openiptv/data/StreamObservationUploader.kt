package dev.mohamed.openiptv.data

import dev.mohamed.openiptv.account.AccountCatalogAccess
import dev.mohamed.openiptv.account.AccountCatalogHttpException
import dev.mohamed.openiptv.account.StaleAccountGenerationException
import org.json.JSONArray
import org.json.JSONObject

/** Transport and queue callbacks keep account/retry behavior independently testable. */
internal class StreamObservationUploader(
    private val base: String,
    private val transport: AccountCatalogAccess,
    private val batch: (String) -> List<QueuedStreamObservation>,
    private val acknowledge: (String, List<String>) -> Unit,
    private val discard: (String, List<String>) -> Unit,
    private val path: String = "/v1/me/stream-observations",
    private val arrayKey: String = "observations",
) {
    suspend fun drain(namespace: String): Boolean {
        if (transport.activeNamespace(base) != namespace) return true
        repeat(10) {
            requireActive(namespace)
            val events = batch(namespace)
            if (events.isEmpty()) return true
            try {
                send(namespace, events)
            } catch (error: AccountCatalogHttpException) {
                if (!error.isPermanentRejection()) throw error
                // Isolate rejected events so one malformed sample cannot block newer history.
                for (event in events) {
                    try {
                        send(namespace, listOf(event))
                    } catch (single: AccountCatalogHttpException) {
                        if (!single.isPermanentRejection()) throw single
                        requireActive(namespace)
                        discard(namespace, listOf(event.id))
                    }
                }
            }
        }
        return false
    }

    private suspend fun send(namespace: String, events: List<QueuedStreamObservation>) {
        requireActive(namespace)
        check(events.all { it.namespace == namespace }) { "Invalid telemetry partition" }
        val body = JSONObject().put("schema_version", 1).put(arrayKey,
            JSONArray().apply { events.forEach { put(JSONObject(it.payload)) } }).toString()
        val response = transport.sendJson("$base$path", "POST", body, namespace)
            ?: throw StaleAccountGenerationException()
        val ids = decodeStreamObservationAcknowledgement(response.body, events.map { it.id })
        requireActive(namespace)
        if (response.namespace != namespace) throw StaleAccountGenerationException()
        acknowledge(namespace, ids)
    }

    private fun requireActive(namespace: String) {
        if (transport.activeNamespace(base) != namespace || !transport.isActive(namespace)) {
            throw StaleAccountGenerationException()
        }
    }

    private fun AccountCatalogHttpException.isPermanentRejection(): Boolean =
        !retryable && statusCode in setOf(400, 409, 413, 422)
}

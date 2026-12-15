package dev.mohamed.openiptv.network

import android.util.Base64
import dev.mohamed.openiptv.account.AccountCatalogAccess
import dev.mohamed.openiptv.account.LEGACY_PERSONALIZATION_NAMESPACE
import dev.mohamed.openiptv.account.isAccountPersonalizationNamespace
import dev.mohamed.openiptv.core.UrlTools
import dev.mohamed.openiptv.data.DEFAULT_PERSONALIZATION_PROFILE_ID
import dev.mohamed.openiptv.data.PendingPersonalizationInteraction
import dev.mohamed.openiptv.data.PersonalizationInteractionType
import dev.mohamed.openiptv.domain.ProviderProfile
import dev.mohamed.openiptv.domain.ProviderSecrets
import java.net.URI
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import org.json.JSONArray
import org.json.JSONObject

data class PersonalizationInteractionResult(
    val eventId: String,
    val stored: Boolean,
    val duplicate: Boolean,
    val stateApplied: Boolean,
    val canonicalEventAt: String,
)

data class PersonalizationInteractionBatchResponse(
    val profileId: String,
    val results: List<PersonalizationInteractionResult>,
)

/** A locally persisted event cannot satisfy the frozen server contract and must not be dropped. */
class PersonalizationOutboxBlockedException(message: String) : IllegalStateException(message)

/** The server returned an unsafe or internally inconsistent acknowledgement; retry the batch. */
class PersonalizationInteractionProtocolException(message: String) : IllegalStateException(message)

/**
 * Credential-safe client for the bounded `/v1/interactions` protocol.
 *
 * Only typed, allowlisted event fields are serialized. The local context map, payload hash,
 * provider URL, playback URL, and authentication material can never enter the JSON body.
 */
class PersonalizationInteractionClient(
    private val profile: ProviderProfile,
    private val secrets: ProviderSecrets,
    private val http: HttpClient,
    private val accountCatalogAccess: AccountCatalogAccess? = null,
) {
    private val base = normalizeBase(profile.serverUrl.ifBlank { profile.playlistUrl })

    suspend fun post(
        interactions: List<PendingPersonalizationInteraction>,
    ): PersonalizationInteractionBatchResponse {
        require(interactions.size in 1..MAX_BATCH_SIZE) {
            "Personalization interaction batch must contain between 1 and $MAX_BATCH_SIZE events"
        }
        require(base.isValidHttpBaseUrl()) { "Catalog server URL is required" }
        interactions.forEach { interaction ->
            require(interaction.event.scope.providerId == profile.id) {
                "Personalization batch cannot cross provider boundaries"
            }
            require(interaction.event.scope.profileId == interactions.first().event.scope.profileId) {
                "Personalization batch cannot cross account namespaces"
            }
        }
        val requestedIds = interactions.mapTo(linkedSetOf()) { it.event.eventId }
        if (requestedIds.size != interactions.size) {
            throw PersonalizationOutboxBlockedException("Personalization batch repeats an event id")
        }
        val namespace = interactions.first().event.scope.profileId
        val authenticated = namespace.isAccountPersonalizationNamespace()
        val raw = if (authenticated) {
            val access = accountCatalogAccess
                ?: throw PersonalizationOutboxBlockedException("Signed-in personalization requires account authorization")
            if (access.activeNamespace(base) != namespace) {
                throw PersonalizationOutboxBlockedException("Personalization account is no longer active")
            }
            access.sendJson(
                url = "$base/v1/me/interactions",
                method = "POST",
                body = encodePersonalizationInteractionBatch(interactions, includeProfileId = false),
                expectedNamespace = namespace,
            )?.body ?: throw PersonalizationOutboxBlockedException(
                "Signed-in personalization target is not trusted",
            )
        } else {
            http.awaitJson(
                url = "$base/v1/interactions",
                json = encodePersonalizationInteractionBatch(interactions, includeProfileId = true),
                headers = requestHeaders(),
            )
        }
        return decodePersonalizationInteractionResponse(
            raw = raw,
            requestedIds = requestedIds,
            localNamespace = namespace,
            authenticated = authenticated,
        )
    }

    private fun requestHeaders(): Map<String, String> = buildMap {
        if (profile.userAgent.isNotBlank()) put("User-Agent", profile.userAgent)
        putAll(secrets.customHeaders)
        if (keys.none { it.equals("Authorization", ignoreCase = true) }) {
            when {
                secrets.accessToken.isNotBlank() -> put("Authorization", "Bearer ${secrets.accessToken.trim()}")
                secrets.username.isNotBlank() || secrets.password.isNotBlank() -> {
                    val raw = "${secrets.username}:${secrets.password}"
                    put("Authorization", "Basic ${Base64.encodeToString(raw.toByteArray(), Base64.NO_WRAP)}")
                }
            }
        }
        // The endpoint rejects ambiguous media types. Put this last so a custom header cannot
        // accidentally turn the body into a different content type.
        put("Content-Type", "application/json; charset=utf-8")
        put("Accept", "application/json")
    }

    private fun normalizeBase(raw: String): String = UrlTools.normalizeServerUrl(raw)
        .trimEnd('/')
        .substringBefore("/openapi.yaml")
        .substringBefore("/v1/")
        .removeSuffix("/v1")
        .trimEnd('/')

    private fun String.isValidHttpBaseUrl(): Boolean {
        if (isBlank()) return false
        val uri = runCatching { URI(this) }.getOrNull() ?: return false
        return uri.scheme?.lowercase(Locale.US) in setOf("http", "https") && !uri.host.isNullOrBlank()
    }

    companion object {
        const val MAX_BATCH_SIZE = 50
    }
}

internal fun encodePersonalizationInteractionBatch(
    interactions: List<PendingPersonalizationInteraction>,
    includeProfileId: Boolean = true,
): String = JSONObject()
    .apply {
        if (includeProfileId) put("profile_id", DEFAULT_PERSONALIZATION_PROFILE_ID)
    }
    .put(
        "events",
        JSONArray().also { events ->
            interactions.forEach { interaction -> events.put(interaction.toWireJson()) }
        },
    )
    .toString()

internal fun encodeAccountRecommendationEvents(
    interactions: List<PendingPersonalizationInteraction>,
): JSONArray = JSONObject(
    encodePersonalizationInteractionBatch(interactions, includeProfileId = false),
).getJSONArray("events")

private fun PendingPersonalizationInteraction.toWireJson(): JSONObject {
    val event = event
    val context = event.context
    val authenticated = event.scope.profileId.isAccountPersonalizationNamespace()
    if (
        !authenticated &&
        event.scope.profileId != DEFAULT_PERSONALIZATION_PROFILE_ID &&
        event.scope.profileId != LEGACY_PERSONALIZATION_NAMESPACE
    ) {
        throw PersonalizationOutboxBlockedException("Personalization event crossed the profile boundary")
    }
    val eventId = event.eventId.wireIdentifier("event_id", 128, required = true)
    val installationId = event.installationId.wireIdentifier("installation_id", 128, required = true)
    val sessionId = event.sessionId.wireIdentifier("session_id", 128, required = true)
    val canonicalWorkId = event.canonicalWorkId.wireIdentifier("canonical_work_id", 256)
    val mediaId = event.playableMediaId.wireIdentifier("media_id", 256)
    val deliveryId = event.deliveryId.wireIdentifier("delivery_id", 128)
    val snapshotId = event.snapshotId.wireIdentifier("snapshot_id", 128)
    val modelVersion = event.algorithmVersion.wireIdentifier("model_version", 128)
    val sectionId = event.sectionId.wireIdentifier("section_id", 128)
    if (event.rank != null && event.rank !in 0..1_000) {
        throw PersonalizationOutboxBlockedException("Personalization event contains an invalid rank")
    }
    val itemId = context.identifier(WIRE_ITEM_ID, 128)
    val offerId = context.identifier(WIRE_OFFER_ID, 256)
    val undoEventId = context.identifier(WIRE_UNDO_EVENT_ID, 128)
    val rowIndex = context.optionalInt(WIRE_ROW_INDEX, 0..1_000)
    val positionMs = context.optionalLong(WIRE_POSITION_MS, 0L..MAX_PLAYBACK_MS)
    val durationMs = context.optionalLong(WIRE_DURATION_MS, 0L..MAX_PLAYBACK_MS)
    val engagedMs = context.optionalLong(WIRE_ENGAGED_MS, 0L..MAX_ENGAGED_MS)
    val failureCategory = context.identifier(WIRE_FAILURE_CATEGORY, 64)
    val failureCode = context.identifier(WIRE_FAILURE_CODE, 64)
    val failureHttpStatus = context.optionalInt(WIRE_FAILURE_HTTP_STATUS, 100..599)

    validateWireRequirements(
        type = event.type,
        hasContentTarget = canonicalWorkId != null || mediaId != null || offerId != null,
        hasPlayableTarget = mediaId != null || offerId != null,
        itemId = itemId,
        deliveryId = deliveryId,
        engagedMs = engagedMs,
        positionMs = positionMs,
        durationMs = durationMs,
        failureCategory = failureCategory,
        undoEventId = undoEventId,
    )

    return JSONObject()
        .put("event_id", eventId)
        .apply { if (!authenticated) put("profile_id", DEFAULT_PERSONALIZATION_PROFILE_ID) }
        .put("installation_id", installationId)
        .put("session_id", sessionId)
        .putIfNotBlank("canonical_work_id", canonicalWorkId)
        .putIfNotBlank("offer_id", offerId)
        .putIfNotBlank("media_id", mediaId)
        .putIfNotBlank("item_id", itemId)
        .putIfNotBlank("delivery_id", deliveryId)
        .putIfNotBlank("snapshot_id", snapshotId)
        .putIfNotBlank("model_version", modelVersion)
        .putIfNotBlank("section_id", sectionId)
        .putIfNotNull("row_index", rowIndex)
        .putIfNotNull("rank", event.rank)
        .put("event_type", event.type.name.lowercase(Locale.US))
        .put("event_at", formatInteractionInstant(event.occurredAt))
        .putIfNotNull("position_ms", positionMs)
        .putIfNotNull("duration_ms", durationMs)
        .putIfNotNull("engaged_ms", engagedMs)
        .putIfNotBlank("failure_category", failureCategory)
        .putIfNotBlank("failure_code", failureCode)
        .putIfNotNull("failure_http_status", failureHttpStatus)
        .putIfNotBlank("undo_event_id", undoEventId)
}

private fun validateWireRequirements(
    type: PersonalizationInteractionType,
    hasContentTarget: Boolean,
    hasPlayableTarget: Boolean,
    itemId: String?,
    deliveryId: String?,
    engagedMs: Long?,
    positionMs: Long?,
    durationMs: Long?,
    failureCategory: String?,
    undoEventId: String?,
) {
    fun blocked(reason: String): Nothing = throw PersonalizationOutboxBlockedException(reason)
    when (type) {
        PersonalizationInteractionType.RECOMMENDATION_EXPOSURE -> {
            if (!hasContentTarget || itemId == null || deliveryId.isNullOrBlank()) {
                blocked("Recommendation exposure is missing its delivery identity")
            }
        }
        PersonalizationInteractionType.DETAILS_OPEN,
        PersonalizationInteractionType.SEARCH_SELECTION,
        PersonalizationInteractionType.FAVORITE,
        PersonalizationInteractionType.LOVED_IT,
        PersonalizationInteractionType.LIKED_IT,
        PersonalizationInteractionType.NOT_MY_THING,
        PersonalizationInteractionType.CLEAR_RATING,
        PersonalizationInteractionType.MORE_LIKE_THIS,
        PersonalizationInteractionType.NOT_INTERESTED,
        PersonalizationInteractionType.ALREADY_WATCHED,
        -> if (!hasContentTarget) blocked("Content interaction is missing its target")
        PersonalizationInteractionType.PLAYBACK_START,
        PersonalizationInteractionType.REMOVE_CONTINUE_WATCHING,
        -> if (!hasPlayableTarget) blocked("Playback interaction is missing its playable target")
        PersonalizationInteractionType.QUALIFIED_PLAY -> {
            if (!hasPlayableTarget || engagedMs == null || engagedMs <= 0L) {
                blocked("Qualified play is missing its engagement measurement")
            }
        }
        PersonalizationInteractionType.PROGRESS -> {
            if (!hasPlayableTarget || positionMs == null || durationMs == null || durationMs <= 0L) {
                blocked("Progress interaction is missing its playback measurements")
            }
        }
        PersonalizationInteractionType.COMPLETION -> {
            if (!hasPlayableTarget || durationMs == null || durationMs <= 0L) {
                blocked("Completion interaction is missing its duration")
            }
        }
        PersonalizationInteractionType.PLAYBACK_FAILURE -> {
            if (!hasPlayableTarget || failureCategory == null) {
                blocked("Playback failure is missing its safe failure category")
            }
        }
        PersonalizationInteractionType.UNDO_FEEDBACK -> {
            if (undoEventId == null) blocked("Undo feedback is missing its target event")
        }
    }
}

internal fun decodePersonalizationInteractionResponse(
    raw: String,
    requestedIds: Set<String>,
    localNamespace: String = DEFAULT_PERSONALIZATION_PROFILE_ID,
    authenticated: Boolean = false,
): PersonalizationInteractionBatchResponse {
    val root = try {
        JSONObject(raw)
    } catch (_: Exception) {
        throw PersonalizationInteractionProtocolException("Interaction response is not valid JSON")
    }
    val wireProfileId = root.optString("profile_id")
    if (authenticated && root.has("profile_id")) {
        throw PersonalizationInteractionProtocolException("Authenticated response exposed a legacy profile")
    }
    if (!authenticated && wireProfileId != DEFAULT_PERSONALIZATION_PROFILE_ID) {
        throw PersonalizationInteractionProtocolException("Interaction response crossed the profile boundary")
    }
    val resultsJson = root.optJSONArray("results")
        ?: throw PersonalizationInteractionProtocolException("Interaction response omitted results")
    val seen = mutableSetOf<String>()
    val results = buildList {
        repeat(resultsJson.length()) { index ->
            val item = resultsJson.optJSONObject(index)
                ?: throw PersonalizationInteractionProtocolException("Interaction result is not an object")
            val eventId = item.optString("event_id")
            if (eventId !in requestedIds || !seen.add(eventId)) {
                throw PersonalizationInteractionProtocolException("Interaction response contains an unexpected event id")
            }
            val stored = item.optBoolean("stored")
            val duplicate = item.optBoolean("duplicate")
            if (stored == duplicate) {
                throw PersonalizationInteractionProtocolException("Interaction result has an invalid acceptance state")
            }
            val canonicalEventAt = item.optString("canonical_event_at")
            if (canonicalEventAt.isBlank()) {
                throw PersonalizationInteractionProtocolException("Interaction result omitted canonical event time")
            }
            add(
                PersonalizationInteractionResult(
                    eventId = eventId,
                    stored = stored,
                    duplicate = duplicate,
                    stateApplied = item.optBoolean("state_applied"),
                    canonicalEventAt = canonicalEventAt,
                ),
            )
        }
    }
    return PersonalizationInteractionBatchResponse(localNamespace, results)
}

internal fun stablePersonalizationEventId(prefix: String, vararg parts: String): String {
    val canonical = buildString {
        parts.forEach { part -> append(part.length).append(':').append(part).append('|') }
    }
    val digest = MessageDigest.getInstance("SHA-256")
        .digest(canonical.toByteArray(Charsets.UTF_8))
        .joinToString("") { byte -> "%02x".format(Locale.US, byte.toInt() and 0xff) }
    return "$prefix-${digest.take(40)}"
}

private fun formatInteractionInstant(epochMillis: Long): String = synchronized(INTERACTION_DATE_FORMAT) {
    INTERACTION_DATE_FORMAT.format(Date(epochMillis))
}

private fun Map<String, String>.identifier(key: String, maximum: Int): String? {
    val value = this[key]?.trim()?.takeIf(String::isNotEmpty) ?: return null
    if (value.toByteArray(Charsets.UTF_8).size > maximum ||
        !WIRE_IDENTIFIER.matches(value) ||
        value.looksSensitiveForWire()
    ) {
        throw PersonalizationOutboxBlockedException("Personalization event contains an invalid $key")
    }
    return value
}

private fun String?.wireIdentifier(name: String, maximum: Int, required: Boolean = false): String? {
    val value = this?.trim().orEmpty()
    if (value.isEmpty()) {
        if (required) throw PersonalizationOutboxBlockedException("Personalization event omitted $name")
        return null
    }
    if (value.toByteArray(Charsets.UTF_8).size > maximum ||
        !WIRE_IDENTIFIER.matches(value) ||
        value.looksSensitiveForWire()
    ) {
        throw PersonalizationOutboxBlockedException("Personalization event contains an invalid $name")
    }
    return value
}

private fun String.looksSensitiveForWire(): Boolean {
    val normalized = lowercase(Locale.US)
    return "://" in this || WIRE_SENSITIVE_MARKERS.any { marker ->
        normalized == marker ||
            normalized.startsWith("$marker:") ||
            normalized.startsWith("$marker-") ||
            normalized.startsWith("${marker}_")
    }
}

private fun Map<String, String>.optionalInt(key: String, range: IntRange): Int? {
    val raw = this[key] ?: return null
    return raw.toIntOrNull()?.takeIf { it in range }
        ?: throw PersonalizationOutboxBlockedException("Personalization event contains an invalid $key")
}

private fun Map<String, String>.optionalLong(key: String, range: LongRange): Long? {
    val raw = this[key] ?: return null
    return raw.toLongOrNull()?.takeIf { it in range }
        ?: throw PersonalizationOutboxBlockedException("Personalization event contains an invalid $key")
}

private fun JSONObject.putIfNotBlank(key: String, value: String?): JSONObject = apply {
    value?.takeIf(String::isNotBlank)?.let { put(key, it) }
}

private fun JSONObject.putIfNotNull(key: String, value: Any?): JSONObject = apply {
    value?.let { put(key, it) }
}

internal const val WIRE_ITEM_ID = "item_id"
internal const val WIRE_OFFER_ID = "offer_id"
internal const val WIRE_ROW_INDEX = "row_index"
internal const val WIRE_POSITION_MS = "position_ms"
internal const val WIRE_DURATION_MS = "duration_ms"
internal const val WIRE_ENGAGED_MS = "engaged_ms"
internal const val WIRE_FAILURE_CATEGORY = "failure_category"
internal const val WIRE_FAILURE_CODE = "failure_code"
internal const val WIRE_FAILURE_HTTP_STATUS = "failure_http_status"
internal const val WIRE_UNDO_EVENT_ID = "undo_event_id"
private const val MAX_PLAYBACK_MS = 2_592_000_000L
private const val MAX_ENGAGED_MS = 604_800_000L
private val WIRE_IDENTIFIER = Regex("^[A-Za-z0-9][A-Za-z0-9._:~-]*$")
private val WIRE_SENSITIVE_MARKERS = setOf(
    "bearer",
    "password",
    "passwd",
    "token",
    "secret",
    "apikey",
    "api-key",
    "api_key",
)
private val INTERACTION_DATE_FORMAT = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US).apply {
    timeZone = TimeZone.getTimeZone("UTC")
    isLenient = false
}

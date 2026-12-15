package dev.mohamed.openiptv.account

import org.json.JSONArray
import org.json.JSONObject

/**
 * One household viewer of an OpenIPTV account.
 *
 * Viewers share the account's providers and catalog subscriptions but keep independent
 * recommendations, watch progress, favorites, search history, ratings, and hidden channels.
 * [isKids] only selects the server's kids recommendation heuristic; it is not a parental lock.
 */
data class ViewerProfile(
    val id: String,
    val name: String,
    val isKids: Boolean,
    val isDefault: Boolean = id == DEFAULT_VIEWER_PROFILE_ID,
) {
    init {
        require(id.isValidViewerProfileId()) { "Viewer profile id is invalid" }
        // The primary viewer is identified by its fixed id; a flag alone can never select it.
        require(isDefault == (id == DEFAULT_VIEWER_PROFILE_ID)) { "Viewer default flag is inconsistent" }
    }

    companion object {
        /** Used until the server list is known; every existing installation starts here. */
        val MAIN = ViewerProfile(id = DEFAULT_VIEWER_PROFILE_ID, name = "Main", isKids = false, isDefault = true)
    }
}

/** User-visible household viewer state. [available] is false without a signed-in account. */
data class ViewerProfilesState(
    val available: Boolean = false,
    val active: ViewerProfile = ViewerProfile.MAIN,
    val profiles: List<ViewerProfile> = emptyList(),
    val loading: Boolean = false,
    val busy: Boolean = false,
    val message: String? = null,
) {
    /** The list shown to the user always includes the active viewer, even before a refresh. */
    val displayed: List<ViewerProfile>
        get() = (if (profiles.any { it.id == active.id }) profiles else listOf(active) + profiles)
            .distinctBy(ViewerProfile::id)
            .sortedWith(compareByDescending<ViewerProfile> { it.isDefault }.thenBy { it.name.lowercase() })
}

internal const val DEFAULT_VIEWER_PROFILE_ID = "default"
internal const val MAX_VIEWER_NAME_CHARS = 40
internal const val MAX_VIEWER_PROFILES = 8

/** Returns a trimmed name or null when it cannot be sent to the server. */
internal fun normalizedViewerName(raw: String): String? = raw.trim()
    .replace(Regex("\\s+"), " ")
    .takeIf { it.isNotEmpty() && it.length <= MAX_VIEWER_NAME_CHARS && it.none(Char::isISOControl) }

internal fun parseViewerProfile(json: JSONObject): ViewerProfile {
    val id = json.optString("id").trim()
    val name = json.optString("name").trim()
    if (!id.isValidViewerProfileId() || name.isEmpty() || name.length > 128) {
        throw ViewerProfileResponseException()
    }
    val kids = json.opt("is_kids")
    val default = json.opt("is_default")
    if ((kids != null && kids !is Boolean) || (default != null && default !is Boolean)) {
        throw ViewerProfileResponseException()
    }
    // Derive the primary viewer from its id and reject any response that disagrees.
    val isDefault = id == DEFAULT_VIEWER_PROFILE_ID
    if (default != null && default != isDefault) throw ViewerProfileResponseException()
    return ViewerProfile(
        id = id,
        name = name,
        isKids = kids == true,
        isDefault = isDefault,
    )
}

internal fun parseViewerProfileBody(body: String): ViewerProfile = try {
    parseViewerProfile(JSONObject(body))
} catch (error: ViewerProfileResponseException) {
    throw error
} catch (_: Exception) {
    throw ViewerProfileResponseException()
}

internal fun parseViewerProfileList(body: String): List<ViewerProfile> {
    val root = try {
        JSONObject(body)
    } catch (_: Exception) {
        throw ViewerProfileResponseException()
    }
    val array = root.optJSONArray("profiles") ?: throw ViewerProfileResponseException()
    val profiles = (0 until array.length()).map { index ->
        parseViewerProfile(array.optJSONObject(index) ?: throw ViewerProfileResponseException())
    }
    if (profiles.map(ViewerProfile::id).toSet().size != profiles.size) throw ViewerProfileResponseException()
    // The household always contains exactly one primary viewer, identified by the default id.
    if (profiles.count(ViewerProfile::isDefault) != 1) throw ViewerProfileResponseException()
    return profiles
}

internal fun viewerProfileCreateBody(name: String, isKids: Boolean): String =
    JSONObject().put("name", name).put("is_kids", isKids).toString()

internal fun viewerProfileRenameBody(name: String): String = JSONObject().put("name", name).toString()

/** Durable, non-secret copy of the household list, bound to one account owner namespace. */
internal fun storedViewerListJson(ownerNamespace: String, profiles: List<ViewerProfile>): String =
    JSONObject()
        .put("owner_namespace", ownerNamespace)
        .put(
            "profiles",
            JSONArray(
                profiles.map { profile ->
                    JSONObject()
                        .put("id", profile.id)
                        .put("name", profile.name)
                        .put("is_kids", profile.isKids)
                        .put("is_default", profile.isDefault)
                },
            ),
        )
        .toString()

/** The stored list for [ownerNamespace]; null when it is unreadable or belongs to another account. */
internal fun parseStoredViewerList(raw: String, ownerNamespace: String): List<ViewerProfile>? = runCatching {
    if (JSONObject(raw).optString("owner_namespace") != ownerNamespace) return null
    parseViewerProfileList(raw)
}.getOrNull()

/** Durable, non-secret selection bound to one account owner namespace. */
internal data class StoredViewerSelection(val ownerNamespace: String, val profile: ViewerProfile) {
    fun toJson(): String = JSONObject()
        .put("owner_namespace", ownerNamespace)
        .put("id", profile.id)
        .put("name", profile.name)
        .put("is_kids", profile.isKids)
        .put("is_default", profile.isDefault)
        .toString()

    companion object {
        fun fromJson(raw: String): StoredViewerSelection? = runCatching {
            val json = JSONObject(raw)
            val id = json.getString("id")
            StoredViewerSelection(
                ownerNamespace = json.getString("owner_namespace").takeIf(String::isAccountPersonalizationNamespace)
                    ?: return null,
                // An inconsistent stored flag fails the invariant and falls back to Main.
                profile = ViewerProfile(
                    id = id,
                    name = json.getString("name"),
                    isKids = json.getBoolean("is_kids"),
                    isDefault = json.optBoolean("is_default", id == DEFAULT_VIEWER_PROFILE_ID),
                ),
            )
        }.getOrNull()
    }
}

internal class ViewerProfileResponseException :
    IllegalStateException("The viewer list from the server could not be read")

internal class ViewerProfileNotFoundException :
    IllegalStateException("That viewer no longer exists on this account")

/** A short, user-facing explanation for a failed household viewer request. */
internal fun viewerProfileErrorMessage(error: Throwable, action: String): String = when (error) {
    is ViewerProfileNotFoundException -> "That viewer was removed. Switched back to Main."
    is ViewerProfileResponseException -> "The server sent an unexpected viewer list. Try again later."
    is StaleAccountGenerationException -> "The account changed while $action. Try again."
    is AccountReauthenticationRequired -> "Sign in again to manage viewers."
    is AccountCatalogHttpException -> when {
        error.statusCode == 404 && error.errorCode == "profile_not_found" -> "That viewer no longer exists."
        error.statusCode == 404 || error.statusCode == 405 -> "Viewer profiles are not available on this server yet."
        error.statusCode == 409 -> "A viewer with that name already exists, or the viewer limit was reached."
        error.statusCode == 400 || error.statusCode == 422 -> "Check the viewer name and try again."
        error.statusCode == 403 -> "This viewer cannot be changed."
        error.statusCode == 401 -> "Account verification is temporarily unavailable. Try again shortly."
        error.statusCode == 429 || error.statusCode >= 500 -> "The account service is busy. Try again shortly."
        else -> "Viewer request failed (HTTP ${error.statusCode})."
    }
    else -> "Could not reach the account service while $action. Check the connection and try again."
}

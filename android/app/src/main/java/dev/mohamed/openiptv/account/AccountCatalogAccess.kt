package dev.mohamed.openiptv.account

import java.security.MessageDigest
import java.util.Locale

/**
 * Result of an account-authorized catalog call.
 *
 * The access token deliberately never crosses this boundary. Callers receive only the response
 * body and a privacy-preserving local namespace that can be used for caches and durable work.
 */
data class AccountCatalogResponse(
    val namespace: String,
    val body: String,
    val statusCode: Int = 200,
    val headers: Map<String, List<String>> = emptyMap(),
)

/**
 * Narrow bridge from provider/catalog code to [AccountSession]. Implementations must fail closed
 * for every target outside the configured first-party catalog origin and allowlisted routes.
 */
interface AccountCatalogAccess {
    /** Identifies the first-party catalog even while its account credentials are unavailable. */
    fun isTrustedCatalogBase(catalogBaseUrl: String): Boolean = activeNamespace(catalogBaseUrl) != null

    /**
     * Returns the active viewer's personalization namespace only when [catalogBaseUrl] is the exact
     * trusted catalog base. The household's primary viewer keeps the account's original namespace.
     */
    fun activeNamespace(catalogBaseUrl: String): String?

    /**
     * Account-wide provider owner for the active viewer. Providers and catalog subscriptions are
     * shared by every viewer of an account, so ownership checks must use this rather than the
     * viewer's personalization namespace.
     */
    fun activeOwnerNamespace(catalogBaseUrl: String): String? = activeNamespace(catalogBaseUrl)

    /** Returns null when there is no signed-in account or [url] is not an exact trusted target. */
    suspend fun get(
        url: String,
        expectedNamespace: String? = null,
        headers: Map<String, String> = emptyMap(),
    ): AccountCatalogResponse?

    /** Returns null under the same conditions as [get]. */
    suspend fun sendJson(
        url: String,
        method: String,
        body: String,
        expectedNamespace: String? = null,
    ): AccountCatalogResponse?

    /** Carries a non-secret managed-provider selector without exposing the bearer. */
    suspend fun sendJsonWithHeaders(
        url: String,
        method: String,
        body: String,
        expectedNamespace: String?,
        headers: Map<String, String>,
    ): AccountCatalogResponse? {
        require(headers.isEmpty()) { "Account transport does not support provider headers" }
        return sendJson(url, method, body, expectedNamespace)
    }

    /** Guards database acknowledgement/caching after a response crosses a suspension point. */
    fun isActive(namespace: String): Boolean
}

internal const val MANAGED_PROVIDER_HEADER = "X-OpenIPTV-Provider-ID"

/** Non-secret household viewer selector sent only to first-party `/v1/me/` personalization routes. */
internal const val VIEWER_PROFILE_HEADER = "X-OpenIPTV-Profile-ID"

internal fun AccountCatalogAccess.forManagedProvider(headers: Map<String, String>): AccountCatalogAccess {
    val id = headers.entries.firstOrNull { it.key.equals(MANAGED_PROVIDER_HEADER, ignoreCase = true) }?.value
        ?: return this
    require(id.length in 1..128 && id.all { it.isLetterOrDigit() || it in "._-" })
    val delegate = this
    val selector = mapOf(MANAGED_PROVIDER_HEADER to id)
    return object : AccountCatalogAccess by delegate {
        override suspend fun get(url: String, expectedNamespace: String?, headers: Map<String, String>) =
            delegate.get(url, expectedNamespace, headers + selector)

        override suspend fun sendJson(url: String, method: String, body: String, expectedNamespace: String?) =
            delegate.sendJsonWithHeaders(url, method, body, expectedNamespace, selector)
    }
}

internal class AccountCatalogHttpException(
    val statusCode: Int,
    val retryable: Boolean,
    val errorCode: String? = null,
    val retryAfterSeconds: Long? = null,
    val requestId: String? = null,
) : RuntimeException(
    when (statusCode) {
        401 -> "Account verification is temporarily unavailable. Try again shortly."
        503 -> "The catalog is temporarily unavailable. Try again shortly."
        else -> "Account catalog request failed (HTTP $statusCode)"
    },
)

/** A resource server cannot revoke the refresh credential issued by the identity service. */
internal suspend fun requestWithAccountTokenRefresh(
    token: suspend (force: Boolean, rejectedToken: String?) -> String,
    execute: suspend (String) -> HttpResult,
): HttpResult {
    val initial = token(false, null)
    val response = execute(initial)
    return if (response.status == 401) execute(token(true, initial)) else response
}

/** A request completed after sign-out or account switch and must not mutate local state. */
internal class StaleAccountGenerationException :
    IllegalStateException("Account changed while catalog work was running")

/**
 * Stable, non-secret namespace for local account partitions and WorkManager names.
 *
 * It is intentionally not the raw Keycloak subject, email, or display name. Including the issuer
 * prevents subjects from colliding if an installation is ever moved between identity realms.
 */
internal fun accountPersonalizationNamespace(
    issuer: String,
    subject: String,
    profile: String = PRIMARY_ACCOUNT_PROFILE,
): String {
    require(issuer.isNotBlank() && subject.isNotBlank() && profile.isNotBlank())
    val input = listOf(issuer, subject, profile).joinToString("\u0000") { value ->
        "${value.toByteArray(Charsets.UTF_8).size}:$value"
    }
    val digest = MessageDigest.getInstance("SHA-256")
        .digest(input.toByteArray(Charsets.UTF_8))
        .joinToString("") { byte ->
            String.format(Locale.US, "%02x", byte.toInt() and 0xff)
        }
    return "$ACCOUNT_NAMESPACE_PREFIX${digest.take(48)}"
}

/**
 * Personalization namespace for one household viewer. Only the server's fixed `default` id maps
 * to the original `primary` account namespace, so existing installations keep their history and
 * no malformed child profile can ever select it; every other viewer gets its own partition.
 */
internal fun accountViewerNamespace(
    issuer: String,
    subject: String,
    profileId: String,
): String = if (profileId == DEFAULT_VIEWER_PROFILE_ID) {
    accountPersonalizationNamespace(issuer, subject)
} else {
    require(profileId.isValidViewerProfileId())
    accountPersonalizationNamespace(issuer, subject, "$VIEWER_PROFILE_PREFIX$profileId")
}

internal fun String.isValidViewerProfileId(): Boolean =
    length in 1..128 && all { it.isLetterOrDigit() && it.code < 128 || it in "._-" } &&
        any { it.isLetterOrDigit() }

internal fun String.isAccountPersonalizationNamespace(): Boolean =
    length == ACCOUNT_NAMESPACE_PREFIX.length + 48 &&
        startsWith(ACCOUNT_NAMESPACE_PREFIX) &&
        drop(ACCOUNT_NAMESPACE_PREFIX.length).all { it in '0'..'9' || it in 'a'..'f' }

internal const val LEGACY_PERSONALIZATION_NAMESPACE = "legacy-v1"
private const val PRIMARY_ACCOUNT_PROFILE = "primary"
private const val VIEWER_PROFILE_PREFIX = "viewer:"
private const val ACCOUNT_NAMESPACE_PREFIX = "acct-"

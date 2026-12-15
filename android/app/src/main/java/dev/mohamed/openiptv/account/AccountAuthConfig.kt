package dev.mohamed.openiptv.account

import android.content.Context
import dev.mohamed.openiptv.R
import java.net.URI
import java.util.Locale

/**
 * Public-client OIDC and account-service configuration.
 *
 * Values deliberately come from Android resources so each signed build variant has an explicit,
 * reviewable production configuration. Invalid values fail closed during application startup.
 */
data class AccountAuthConfig(
    val issuer: String,
    val accountBaseUrl: String,
    val tvClientId: String,
    val mobileClientId: String,
    val mobileRedirectUri: String,
    val catalogBaseUrl: String = accountOrigin(accountBaseUrl),
) {
    init {
        validateHttpsBaseUrl("OIDC issuer", issuer)
        validateHttpsBaseUrl("account API base URL", accountBaseUrl)
        validateHttpsBaseUrl("catalog API base URL", catalogBaseUrl)
        validateClientId("TV client ID", tvClientId)
        validateClientId("mobile client ID", mobileClientId)
        require(tvClientId != mobileClientId) { "TV and mobile OIDC clients must be distinct" }
        validateRedirectUri(mobileRedirectUri)
    }

    val deviceAuthorizationEndpoint: String =
        "$issuer/protocol/openid-connect/auth/device"
    val tokenEndpoint: String = "$issuer/protocol/openid-connect/token"
    val revocationEndpoint: String = "$issuer/protocol/openid-connect/revoke"
    val authorizationEndpoint: String = "$issuer/protocol/openid-connect/auth"
    val jwksEndpoint: String = "$issuer/protocol/openid-connect/certs"
    val accountBootstrapEndpoint: String = "$accountBaseUrl/v1/bootstrap"

    /**
     * Bearer credentials may be used only on the exact configured account or catalog origin.
     * Host suffixes, alternate ports, user-info, fragments, and non-canonical paths fail closed.
     */
    fun acceptsBearerTarget(target: String): Boolean =
        acceptsAccountApiTarget(target) || acceptsCatalogApiTarget(target)

    fun acceptsCatalogBase(target: String): Boolean = sameCanonicalBase(target, catalogBaseUrl)

    fun acceptsCatalogApiTarget(target: String): Boolean {
        val actual = canonicalHttpsUri(target, allowQuery = true) ?: return false
        val trusted = canonicalHttpsUri(catalogBaseUrl, allowQuery = false) ?: return false
        if (!actual.sameOrigin(trusted)) return false
        val trustedPath = trusted.rawPath.orEmpty().trimEnd('/')
        val meRoot = "$trustedPath/v1/me"
        val actualPath = actual.rawPath.orEmpty()
        if (actualPath == meRoot || actualPath.startsWith("$meRoot/")) return true
        val apiPath = actualPath.removePrefix(trustedPath)
        return actualPath.startsWith("$trustedPath/") && (
            apiPath in setOf(
                "/v1/status", "/v1/catalog", "/v1/categories", "/v1/media", "/v1/football/fixtures", "/v1/sports/events",
                "/v1/live/directory", "/v1/live/channels",
            ) ||
                apiPath.startsWith("/v1/media/") ||
                apiPath.startsWith("/v1/live/channels/") ||
                apiPath.startsWith("/v1/football/fixtures/")
            )
    }

    /**
     * Account-authorized first-party catalog routes that carry the selected household viewer.
     * Status, catalog/media context and every `/v1/me/` route are viewer-scoped on the server;
     * only the account-wide profile management routes are not. Stream and provider endpoints
     * never pass [acceptsCatalogApiTarget], so the selector cannot leave the catalog origin.
     */
    fun isViewerScopedCatalogTarget(target: String): Boolean {
        if (!acceptsCatalogApiTarget(target)) return false
        val actual = canonicalHttpsUri(target, allowQuery = true) ?: return false
        val trusted = canonicalHttpsUri(catalogBaseUrl, allowQuery = false) ?: return false
        val profiles = trusted.rawPath.orEmpty().trimEnd('/') + "/v1/me/profiles"
        val actualPath = actual.rawPath.orEmpty()
        return actualPath != profiles && !actualPath.startsWith("$profiles/")
    }

    private fun acceptsAccountApiTarget(target: String): Boolean {
        val actual = canonicalHttpsUri(target, allowQuery = true) ?: return false
        val trusted = canonicalHttpsUri(accountBaseUrl, allowQuery = false) ?: return false
        if (!actual.sameOrigin(trusted)) return false
        val apiRoot = "${trusted.rawPath.orEmpty().trimEnd('/')}/v1"
        val actualPath = actual.rawPath.orEmpty()
        return actualPath == apiRoot || actualPath.startsWith("$apiRoot/")
    }

    /** True only when the callback target exactly matches the configured redirect target. */
    fun acceptsMobileCallback(callback: String): Boolean {
        val expected = runCatching { URI(mobileRedirectUri) }.getOrNull() ?: return false
        val actual = runCatching { URI(callback) }.getOrNull() ?: return false
        return actual.scheme == expected.scheme &&
            actual.rawAuthority == expected.rawAuthority &&
            actual.rawPath == expected.rawPath &&
            actual.rawFragment == null &&
            actual.rawUserInfo == null
    }

    companion object {
        private val CLIENT_ID = Regex("[A-Za-z0-9._~-]{1,128}")

        fun from(context: Context): AccountAuthConfig = AccountAuthConfig(
            issuer = context.getString(R.string.openiptv_account_oidc_issuer),
            accountBaseUrl = context.getString(R.string.openiptv_account_api_base_url),
            tvClientId = context.getString(R.string.openiptv_account_tv_client_id),
            mobileClientId = context.getString(R.string.openiptv_account_mobile_client_id),
            mobileRedirectUri = context.getString(R.string.openiptv_account_mobile_redirect_uri),
            catalogBaseUrl = context.getString(R.string.openiptv_account_catalog_api_base_url),
        )

        private fun validateHttpsBaseUrl(label: String, value: String) {
            require(value == value.trim() && value.length in 12..2048) {
                "$label must be a canonical HTTPS URL"
            }
            require(value.all(::isSafeUrlCharacter) && '\\' !in value) {
                "$label contains invalid characters"
            }
            val uri = runCatching { URI(value) }.getOrNull()
            require(
                uri != null &&
                    uri.scheme == "https" &&
                    !uri.host.isNullOrBlank() &&
                    uri.host == uri.host.lowercase() &&
                    (uri.port == -1 || uri.port in 1..65_535) &&
                    uri.rawUserInfo == null &&
                    uri.rawQuery == null &&
                    uri.rawFragment == null &&
                    uri.rawPath.orEmpty() != "/" &&
                    !uri.rawPath.orEmpty().endsWith('/') &&
                    uri.normalize() == uri,
            ) {
                "$label must be a credential-free canonical HTTPS base URL without a query or fragment"
            }
        }

        private fun validateClientId(label: String, value: String) {
            require(CLIENT_ID.matches(value)) { "$label is invalid" }
        }

        private fun validateRedirectUri(value: String) {
            require(value == value.trim() && value.length in 8..2048) {
                "Mobile redirect URI is invalid"
            }
            require(value.all(::isSafeUrlCharacter) && '\\' !in value) {
                "Mobile redirect URI contains invalid characters"
            }
            val uri = runCatching { URI(value) }.getOrNull()
            require(
                uri != null &&
                    uri.isAbsolute &&
                    !uri.scheme.isNullOrBlank() &&
                    uri.scheme == uri.scheme.lowercase() &&
                    uri.scheme != "http" &&
                    !uri.rawAuthority.isNullOrBlank() &&
                    (uri.port == -1 || uri.port in 1..65_535) &&
                    uri.rawUserInfo == null &&
                    uri.rawQuery == null &&
                    uri.rawFragment == null &&
                    uri.rawPath.orEmpty().startsWith('/') &&
                    uri.normalize() == uri,
            ) {
                "Mobile redirect URI must be a credential-free HTTPS or private-use callback URI"
            }
        }

        private fun isSafeUrlCharacter(character: Char): Boolean =
            character.code in 0x21..0x7e && character !in "\"<>`{}|^"

        private fun sameCanonicalBase(candidate: String, trusted: String): Boolean {
            val actual = canonicalHttpsUri(candidate, allowQuery = false) ?: return false
            val expected = canonicalHttpsUri(trusted, allowQuery = false) ?: return false
            return actual.sameOrigin(expected) &&
                actual.rawPath.orEmpty().trimEnd('/') == expected.rawPath.orEmpty().trimEnd('/')
        }

        private fun canonicalHttpsUri(value: String, allowQuery: Boolean): URI? {
            if (value != value.trim() || value.length !in 12..4096 || '\\' in value) return null
            if (!value.all(::isSafeUrlCharacter)) return null
            val uri = runCatching { URI(value) }.getOrNull() ?: return null
            val rawPath = uri.rawPath.orEmpty()
            val lowerPath = rawPath.lowercase(Locale.US)
            if (
                "//" in rawPath ||
                ENCODED_PATH_BOUNDARY.containsMatchIn(lowerPath)
            ) return null
            return uri.takeIf {
                it.scheme == "https" &&
                    !it.host.isNullOrBlank() &&
                    it.host == it.host.lowercase() &&
                    (it.port == -1 || it.port in 1..65_535) &&
                    it.rawUserInfo == null &&
                    it.rawFragment == null &&
                    (allowQuery || it.rawQuery == null) &&
                    it.normalize() == it
            }
        }

        private fun URI.sameOrigin(other: URI): Boolean =
            scheme == other.scheme && host == other.host && effectivePort() == other.effectivePort()

        private fun URI.effectivePort(): Int = if (port == -1) 443 else port

        private val ENCODED_PATH_BOUNDARY = Regex("%(?:25|2e|2f|5c)")
    }
}

private fun accountOrigin(accountBaseUrl: String): String = runCatching {
    URI(accountBaseUrl).let { uri -> "${uri.scheme}://${uri.rawAuthority}" }
}.getOrDefault("")

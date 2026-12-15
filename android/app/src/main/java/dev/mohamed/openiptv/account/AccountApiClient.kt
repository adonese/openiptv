package dev.mohamed.openiptv.account

import org.json.JSONObject

internal class AccountApiClient(
    private val config: AccountAuthConfig,
    private val http: AccountHttpClient = AccountHttpClient(),
) {
    fun bootstrap(accessToken: String): AccountBootstrap {
        val response = try {
            http.get(config.accountBootstrapEndpoint, bearer = accessToken)
        } catch (_: AccountHttpTransportException) {
            throw AccountApiException(
                message = "Account service is unavailable.",
                retryable = true,
            )
        }
        if (response.status == 401 || response.status == 403) throw AccountUnauthorized()
        if (response.status !in 200..299) {
            throw AccountApiException(
                message = "Account synchronization failed.",
                retryable = response.status == 408 || response.status == 425 ||
                    response.status == 429 || response.status in 500..599,
            )
        }
        return try {
            AccountBootstrap.parse(response.body)
        } catch (_: AccountPayloadException) {
            throw AccountApiException(
                message = "Account service returned an invalid response.",
                retryable = false,
            )
        }
    }

    fun createProvider(
        accessToken: String,
        write: AccountProviderWrite,
        idempotencyKey: String,
    ): AccountProviderCreateResult {
        require(isCanonicalUuidV4(idempotencyKey)) { "Provider adoption key is invalid" }
        val response = try {
            http.sendJson(
                url = "${config.accountBaseUrl}/v1/providers",
                method = "POST",
                body = write.toJson(),
                bearer = accessToken,
                headers = mapOf("Idempotency-Key" to idempotencyKey),
            )
        } catch (_: AccountHttpTransportException) {
            throw AccountApiException("Account service is unavailable.", retryable = true)
        }
        if (response.status == 401 || response.status == 403) throw AccountUnauthorized()
        if (response.status == 409) throw AccountProviderAdoptionConflict()
        if (response.status !in setOf(200, 201)) {
            throw AccountApiException(
                message = "Provider could not be saved to the account.",
                retryable = response.status in setOf(408, 425, 429) || response.status in 500..599,
            )
        }
        return try {
            val provider = RemoteProviderProfile.fromJson(JSONObject(response.body))
            if (!isCanonicalUuidV4(provider.id)) throw AccountPayloadException()
            val etagRevision = response.headers["etag"]?.singleOrNull()
                ?.trim()?.removePrefix("W/")?.trim('"')?.toLongOrNull()
            if (etagRevision != null && etagRevision != provider.revision) throw AccountPayloadException()
            AccountProviderCreateResult(
                provider = provider,
                newlyCreated = response.status == 201,
            )
        } catch (_: AccountPayloadException) {
            throw AccountApiException(
                message = "Account service returned an invalid provider response.",
                retryable = false,
            )
        } catch (_: Exception) {
            throw AccountApiException(
                message = "Account service returned an invalid provider response.",
                retryable = false,
            )
        }
    }

    /** Deletes only the just-created revision used to compensate an interrupted adoption. */
    fun deleteCreatedProvider(
        accessToken: String,
        providerId: String,
        revision: Long,
    ) {
        require(isCanonicalUuidV4(providerId) && revision > 0L) {
            "Provider compensation target is invalid"
        }
        val response = try {
            http.sendJson(
                url = "${config.accountBaseUrl}/v1/providers/$providerId",
                method = "DELETE",
                body = "{}",
                bearer = accessToken,
                headers = mapOf("If-Match" to "\"$revision\""),
            )
        } catch (_: AccountHttpTransportException) {
            throw AccountApiException("Account service is unavailable.", retryable = true)
        }
        if (response.status == 401 || response.status == 403) throw AccountUnauthorized()
        if (response.status == 204 || response.status == 404) return
        throw AccountApiException(
            message = "The interrupted provider adoption could not be cleaned up.",
            retryable = response.status in setOf(408, 425, 429) || response.status in 500..599,
        )
    }

}

internal data class AccountProviderCreateResult(
    val provider: RemoteProviderProfile,
    /** False means this was an idempotency replay and must never be compensated by deletion. */
    val newlyCreated: Boolean,
)

internal fun isCanonicalUuidV4(value: String): Boolean = UUID_V4.matches(value)

private val UUID_V4 = Regex(
    "^[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$",
)

internal class AccountUnauthorized : RuntimeException("Account authorization has expired")

internal class AccountApiException(
    message: String,
    val retryable: Boolean,
) : RuntimeException(message)

internal class AccountProviderAdoptionConflict : RuntimeException(
    "This provider adoption request conflicts with an earlier request.",
)

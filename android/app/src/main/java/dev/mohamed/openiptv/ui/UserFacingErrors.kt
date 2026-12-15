package dev.mohamed.openiptv.ui

import dev.mohamed.openiptv.account.AccountCatalogHttpException
import dev.mohamed.openiptv.network.HttpClient
import dev.mohamed.openiptv.network.HttpException
import dev.mohamed.openiptv.network.HttpTransportException
import java.io.IOException
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLException

/**
 * The text a viewer sees when an action fails.
 *
 * Messages the app writes for people (e.g. "This version changed; open its details again") pass
 * through. Transport and HTTP failures never do: their messages name hosts, methods, status codes
 * and exception classes ("HTTP 500 for POST https://…", "GET … failed (SocketTimeoutException)").
 * Those become [fallback] (what failed) plus one plain reason (why, and what to do).
 */
internal fun userFacingErrorMessage(error: Throwable, fallback: String): String {
    failureReason(error)?.let { reason -> return "$fallback. $reason" }
    return plainErrorMessage(error) ?: fallback
}

/**
 * Why an action failed, for a dialog whose title already says what failed: one plain reason, or
 * the error's own message when it was written for people. Null when there is nothing plain to say.
 */
internal fun userFacingErrorReason(error: Throwable): String? = failureReason(error) ?: plainErrorMessage(error)

private fun plainErrorMessage(error: Throwable): String? =
    error.message?.let(HttpClient::redact)?.trim()?.takeUnless { it.isEmpty() || it.looksTechnical() }

private fun failureReason(error: Throwable): String? {
    var current: Throwable? = error
    var depth = 0
    while (current != null && depth < 4) {
        reasonFor(current)?.let { return it }
        current = current.cause?.takeIf { it !== current }
        depth++
    }
    return null
}

private fun reasonFor(error: Throwable): String? = when (error) {
    is HttpException -> httpStatusReason(error.statusCode)
    // Its 401/503 messages are already written for people; only the generic one is technical.
    is AccountCatalogHttpException -> if (error.statusCode == 401 || error.statusCode == 503) null else httpStatusReason(error.statusCode)
    is HttpTransportException -> transportReason(error.failureType)
    is SocketTimeoutException -> SLOW_REASON
    is UnknownHostException, is ConnectException, is NoRouteToHostException -> OFFLINE_REASON
    is SSLException -> SECURE_CONNECTION_REASON
    is InterruptedIOException -> SLOW_REASON
    is IOException -> OFFLINE_REASON
    else -> null
}

private fun transportReason(failureType: String): String = when (failureType) {
    "SocketTimeoutException", "InterruptedIOException" -> SLOW_REASON
    "SSLException", "SSLHandshakeException", "SSLPeerUnverifiedException" -> SECURE_CONNECTION_REASON
    else -> OFFLINE_REASON
}

internal fun httpStatusReason(statusCode: Int): String = when (statusCode) {
    401, 403 -> "Access was refused. Check the provider's sign-in details."
    404, 410 -> "It's no longer available."
    408, 425, 429 -> "The server is busy. Try again in a moment."
    // This provider answers 458 or 511 when the account's single connection is in use.
    458, 511 -> "Your provider's connection is in use. Stop watching on other devices, then try again."
    in 500..599 -> "The server isn't responding. Try again in a moment."
    else -> "The server couldn't do that just now. Try again later."
}

private const val OFFLINE_REASON = "Check the internet connection, then try again."
private const val SLOW_REASON = "The server took too long to answer. Try again in a moment."
private const val SECURE_CONNECTION_REASON = "A secure connection couldn't be made. Check the device's date and time."

private val technicalMarkers = listOf(
    Regex("""\bHTTP \d{3}\b"""),
    Regex("""\b[a-z][a-z0-9+.-]*://""", RegexOption.IGNORE_CASE),
    Regex("""\b(?:GET|POST|PUT|PATCH|DELETE|HEAD) \S"""),
    Regex("""\b[A-Za-z]+(?:Exception|Error)\b"""),
    Regex("""\b(?:java|kotlin|android|okhttp3)\.[a-z]"""),
    Regex("""SQLITE|SQLSTATE|<redacted>"""),
)

private fun String.looksTechnical(): Boolean = technicalMarkers.any { it.containsMatchIn(this) }

/** A provider's last sync failure, worded for the Providers screen. */
internal fun providerSyncFailureText(rawError: String): String {
    val redacted = HttpClient.redact(rawError).trim()
    val status = Regex("""\bHTTP (\d{3})\b""").find(redacted)?.groupValues?.get(1)?.toIntOrNull()
    return when {
        status != null -> "Last sync failed. ${httpStatusReason(status)}"
        redacted.contains("SocketTimeoutException") -> "Last sync failed. $SLOW_REASON"
        redacted.isEmpty() || redacted.looksTechnical() -> "Last sync failed. $OFFLINE_REASON"
        else -> "Last sync failed: $redacted"
    }
}

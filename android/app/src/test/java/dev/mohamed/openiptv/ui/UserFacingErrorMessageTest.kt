package dev.mohamed.openiptv.ui

import dev.mohamed.openiptv.account.AccountCatalogHttpException
import dev.mohamed.openiptv.network.HttpException
import dev.mohamed.openiptv.network.credentialSafeFailure
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class UserFacingErrorMessageTest {
    @Test
    fun technicalMessagesNeverReachTheViewer() {
        val message = userFacingErrorMessage(
            IllegalStateException(
                "HTTP 403 for http://provider.example.test/live/demo/pass/42.ts?username=demo&password=pass&token=secret",
            ),
            fallback = "Unable to start playback",
        )

        assertEquals("Unable to start playback", message)
    }

    @Test
    fun httpFailuresSayWhatFailedAndWhy() {
        val message = userFacingErrorMessage(
            HttpException(statusCode = 500, message = "HTTP 500 for POST https://iptv.example.test"),
            fallback = "Unable to load the home screen",
        )

        assertEquals("Unable to load the home screen. The server isn't responding. Try again in a moment.", message)
        assertPlain(message)
    }

    @Test
    fun theSingleConnectionLimitIsExplained() {
        val message = userFacingErrorMessage(
            HttpException(statusCode = 511, message = "HTTP 511 for GET http://provider.example.test"),
            fallback = "Unable to switch channels",
        )

        assertEquals(
            "Unable to switch channels. Your provider's connection is in use. Stop watching on other devices, then try again.",
            message,
        )
    }

    @Test
    fun transportFailuresBecomeConnectionAdvice() {
        val timeout = userFacingErrorMessage(
            credentialSafeFailure(SocketTimeoutException("timeout"), "GET https://iptv.example.test"),
            fallback = "Unable to load guide",
        )
        assertEquals("Unable to load guide. The server took too long to answer. Try again in a moment.", timeout)
        assertPlain(timeout)

        val offline = userFacingErrorMessage(
            credentialSafeFailure(UnknownHostException("iptv.example.test"), "GET https://iptv.example.test"),
            fallback = "Unable to load library",
        )
        assertEquals("Unable to load library. Check the internet connection, then try again.", offline)
        assertPlain(offline)
    }

    @Test
    fun wrappedFailuresUseTheirCause() {
        val message = userFacingErrorMessage(
            IllegalStateException("Catalog page failed", SocketTimeoutException("Read timed out")),
            fallback = "Unable to load more items",
        )

        assertEquals("Unable to load more items. The server took too long to answer. Try again in a moment.", message)
    }

    @Test
    fun accountCatalogMessagesWrittenForPeoplePassThrough() {
        val unavailable = userFacingErrorMessage(
            AccountCatalogHttpException(statusCode = 503, retryable = true),
            fallback = "Unable to load the home screen",
        )
        assertEquals("The catalog is temporarily unavailable. Try again shortly.", unavailable)

        val other = userFacingErrorMessage(
            AccountCatalogHttpException(statusCode = 404, retryable = false),
            fallback = "Unable to load episodes",
        )
        assertEquals("Unable to load episodes. It's no longer available.", other)
    }

    @Test
    fun appMessagesPassThrough() {
        val message = userFacingErrorMessage(
            IllegalStateException("This version changed; open its details again"),
            fallback = "Unable to play",
        )

        assertEquals("This version changed; open its details again", message)
    }

    @Test
    fun userFacingErrorMessageUsesFallbackWhenMessageIsMissing() {
        val message = userFacingErrorMessage(RuntimeException(), fallback = "Unable to reconnect")

        assertEquals("Unable to reconnect", message)
    }

    @Test
    fun providerSyncFailuresArePlain() {
        assertEquals(
            "Last sync failed. Access was refused. Check the provider's sign-in details.",
            providerSyncFailureText("HTTP 401 for https://provider.example.test/player_api.php?username=demo&password=secret"),
        )
        assertEquals(
            "Last sync failed. Check the internet connection, then try again.",
            providerSyncFailureText("GET http://provider.example.test failed (UnknownHostException)"),
        )
        assertEquals(
            "Last sync failed: The playlist is empty",
            providerSyncFailureText("The playlist is empty"),
        )
    }

    private fun assertPlain(message: String) {
        assertFalse(message, message.contains("HTTP"))
        assertFalse(message, message.contains("://"))
        assertFalse(message, message.contains("Exception"))
    }
}

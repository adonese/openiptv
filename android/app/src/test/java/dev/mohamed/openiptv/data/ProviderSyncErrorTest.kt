package dev.mohamed.openiptv.data

import org.junit.Assert.assertEquals
import org.junit.Test

class ProviderSyncErrorTest {
    @Test
    fun providerSyncFailureMessageRedactsCredentialsBeforeStorage() {
        val message = providerSyncFailureMessage(
            IllegalStateException(
                "HTTP 401 for http://provider.example.test/player_api.php?username=demo&password=pass&token=secret",
            ),
        )

        assertEquals(
            "HTTP 401 for http://provider.example.test/player_api.php?username=<redacted>&password=<redacted>&token=<redacted>",
            message,
        )
    }
}

package dev.mohamed.openiptv.data

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.mohamed.openiptv.OpenIptvApplication
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

/** Read-only migration assertion: no credential value or configuration object is ever logged. */
@RunWith(AndroidJUnit4::class)
class ProviderCredentialUpgradeTest {
    @Test
    fun allExistingProviderCredentialsRemainDecryptable() = runBlocking {
        val application = InstrumentationRegistry.getInstrumentation()
            .targetContext
            .applicationContext as OpenIptvApplication
        val repository = application.container.repository
        val profiles = repository.providersSnapshot()
        var missingConfigurations = 0
        var unavailableCredentials = 0

        profiles.forEach { profile ->
            val configuration = repository.providerConfiguration(profile.id)
            if (configuration == null) {
                missingConfigurations += 1
            } else if (configuration.credentialsUnavailable) {
                unavailableCredentials += 1
            }
        }

        assertEquals("Every saved provider must still have a configuration", 0, missingConfigurations)
        assertEquals("Every saved provider credential must decrypt after upgrade", 0, unavailableCredentials)
    }
}

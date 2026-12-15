package dev.mohamed.openiptv.data

import dev.mohamed.openiptv.domain.ProviderProfile
import dev.mohamed.openiptv.domain.ProviderSecrets
import dev.mohamed.openiptv.domain.ProviderType
import org.junit.Assert.assertEquals
import org.junit.Test

class CatalogProviderAliasTest {
    @Test
    fun identicalCatalogProfilesAndSecretsShareTheOldestLocalIdentity() {
        val first = configuration(id = 1, password = "same-account")
        val duplicate = configuration(id = 2, password = "same-account")

        assertEquals(
            mapOf(1L to 1L, 2L to 1L),
            canonicalCatalogProviderIds(listOf(first, duplicate)),
        )
    }

    @Test
    fun sameEndpointWithDifferentAccountSecretsRemainsSeparate() {
        val first = configuration(id = 1, password = "first-account")
        val second = configuration(id = 2, password = "second-account")

        assertEquals(
            mapOf(1L to 1L, 2L to 2L),
            canonicalCatalogProviderIds(listOf(first, second)),
        )
    }

    @Test
    fun unavailableCredentialsNeverEstablishDuplicateIdentity() {
        val first = configuration(id = 1, password = "same-account")
        val unavailable = configuration(id = 2, password = "same-account").copy(
            credentialsUnavailable = true,
        )

        assertEquals(
            mapOf(1L to 1L, 2L to 2L),
            canonicalCatalogProviderIds(listOf(first, unavailable)),
        )
    }

    private fun configuration(id: Long, password: String) = ProviderConfiguration(
        profile = ProviderProfile(
            id = id,
            name = "OpenIPTVServer",
            type = ProviderType.CATALOG_SERVER,
            serverUrl = "https://catalog.example.test",
        ),
        secrets = ProviderSecrets(username = "viewer", password = password),
    )
}

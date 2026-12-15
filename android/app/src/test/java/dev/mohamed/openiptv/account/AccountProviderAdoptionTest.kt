package dev.mohamed.openiptv.account

import dev.mohamed.openiptv.data.ProviderConfiguration
import dev.mohamed.openiptv.domain.ProviderProfile
import dev.mohamed.openiptv.domain.ProviderSecrets
import dev.mohamed.openiptv.domain.ProviderType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AccountProviderAdoptionTest {
    private val namespace = "acct-0123456789abcdef0123456789abcdef0123456789abcdef"

    @Test
    fun disabledBlankCatalogShellIsNotAnAdoptionCandidate() {
        val configuration = ProviderConfiguration(
            ProviderProfile(
                id = 1L,
                configurationRevision = 1L,
                name = "",
                type = ProviderType.CATALOG_SERVER,
                serverUrl = "",
                enabled = false,
            ),
            ProviderSecrets(),
        )

        assertNull(previewProviderAdoption(namespace, configuration.profile))
        assertNull(prepareProviderAdoption(namespace, configuration))
    }

    @Test
    fun catalogPreviewIsCredentialFreeButConfirmedWritePreservesEncryptedFields() {
        val configuration = ProviderConfiguration(
            ProviderProfile(
                id = 2L,
                configurationRevision = 2L,
                name = "OpenIPTVServer",
                type = ProviderType.CATALOG_SERVER,
                serverUrl = "https://catalog.example.invalid",
            ),
            ProviderSecrets(
                accessToken = "provider-access-secret",
                customHeaders = mapOf("X-Device" to "living-room-secret"),
            ),
        )

        val prepared = requireNotNull(prepareProviderAdoption(namespace, configuration))
        val credentialFreePreview = requireNotNull(
            previewProviderAdoption(namespace, configuration.profile),
        )

        assertEquals(credentialFreePreview, prepared.preview)
        assertEquals("catalog_server", prepared.preview.kind)
        assertEquals("catalog.example.invalid", prepared.preview.sanitizedHost)
        assertFalse(prepared.preview.toString().contains("provider-access-secret"))
        assertFalse(prepared.preview.toString().contains("living-room-secret"))
        assertTrue(prepared.write.toJson().contains("provider-access-secret"))
        assertTrue(prepared.write.toJson().contains("header.X-Device"))
        assertFalse(prepared.write.toString().contains("provider-access-secret"))
    }

    @Test
    fun confirmationIsBoundToExactLocalRevisionAndRejectsCredentialBearingUserInfo() {
        val base = ProviderConfiguration(
            ProviderProfile(
                id = 2L,
                configurationRevision = 2L,
                name = "Server",
                type = ProviderType.CATALOG_SERVER,
                serverUrl = "https://catalog.example.invalid",
            ),
            ProviderSecrets(accessToken = "token"),
        )
        val first = requireNotNull(prepareProviderAdoption(namespace, base)).preview
        val revised = requireNotNull(
            prepareProviderAdoption(
                namespace,
                base.copy(profile = base.profile.copy(configurationRevision = 3L)),
            ),
        ).preview

        assertNotEquals(first.confirmationToken, revised.confirmationToken)
        assertNull(
            prepareProviderAdoption(
                namespace,
                base.copy(profile = base.profile.copy(serverUrl = "https://user:secret@catalog.example.invalid")),
            ),
        )
    }

    @Test
    fun processDeathAtPostResponseBoundaryFindsOnlyExactNormalizedRemoteFingerprint() {
        val local = ProviderConfiguration(
            ProviderProfile(
                id = 2L,
                configurationRevision = 2L,
                name = "OpenIPTVServer",
                type = ProviderType.CATALOG_SERVER,
                serverUrl = "https://catalog.example.invalid",
            ),
            ProviderSecrets(accessToken = "token", customHeaders = mapOf("X-Device" to "tv")),
        )
        val prepared = requireNotNull(prepareProviderAdoption(namespace, local))
        val committed = RemoteProviderProfile(
            id = "5cf3ee13-4812-4a38-b79a-44a523016c82",
            displayName = prepared.write.displayName,
            kind = prepared.write.kind,
            endpoint = prepared.write.endpoint,
            username = prepared.write.username,
            password = prepared.write.password,
            extra = prepared.write.extra,
            revision = 1L,
        )
        val unrelated = committed.copy(
            id = "4fb62b49-cd21-4990-8dc8-1b14533edb24",
            extra = committed.extra + ("access_token" to "different"),
        )

        assertEquals(
            listOf(committed),
            pendingAdoptionRemoteCandidates(prepared.write.fingerprint(), listOf(unrelated, committed)),
        )
        assertTrue(
            pendingAdoptionRemoteCandidates(prepared.write.fingerprint(), listOf(unrelated)).isEmpty(),
        )
    }

    @Test
    fun crashRecoveryNeverUsesAPortalEditedLiveRevisionForCompensation() {
        val edited = adoptionRecoveryFence(
            persistedRemoteRevision = 1L,
            persistedCompensatable = true,
            liveRemoteRevision = 2L,
        )
        val responseWasNeverPersisted = adoptionRecoveryFence(
            persistedRemoteRevision = null,
            persistedCompensatable = true,
            liveRemoteRevision = 2L,
        )

        assertEquals(1L, edited.remoteRevision)
        assertTrue(edited.compensatable)
        assertEquals(2L, responseWasNeverPersisted.remoteRevision)
        assertFalse(responseWasNeverPersisted.compensatable)
    }
}

package dev.mohamed.openiptv.ui

import dev.mohamed.openiptv.domain.ProviderProfile
import dev.mohamed.openiptv.domain.ProviderSecrets
import dev.mohamed.openiptv.domain.ProviderType
import dev.mohamed.openiptv.data.PersonalizationBoundary
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProviderEditorLoadStateTest {
    @Test
    fun accountBoundaryGuardRejectsSwitchAndSameAccountReloginEpochs() {
        val accountAFirst = PersonalizationBoundary("acct-aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa", 1L)
        val accountASecond = accountAFirst.copy(epoch = 2L)
        val accountB = PersonalizationBoundary("acct-bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb", 2L)

        assertTrue(personalizationBoundaryIsCurrent(accountAFirst, accountAFirst, accountAFirst))
        assertFalse(personalizationBoundaryIsCurrent(accountAFirst, accountAFirst, accountASecond))
        assertFalse(personalizationBoundaryIsCurrent(accountAFirst, accountB, accountB))
    }

    @Test
    fun repositoryRevisionsDoNotReloadAnEditorAndEraseItsComposeDraft() {
        assertFalse(shouldRefreshRouteForRepositoryRevision(AppRoute.ProviderEditor(7L)))
        assertFalse(shouldRefreshRouteForRepositoryRevision(AppRoute.ProviderEditor(null)))
        assertTrue(shouldRefreshRouteForRepositoryRevision(AppRoute.Providers))
        assertTrue(shouldRefreshRouteForRepositoryRevision(AppRoute.Home))
    }

    @Test
    fun providerEditorResultAppliesOnlyToMatchingProviderRoute() {
        val request = ProviderEditorLoadRequest(providerId = 7L)
        val profile = providerProfile(7L)
        val secrets = ProviderSecrets(username = "user", password = "pass")
        val state = AppUiState(route = AppRoute.ProviderEditor(7L))

        val loaded = state.applyProviderEditorResult(request, profile, secrets)

        requireNotNull(loaded)
        assertEquals(profile, loaded.providerEditor.profile)
        assertEquals(secrets, loaded.providerEditor.secrets)
    }

    @Test
    fun providerEditorLoadClearsAStaleFormUntilTheMatchingProviderArrives() {
        val request = ProviderEditorLoadRequest(providerId = 8L)
        val stale = AppUiState(
            route = AppRoute.ProviderEditor(8L),
            providerEditor = ProviderEditorState(
                profile = providerProfile(7L),
                secrets = ProviderSecrets(username = "stale"),
            ),
        )

        val loading = stale.prepareProviderEditorLoad(request)

        requireNotNull(loading)
        assertTrue(loading.providerEditor.loading)
        assertNull(loading.providerEditor.profile)
        assertEquals(ProviderSecrets(), loading.providerEditor.secrets)
    }

    @Test
    fun staleProviderEditorResultIsIgnoredAfterRouteChanges() {
        val request = ProviderEditorLoadRequest(providerId = 7L)
        val state = AppUiState(route = AppRoute.Providers)

        assertNull(state.applyProviderEditorResult(request, providerProfile(7L), ProviderSecrets(username = "stale")))
        assertFalse(state.isProviderEditorLoadActive(request))
    }

    @Test
    fun accountBoundaryClearsDecryptedEditorAndPendingAccountActions() {
        val stale = AppUiState(
            route = AppRoute.ProviderEditor(7L),
            providers = listOf(providerProfile(7L)),
            catalogProviderAliases = mapOf(7L to 8L),
            selectedProviderId = 7L,
            stats = mapOf("media" to 123L),
            searchQuery = "Account A search",
            library = LibraryState(filter = dev.mohamed.openiptv.domain.LibraryFilter(providerId = 7L)),
            providerEditor = ProviderEditorState(
                profile = providerProfile(7L),
                secrets = ProviderSecrets(username = "account-a", password = "secret-a"),
                saving = true,
            ),
            parentalPromptVisible = true,
            parentalPromptRequestId = 17L,
            parentalPromptSubmitting = true,
            parentalPromptError = "Account A PIN failure",
            message = UiMessage(
                text = "Account A action",
            ),
        )

        val reset = stale.resetForPersonalizationBoundary(AppRoute.Home)

        assertEquals(AppRoute.Home, reset.route)
        assertEquals(ProviderEditorState(), reset.providerEditor)
        assertTrue(reset.providers.isEmpty())
        assertTrue(reset.catalogProviderAliases.isEmpty())
        assertNull(reset.selectedProviderId)
        assertNull(reset.library.filter.providerId)
        assertTrue(reset.stats.isEmpty())
        assertEquals("", reset.searchQuery)
        assertFalse(reset.parentalPromptVisible)
        assertEquals(0L, reset.parentalPromptRequestId)
        assertFalse(reset.parentalPromptSubmitting)
        assertNull(reset.parentalPromptError)
        assertNull(reset.message)
    }

    @Test
    fun staleProviderEditorResultIsIgnoredAfterDifferentProviderOpens() {
        val request = ProviderEditorLoadRequest(providerId = 7L)
        val state = AppUiState(route = AppRoute.ProviderEditor(8L))

        assertNull(state.applyProviderEditorResult(request, providerProfile(7L), ProviderSecrets(username = "stale")))
        assertFalse(state.isProviderEditorLoadActive(request))
    }

    @Test
    fun providerEditorLoadFailureCannotTurnAnEditRouteIntoAnAddForm() {
        val request = ProviderEditorLoadRequest(providerId = 7L)
        val state = AppUiState(
            route = AppRoute.ProviderEditor(7L),
            providerEditor = ProviderEditorState(loading = true),
        )

        val failed = state.applyProviderEditorLoadFailure(request, "Provider no longer exists")

        requireNotNull(failed)
        assertFalse(failed.providerEditor.loading)
        assertNull(failed.providerEditor.profile)
        assertEquals("Provider no longer exists", failed.providerEditor.error)
    }

    @Test
    fun staleProviderEditorLoadFailureIsIgnoredAfterRouteChanges() {
        val request = ProviderEditorLoadRequest(providerId = 7L)
        val state = AppUiState(route = AppRoute.ProviderEditor(8L))

        assertNull(state.applyProviderEditorLoadFailure(request, "Stale failure"))
    }

    @Test
    fun newProviderResultAppliesOnlyToNewProviderRoute() {
        val request = ProviderEditorLoadRequest(providerId = null)
        val state = AppUiState(route = AppRoute.ProviderEditor(null))

        val loaded = state.applyProviderEditorResult(request, profile = null, secrets = ProviderSecrets())

        requireNotNull(loaded)
        assertNull(loaded.providerEditor.profile)
        assertTrue(loaded.isProviderEditorLoadActive(request))
    }

    @Test
    fun providerEditorSaveStartsOnlyOnMatchingProviderRoute() {
        val request = ProviderEditorSaveRequest(id = 1L, providerId = 7L)
        val profile = providerProfile(7L)
        val state = AppUiState(
            route = AppRoute.ProviderEditor(7L),
            providerEditor = ProviderEditorState(profile = profile, error = "Old error"),
        )

        val saving = state.prepareProviderEditorSave(request)

        requireNotNull(saving)
        assertTrue(saving.providerEditor.saving)
        assertNull(saving.providerEditor.error)
        assertEquals(profile, saving.providerEditor.profile)
        assertNull(AppUiState(route = AppRoute.Providers).prepareProviderEditorSave(request))
    }

    @Test
    fun providerEditorSaveRequestRejectsAProfileFromAnotherRoute() {
        val existingRequest = ProviderEditorSaveRequest(id = 1L, providerId = 7L)
        val newRequest = ProviderEditorSaveRequest(id = 2L, providerId = null)

        assertTrue(existingRequest.accepts(providerProfile(7L)))
        assertFalse(existingRequest.accepts(providerProfile(8L)))
        assertTrue(newRequest.accepts(providerProfile(0L)))
        assertFalse(newRequest.accepts(providerProfile(7L)))
    }

    @Test
    fun providerEditorSaveFailureAppliesOnlyToActiveProviderRoute() {
        val request = ProviderEditorSaveRequest(id = 1L, providerId = 7L)
        val state = AppUiState(
            route = AppRoute.ProviderEditor(7L),
            providerEditor = ProviderEditorState(profile = providerProfile(7L), saving = true),
        )

        val failed = state.applyProviderEditorSaveFailure(request, "Connection failed")

        requireNotNull(failed)
        assertFalse(failed.providerEditor.saving)
        assertEquals("Connection failed", failed.providerEditor.error)
        assertNull(state.copy(route = AppRoute.Providers).applyProviderEditorSaveFailure(request, "Stale failure"))
        assertNull(state.copy(route = AppRoute.ProviderEditor(8L)).applyProviderEditorSaveFailure(request, "Stale failure"))
    }

    @Test
    fun providerEditorSaveSuccessAppliesOnlyToActiveProviderRoute() {
        val request = ProviderEditorSaveRequest(id = 1L, providerId = 7L)
        val state = AppUiState(
            route = AppRoute.ProviderEditor(7L),
            providerEditor = ProviderEditorState(profile = providerProfile(7L), saving = true),
        )

        val saved = state.applyProviderEditorSaveSuccess(request)

        requireNotNull(saved)
        assertFalse(saved.providerEditor.saving)
        assertNull(saved.providerEditor.profile)
        assertNull(saved.providerEditor.error)
        assertNull(state.copy(route = AppRoute.Providers).applyProviderEditorSaveSuccess(request))
        assertNull(state.copy(route = AppRoute.ProviderEditor(8L)).applyProviderEditorSaveSuccess(request))
    }

    @Test
    fun stalkerMacInputNormalizesCommonRemoteEntryForms() {
        val expected = "00:1A:79:AB:CD:EF"

        assertEquals(expected, normalizeStalkerMacInput("001a79abcdef"))
        assertEquals(expected, normalizeStalkerMacInput("00-1a-79-ab-cd-ef"))
        assertEquals(expected, normalizeStalkerMacInput("001a.79ab.cdef"))
        assertEquals(expected, normalizeStalkerMacInput("00:1a:79:ab:cd:ef"))
        assertEquals(expected, normalizeStalkerMacInput(" 00 1a 79 ab cd ef "))
    }

    @Test
    fun stalkerMacInputLeavesIncompleteOrInvalidValuesEditable() {
        assertEquals("00:1A", normalizeStalkerMacInput("00:1a"))
        assertEquals("00:1G:79:AB:CD:EF", normalizeStalkerMacInput("00:1g:79:ab:cd:ef"))
        assertFalse(isCompleteStalkerMacInput("00:1a"))
        assertFalse(isCompleteStalkerMacInput("00:1g:79:ab:cd:ef"))
    }

    @Test
    fun stalkerRequiredFieldsRequireCompleteMacAddress() {
        assertTrue(
            providerRequiredFieldsReady(
                type = ProviderType.STALKER,
                serverUrl = "http://portal.example/stalker_portal/c/",
                playlistUrl = "",
                username = "",
                password = "",
                macAddress = "00:1A:79:AB:CD:EF",
                accessToken = "",
                userId = "",
            ),
        )
        assertTrue(isCompleteStalkerMacInput("001a79abcdef"))
        assertFalse(
            providerRequiredFieldsReady(
                type = ProviderType.STALKER,
                serverUrl = "http://portal.example/stalker_portal/c/",
                playlistUrl = "",
                username = "",
                password = "",
                macAddress = "00:1A",
                accessToken = "",
                userId = "",
            ),
        )
    }

    @Test
    fun jellyfinRequiredFieldsAcceptPasswordOrTokenAuthentication() {
        fun ready(username: String = "", password: String = "", accessToken: String = "", userId: String = "") =
            providerRequiredFieldsReady(
                type = ProviderType.JELLYFIN,
                serverUrl = "https://jellyfin.example",
                playlistUrl = "",
                username = username,
                password = password,
                macAddress = "",
                accessToken = accessToken,
                userId = userId,
            )

        assertTrue(ready(username = "demo-user", password = "demo-pass"))
        assertTrue(ready(accessToken = "demo-token", userId = "demo-user-id"))
        assertFalse(ready(username = "demo-user"))
        assertFalse(ready(accessToken = "demo-token"))
        assertFalse(ready(userId = "demo-user-id"))
    }

    @Test
    fun catalogServerRequiredFieldsAcceptReadPasswordOrBearerToken() {
        fun ready(username: String = "", password: String = "", accessToken: String = "") =
            providerRequiredFieldsReady(
                type = ProviderType.CATALOG_SERVER,
                serverUrl = "https://iptv.example",
                playlistUrl = "",
                username = username,
                password = password,
                macAddress = "",
                accessToken = accessToken,
                userId = "",
            )

        assertTrue(ready(username = "client", password = "secret"))
        assertTrue(ready(accessToken = "token"))
        assertFalse(ready(username = "client"))
        assertFalse(ready(password = "secret"))
    }

    private fun providerProfile(id: Long): ProviderProfile =
        ProviderProfile(
            id = id,
            name = "Provider $id",
            type = ProviderType.XTREAM,
            serverUrl = "http://example.com",
        )
}

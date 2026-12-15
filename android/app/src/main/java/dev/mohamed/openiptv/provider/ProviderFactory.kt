package dev.mohamed.openiptv.provider

import android.content.Context
import dev.mohamed.openiptv.account.AccountCatalogAccess
import dev.mohamed.openiptv.account.StaleAccountGenerationException
import dev.mohamed.openiptv.account.forManagedProvider
import dev.mohamed.openiptv.data.SettingsStore
import dev.mohamed.openiptv.domain.ProviderProfile
import dev.mohamed.openiptv.domain.ProviderSecrets
import dev.mohamed.openiptv.domain.ProviderType
import dev.mohamed.openiptv.network.HttpClient
import dev.mohamed.openiptv.network.ProviderRequestScope

class ProviderFactory(
    private val context: Context,
    private val settings: SettingsStore,
    private val http: HttpClient,
    private val accountCatalogAccess: () -> AccountCatalogAccess? = { null },
) {
    fun create(
        profile: ProviderProfile,
        secrets: ProviderSecrets,
        requestScope: ProviderRequestScope? = null,
    ): ProviderClient {
        val offset = settings.settings.value.epgOffsetMinutes
        return when (profile.type) {
            ProviderType.XTREAM -> XtreamProviderClient(profile, secrets, http, offset, requestScope)
            ProviderType.M3U -> M3uProviderClient(context, profile, secrets, http, offset, requestScope)
            ProviderType.STALKER -> StalkerProviderClient(profile, secrets, http, requestScope)
            ProviderType.JELLYFIN -> JellyfinProviderClient(profile, secrets, http, offset, requestScope)
            ProviderType.CATALOG_SERVER -> {
                val access = accountCatalogAccess()?.forManagedProvider(secrets.customHeaders)
                val base = profile.serverUrl.ifBlank { profile.playlistUrl }
                // Household viewers share account providers; ownership is account-wide.
                val namespace = access?.activeOwnerNamespace(base)
                if (namespace != null && namespace != profile.ownerNamespace) {
                    throw StaleAccountGenerationException()
                }
                CatalogServerProviderClient(profile, secrets, http, offset, requestScope, access)
            }
        }
    }

    fun cancelRequests(scope: ProviderRequestScope) = http.cancelRequests(scope)

    fun cancelProviderRequests(providerId: Long) = http.cancelProviderRequests(providerId)

    fun isRequestScopeCancelled(scope: ProviderRequestScope): Boolean = http.isScopeCancelled(scope)

    fun releaseScope(scope: ProviderRequestScope) = http.releaseScope(scope)
}

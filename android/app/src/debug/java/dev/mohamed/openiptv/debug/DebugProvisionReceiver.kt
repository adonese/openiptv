package dev.mohamed.openiptv.debug

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import dev.mohamed.openiptv.OpenIptvApplication
import dev.mohamed.openiptv.domain.ProviderProfile
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

class DebugProvisionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION) return
        val pending = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            runCatching {
                val app = context.applicationContext as OpenIptvApplication
                val repository = app.container.repository
                val request = intent.debugProvisionRequest()
                val name = request.name.trim().ifBlank { "ADB provisioned provider" }
                val serverUrl = request.serverUrl.trim()
                val playlistUrl = request.playlistUrl.trim()
                val providers = repository.providersSnapshot()
                val existing = request.providerId
                    ?.let { id -> providers.firstOrNull { it.id == id } }
                    ?: providers.firstOrNull { provider ->
                        provider.type == request.type &&
                            provider.serverUrl.trimEnd('/') == serverUrl.trimEnd('/') &&
                            provider.playlistUrl.trimEnd('/') == playlistUrl.trimEnd('/')
                    }
                require(existing == null || existing.type == request.type) {
                    "Provider ${request.providerId} has a different type"
                }
                val profile = ProviderProfile(
                    id = existing?.id ?: 0,
                    configurationRevision = existing?.configurationRevision ?: 0,
                    name = name,
                    type = request.type,
                    serverUrl = serverUrl,
                    playlistUrl = playlistUrl,
                    epgUrl = request.epgUrl.trim(),
                    userAgent = request.userAgent.trim().ifBlank { ProviderProfile.DEFAULT_USER_AGENT },
                    macAddress = request.macAddress.trim(),
                    enabled = request.enabled,
                    syncIntervalHours = request.syncIntervalHours ?: existing?.syncIntervalHours ?: 6,
                    lastSyncAt = existing?.lastSyncAt,
                    lastSyncError = existing?.lastSyncError,
                    createdAt = existing?.createdAt ?: System.currentTimeMillis(),
                )
                val outcome = repository.saveProvider(
                    profile = profile,
                    secrets = request.secrets,
                    syncImmediately = request.syncImmediately,
                )
                val persisted = requireNotNull(repository.providerConfiguration(outcome.providerId)) {
                    "Provisioned provider could not be read back"
                }
                check(!persisted.credentialsUnavailable && persisted.secrets == request.secrets) {
                    "Provisioned credentials did not persist"
                }
                pending.resultCode = 0
                pending.resultData = buildString {
                    append("Provisioned provider ${outcome.providerId}")
                    append("; credentials saved; accessToken=")
                    append(if (persisted.secrets.accessToken.isNotBlank()) "present" else "not-set")
                    if (outcome.credentialFinalizationPending) append("; credential finalization pending")
                    if (outcome.backgroundWorkSchedulingFailed) append("; background sync was not scheduled")
                }
                Log.i(TAG, "Provisioned provider ${outcome.providerId} from debug broadcast")
            }.onFailure { error ->
                pending.resultCode = 1
                pending.resultData = error.message ?: error.javaClass.simpleName
                Log.e(TAG, "Debug provider provisioning failed", error)
            }
            pending.finish()
        }
    }

    companion object {
        const val ACTION = "dev.mohamed.openiptv.community.debug.PROVISION_PROVIDER"
        const val PAYLOAD_EXTRA = "payloadBase64Url"
        private const val TAG = "DebugProvision"
    }
}

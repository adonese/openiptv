package dev.mohamed.openiptv

import android.content.Context
import dev.mohamed.openiptv.account.AccountSession
import dev.mohamed.openiptv.data.IptvDatabase
import dev.mohamed.openiptv.data.IptvRepository
import dev.mohamed.openiptv.data.PersonalizationIdentityStore
import dev.mohamed.openiptv.data.SecretVault
import dev.mohamed.openiptv.data.SeriesFillerSkipStore
import dev.mohamed.openiptv.data.SettingsStore
import dev.mohamed.openiptv.data.StreamTelemetry
import dev.mohamed.openiptv.network.HttpClient
import dev.mohamed.openiptv.playback.AudioTrackPreferenceStore
import dev.mohamed.openiptv.provider.ProviderFactory
import dev.mohamed.openiptv.subtitle.OpenSubtitlesClient
import dev.mohamed.openiptv.subtitle.SubtitleCache
import dev.mohamed.openiptv.subtitle.SubtitleCredentialStore
import dev.mohamed.openiptv.subtitle.SeriesOnlineSubtitleStore
import dev.mohamed.openiptv.subtitle.SubtitleRepository
import dev.mohamed.openiptv.subtitle.SubtitlePreferenceStore
import dev.mohamed.openiptv.subtitle.SubtitleSelectionStore
import dev.mohamed.openiptv.update.AppUpdateManager

class AppContainer(context: Context) {
    private val appContext = context.applicationContext
    val settings = SettingsStore(appContext)
    val personalizationIdentity = PersonalizationIdentityStore(appContext)
    val database = IptvDatabase(appContext)
    val vault = SecretVault(appContext, database::providerSecretMutation)
    val http = HttpClient(appContext) { settings.settings.value.diagnosticsEnabled }
    internal val appUpdateManager = AppUpdateManager(appContext, http)
    val providerFactory = ProviderFactory(appContext, settings, http) { accountSession }
    val repository = IptvRepository(
        appContext,
        database,
        vault,
        settings,
        providerFactory,
        personalizationIdentity,
        http,
        accountCatalogAccess = { accountSession },
    )
    internal val playbackThumbnails by lazy {
        dev.mohamed.openiptv.playback.PlaybackThumbnailStore(
            java.io.File(appContext.cacheDir, "playback-thumbnails-v1"),
            { repository.personalizationBoundary.value },
        )
    }
    private val streamRedirectPrewarmerDelegate = lazy {
        // The first play after a launch can resolve a known redirector in parallel with player
        // startup. Only origins (scheme://host[:port]) are stored; stream URLs never are.
        val origins = appContext.getSharedPreferences(STREAM_REDIRECT_ORIGIN_PREFS, Context.MODE_PRIVATE)
        val cache = dev.mohamed.openiptv.playback.StreamRedirectCache.shared
        cache.seedRedirectingOrigins(origins.getStringSet(STREAM_REDIRECT_ORIGINS_KEY, emptySet()).orEmpty())
        cache.onRedirectingOriginLearned = { origin ->
            val stored = origins.getStringSet(STREAM_REDIRECT_ORIGINS_KEY, emptySet()).orEmpty()
            if (origin !in stored) {
                origins.edit().putStringSet(STREAM_REDIRECT_ORIGINS_KEY, (stored + origin).toList().takeLast(16).toSet()).apply()
            }
        }
        dev.mohamed.openiptv.playback.StreamRedirectPrewarmer(
            dev.mohamed.openiptv.playback.StreamRedirectPrewarmer.redirectProbeClient(http.client),
            cache,
        )
    }
    internal val streamRedirectPrewarmer by streamRedirectPrewarmerDelegate

    internal fun cancelStreamRedirectPrewarm() {
        if (streamRedirectPrewarmerDelegate.isInitialized()) streamRedirectPrewarmerDelegate.value.cancel()
    }

    internal val streamTelemetry by lazy {
        StreamTelemetry(appContext, repository, personalizationIdentity) { accountSession }
    }
    internal val accountSession: AccountSession by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        AccountSession(appContext, repository)
    }
    private val subtitleCredentialStore = SubtitleCredentialStore(
        appContext,
        database::activePersonalizationUserStateNamespace,
        database::providerOwnerNamespaceFor,
    )
    private val subtitleCache = SubtitleCache(appContext)
    private val subtitleSelectionStore = SubtitleSelectionStore(appContext)
    private val subtitlePreferenceStore = SubtitlePreferenceStore(appContext)
    internal val audioTrackPreferences = AudioTrackPreferenceStore(appContext)
    internal val seriesFillerSkips = SeriesFillerSkipStore(appContext)
    val subtitleRepository = SubtitleRepository(
        credentialStore = subtitleCredentialStore,
        client = OpenSubtitlesClient(http, "OpenIPTV v${BuildConfig.VERSION_NAME}"),
        cache = subtitleCache,
        selectionStore = subtitleSelectionStore,
        preferenceStore = subtitlePreferenceStore,
        adoptedPreferenceSink = repository::enqueueAdoptedSubtitlePreference,
        seriesOnlineStore = SeriesOnlineSubtitleStore(appContext),
        automaticSelections = SubtitleSelectionStore(appContext, "automatic_episode_subtitle_cache_v1"),
        translationService = repository.subtitleTranslations,
        liveTranslationMarkers = dev.mohamed.openiptv.subtitle.LiveTranslationMarkerStore(appContext),
        versionPeers = database::exactWorkPeerMediaIds,
    )
}

private const val STREAM_REDIRECT_ORIGIN_PREFS = "stream_redirect_origins_v1"
private const val STREAM_REDIRECT_ORIGINS_KEY = "redirecting_origins"

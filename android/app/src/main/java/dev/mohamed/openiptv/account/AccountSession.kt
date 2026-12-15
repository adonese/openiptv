package dev.mohamed.openiptv.account

import android.content.Context
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.net.Uri
import android.os.SystemClock
import android.util.Log
import dev.mohamed.openiptv.OpenIptvApplication
import dev.mohamed.openiptv.R
import dev.mohamed.openiptv.data.AccountPersonalizationMigrationCounts
import dev.mohamed.openiptv.data.AccountSynchronizationStatus
import dev.mohamed.openiptv.data.IptvRepository
import dev.mohamed.openiptv.data.timedSynchronized
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

internal const val ACCOUNT_STORAGE_UNAVAILABLE_TITLE = "Account storage is unavailable"

/** User-visible state for the shared handset and television account journey. */
sealed interface AccountState {
    data object Loading : AccountState
    data object Welcome : AccountState

    data class DeviceCode(
        val auth: DeviceAuthorization,
        val secondsRemaining: Long,
        val status: String,
    ) : AccountState

    data class NeedsProvider(
        val setupUrl: String,
        val accountName: String?,
        val localProviderCount: Int,
        val adoptionCandidates: List<ProviderAdoptionPreview> = emptyList(),
        val personalizationMigration: PersonalizationMigrationPreview? = null,
        val synchronization: AccountSynchronizationStatus = AccountSynchronizationStatus(),
    ) : AccountState

    data class Ready(
        val accountName: String?,
        val providerCount: Int,
        val adoptionCandidates: List<ProviderAdoptionPreview> = emptyList(),
        val personalizationMigration: PersonalizationMigrationPreview? = null,
        val synchronization: AccountSynchronizationStatus = AccountSynchronizationStatus(),
    ) : AccountState

    data class Error(
        val title: String,
        val message: String,
        val retryable: Boolean,
        val requiresSignIn: Boolean = false,
    ) : AccountState
}

/** Non-secret dry-run shown before any legacy personalization is copied or queued. */
data class PersonalizationMigrationPreview(
    val eligibleProviders: Int,
    val favorites: Int,
    val progress: Int,
    val watched: Int,
    val interactions: Int,
    val recommendationSnapshots: Int,
    val confirmationToken: String,
)

/**
 * Owns authentication, encrypted account state, and account-provider reconciliation.
 *
 * Account synchronization is additive to the existing catalog authentication path. In
 * particular, a Keycloak access token is never written to [IptvRepository]'s provider vault and
 * none of the pre-account database, preference, or Android Keystore names are changed.
 */
internal class AccountSession(
    context: Context,
    private val repository: IptvRepository,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    private val accountHttp: AccountHttpClient = AccountHttpClient(),
) : AccountCatalogAccess {
    private val appContext = context.applicationContext
    private val enabled = appContext.resources.getBoolean(R.bool.openiptv_account_enabled)
    private val reminderDays = appContext.resources
        .getInteger(R.integer.openiptv_account_reminder_days)
        .coerceIn(1, MAX_REMINDER_DAYS)
    private val config = AccountAuthConfig.from(appContext)
    private val store = EncryptedAccountStore(appContext)
    private val catalogHttp = AccountHttpClient.catalog()
    private val auth = KeycloakDeviceClient(config)
    private val accountApi = AccountApiClient(config, accountHttp)
    private val providerOwnershipStore = AccountProviderOwnershipStore(appContext, store)
    private val registry = ManagedProviderRegistry(
        providerOwnershipStore,
        AccountManagedProviderSink(repository),
        accountIssuer = config.issuer,
        managedCatalogBaseUrl = config.catalogBaseUrl,
    )
    private val operationMutex = Mutex()
    private val tokenRefreshMutex = Mutex()
    /** Serializes repository overlay transitions without ever nesting lifecycleLock into them. */
    private val accountTransitionLock = Any()
    private val lifecycleLock = Any()
    private val initialized = AtomicBoolean(false)
    private val initializationComplete = CountDownLatch(1)

    @Volatile
    private var initializationOwnerThread: Thread? = null

    private val _state = MutableStateFlow<AccountState>(AccountState.Loading)
    val state: StateFlow<AccountState> = _state.asStateFlow()

    @Volatile
    private var tokens: TokenBundle? = null

    @Volatile
    private var activeAccount: StoredAccount? = null

    @Volatile
    private var secureStorageAvailable = true

    @Volatile
    private var accountStorageResetEligible = false

    private var generation = 0L
    private var accountEpoch = 0L
    private var activePersonalizationNamespace: String? = null
    /** The selected household viewer; [activePersonalizationNamespace] is derived from it. */
    private var activeViewer: ViewerProfile = ViewerProfile.MAIN
    private val _viewers = MutableStateFlow(ViewerProfilesState())
    val viewers: StateFlow<ViewerProfilesState> = _viewers.asStateFlow()
    private val viewerOperationMutex = Mutex()
    private var deviceJob: Job? = null
    private var syncJob: Job? = null
    private var providerPollingJob: Job? = null
    private var retryAction = RetryAction.NONE
    private var retryAdoption: ProviderAdoptionPreview? = null
    private var retryPersonalizationMigration: PersonalizationMigrationPreview? = null
    private var remindAfterEpochSeconds = 0L
    private var lastForegroundSyncElapsedMillis = -FOREGROUND_SYNC_INTERVAL_MILLIS

    /**
     * Loads only the new encrypted account records and starts a non-blocking refresh.
     *
     * A missing token immediately publishes [AccountState.Welcome], avoiding a first-run Loading
     * deadlock. Unreadable credentials preserve the durable account namespace and revoke network
     * capability. Only a device with no account affinity starts in its separate guest namespace.
     */
    fun initialize() {
        if (!initialized.compareAndSet(false, true)) {
            if (initializationOwnerThread === Thread.currentThread()) {
                // A synchronous repository callback during activation must fail closed at the
                // access methods below instead of waiting on its own initialization latch.
                return
            }
            // WorkManager and UI can enter a cold process concurrently. The winner must finish
            // restoring (or fail-closing) both the session and repository boundary before any
            // other caller is allowed to decide which durable namespace is active.
            initializationComplete.await()
            return
        }
        initializationOwnerThread = Thread.currentThread()
        var startupWork: AccountStartupWork? = null
        try {
            if (!enabled) {
                _state.value = AccountState.Welcome
                return
            }

            val shouldSync = synchronized(accountTransitionLock) {
                val stored = try {
                    val loadedTokens = store.get(TOKENS_RECORD)
                        ?.let { TokenBundle.fromJson(JSONObject(it)) }
                    val loadedAccount = store.get(ACCOUNT_RECORD)?.let(StoredAccount::fromJson)
                    val loadedReminder = store.get(REMINDER_RECORD)?.toLongOrNull()
                        ?.takeIf { it >= 0L }
                        ?: 0L
                    val loadedViewer = loadedAccount?.let { storedViewerFor(it.subject) } ?: ViewerProfile.MAIN
                    val loadedViewers = loadedAccount?.let { storedViewerListFor(it.subject) }.orEmpty()
                    AccountInitializationSnapshot(
                        tokens = loadedTokens,
                        account = loadedAccount,
                        reminderEpochSeconds = loadedReminder,
                        namespace = loadedAccount?.let { account ->
                            viewerNamespaceOf(account.subject, loadedViewer)
                        },
                        viewer = loadedViewer,
                        viewers = loadedViewers,
                    )
                } catch (_: Exception) {
                    // Credential confidentiality and account-data ownership are separate. The
                    // database keeps only an opaque acct-* namespace, so it remains safe and
                    // useful even when Android Keystore can no longer decrypt the bearer.
                    val durableNamespace = runCatching {
                        repository.durablePersonalizationNamespace()
                    }.getOrNull()
                    val retainedEpoch = synchronized(lifecycleLock) {
                        (accountEpoch + 1L).coerceAtLeast(1L)
                    }
                    val retainedBoundary = durableNamespace
                        ?.takeIf(String::isAccountPersonalizationNamespace)
                        ?.let { namespace ->
                            runCatching {
                                repository.activateAccountPersonalization(
                                    namespace = namespace,
                                    epoch = retainedEpoch,
                                    seedFromLegacyIfNew = false,
                                    recoverSchedules = false,
                                )
                                repository.suspendAccountPersonalization(namespace)
                            }
                            repository.personalizationBoundary.value
                                .takeIf { it.namespace == namespace }
                        }
                    if (durableNamespace == LEGACY_PERSONALIZATION_NAMESPACE) {
                        runCatching(repository::restoreLegacyPersonalization)
                    }
                    synchronized(lifecycleLock) {
                        // Only encrypted-record read/parse failures make the narrowly scoped
                        // reset action eligible. Repository/WorkManager failures are handled
                        // separately below and must never be described as Keystore corruption.
                        tokens = null
                        activeAccount = null
                        activeViewer = ViewerProfile.MAIN
                        activePersonalizationNamespace = retainedBoundary?.namespace
                        accountEpoch = retainedBoundary?.epoch ?: retainedEpoch
                        generation += 1L
                        deviceJob?.cancel()
                        syncJob?.cancel()
                        providerPollingJob?.cancel()
                        deviceJob = null
                        syncJob = null
                        providerPollingJob = null
                        retryAction = RetryAction.NONE
                    }
                    secureStorageAvailable = false
                    accountStorageResetEligible = true
                    _state.value = AccountState.Error(
                        title = ACCOUNT_STORAGE_UNAVAILABLE_TITLE,
                        message = if (retainedBoundary != null) {
                            "Your account history is still selected on this device. Reset only the unreadable sign-in, then authenticate again to resume server sync."
                        } else {
                            "OpenIPTV can still use every provider and preference already saved on this device."
                        },
                        retryable = false,
                    )
                    return@synchronized false
                }
                var loaded = stored
                try {
                    val durableNamespace = repository.durablePersonalizationNamespace()
                        .takeIf(String::isAccountPersonalizationNamespace)
                    loaded = stored.copy(
                        // A missing credential record is not an explicit sign-out. Preserve the
                        // opaque SQLite affinity so offline writes cannot fork into legacy-v1 and
                        // a same-account reauthentication can converge with the server.
                        namespace = stored.namespace ?: durableNamespace,
                    )
                    // The stored account owns its personalization even while its bearer is absent
                    // or expired. Network capability is still gated independently by [tokens].
                    val loadedEpoch = synchronized(lifecycleLock) {
                        if (loaded.namespace == null) {
                            accountEpoch
                        } else {
                            (accountEpoch + 1L).coerceAtLeast(1L)
                        }
                    }
                    loaded.account?.let { registry.restoreOwnership(it.subject) }
                    loaded.account?.let { account ->
                        // A household viewer shares its account's providers. Bind the mapping
                        // before the overlay switch so shared providers remain visible.
                        loaded.namespace?.let {
                            repository.registerViewerNamespace(it, ownerNamespaceOf(account.subject), loaded.viewer.isKids)
                        }
                    }
                    loaded.namespace?.let {
                        repository.activateAccountPersonalization(
                            namespace = it,
                            epoch = loadedEpoch,
                            seedFromLegacyIfNew = false,
                            recoverSchedules = false,
                        )
                    } ?: repository.restoreLegacyPersonalization()
                    synchronized(lifecycleLock) {
                        tokens = loaded.tokens
                        activeAccount = loaded.account
                        activeViewer = if (loaded.account != null) loaded.viewer else ViewerProfile.MAIN
                        remindAfterEpochSeconds = loaded.reminderEpochSeconds
                        // The last known household lets the launch picker appear without a request.
                        if (loaded.account != null) _viewers.update { it.copy(profiles = loaded.viewers) }
                        activePersonalizationNamespace = loaded.namespace
                        accountEpoch = loadedEpoch
                    }
                    secureStorageAvailable = true
                    accountStorageResetEligible = false
                    if (loaded.tokens == null) {
                        _state.value = if (loaded.account == null) {
                            AccountState.Welcome
                        } else {
                            AccountState.Error(
                                title = "Sign-in required",
                                message = "Sign in again to synchronize your account.",
                                retryable = true,
                                requiresSignIn = true,
                            )
                        }
                        false
                    } else {
                        _state.value = loaded.account?.toState() ?: AccountState.Loading
                        true
                    }
                } catch (_: Exception) {
                    val retainedBoundary = repository.personalizationBoundary.value
                        .takeIf { boundary ->
                            loaded.namespace != null && boundary.namespace == loaded.namespace
                        }
                    synchronized(lifecycleLock) {
                        // A repository activation failure does not imply corrupt encrypted
                        // storage. Keep the durable account boundary and bearer only when the
                        // repository proves it selected that exact namespace; otherwise fail
                        // closed without deleting or relabeling any account record.
                        tokens = loaded.tokens.takeIf { retainedBoundary != null }
                        activeAccount = loaded.account.takeIf { retainedBoundary != null }
                        activeViewer = loaded.viewer.takeIf { retainedBoundary != null && activeAccount != null }
                            ?: ViewerProfile.MAIN
                        activePersonalizationNamespace = retainedBoundary?.namespace
                        accountEpoch = retainedBoundary?.epoch ?: accountEpoch
                        remindAfterEpochSeconds = loaded.reminderEpochSeconds
                        generation += 1L
                        deviceJob?.cancel()
                        syncJob?.cancel()
                        providerPollingJob?.cancel()
                        deviceJob = null
                        syncJob = null
                        providerPollingJob = null
                        retryAction = if (tokens != null) RetryAction.SYNC else signInRetryAction()
                    }
                    retainedBoundary?.namespace?.let { namespace ->
                        runCatching { repository.suspendAccountPersonalization(namespace) }
                    }
                    secureStorageAvailable = true
                    accountStorageResetEligible = false
                    _state.value = AccountState.Error(
                        title = "Account personalization could not be restored",
                        message = "Your saved account records are unchanged. Try again to restore synchronization.",
                        retryable = true,
                    )
                    false
                }
            }
            if (shouldSync) {
                startupWork = synchronized(lifecycleLock) {
                    AccountStartupWork(
                        generation = generation,
                        namespace = activePersonalizationNamespace,
                        epoch = accountEpoch,
                        showLoading = activeAccount == null,
                    )
                }
            }
        } finally {
            initializationOwnerThread = null
            initializationComplete.countDown()
            publishViewerState()
        }
        startupWork?.let { work ->
            // Workers use isActive(), which deliberately fails closed until the entire saved
            // session and repository boundary are restored. Maintenance cannot run before this
            // latch opens, and must not make local account content wait for SQLite or WorkManager.
            recoverStartupSchedules(work)
            startSynchronization(
                showLoading = work.showLoading,
                pollWhenEmpty = true,
                expectedGeneration = work.generation,
            )
        }
    }

    private fun recoverStartupSchedules(work: AccountStartupWork) {
        val namespace = work.namespace ?: return
        scope.launch {
            repeat(STARTUP_RECOVERY_MAX_ATTEMPTS) { attempt ->
                try {
                    synchronized(accountTransitionLock) {
                        val stillActive = synchronized(lifecycleLock) {
                            accountEpoch == work.epoch && activePersonalizationNamespace == namespace &&
                                tokens != null && activeAccount != null
                        }
                        // A delayed startup/retry must never arm work for an owner who signed out
                        // or was replaced. Keep the check and recovery in the transition lock.
                        if (!isActive || !stillActive) return@launch
                        repository.recoverAccountPersonalizationSchedules(namespace)
                    }
                    return@launch
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    if (attempt == STARTUP_RECOVERY_MAX_ATTEMPTS - 1) {
                        // The durable outbox is retained for the next account refresh/startup.
                        // Scheduler availability does not invalidate restored credentials/history.
                        Log.w("AccountSession", "Deferred schedule recovery failed: ${error.javaClass.simpleName}")
                        return@launch
                    }
                }
                delay(STARTUP_RECOVERY_RETRY_MILLIS * (1L shl attempt))
            }
        }
    }

    /** Synchronous startup decision used before MainActivity creates its Compose hierarchy. */
    fun shouldPrompt(nowEpochSeconds: Long = epochSeconds()): Boolean {
        initialize()
        return AccountPromptPolicy.shouldPrompt(
            enabled = enabled,
            secureStorageAvailable = secureStorageAvailable,
            nowEpochSeconds = nowEpochSeconds,
            remindAfterEpochSeconds = remindAfterEpochSeconds,
            state = _state.value,
        )
    }

    /**
     * Discards only account records that Android Keystore can no longer decrypt.
     *
     * Provider credentials, catalog data, preferences, recordings, and viewing history live in
     * separate stores and are deliberately untouched. The opaque account-data affinity remains
     * selected; the next account setup creates a fresh credential key and verifies server identity.
     */
    fun resetUnavailableAccountStorage() {
        initialize()
        synchronized(accountTransitionLock) {
            val durableNamespace = repository.durablePersonalizationNamespace()
                .takeIf(String::isAccountPersonalizationNamespace)
            val retainedEpoch = synchronized(lifecycleLock) {
                (accountEpoch + 1L).coerceAtLeast(1L)
            }
            synchronized(lifecycleLock) {
                check(accountStorageResetEligible) { "Account storage reset is not available" }
                generation += 1L
                deviceJob?.cancel()
                syncJob?.cancel()
                providerPollingJob?.cancel()
                deviceJob = null
                syncJob = null
                providerPollingJob = null
                tokens = null
                activeAccount = null
                activeViewer = ViewerProfile.MAIN
                activePersonalizationNamespace = durableNamespace
                accountEpoch = retainedEpoch
                retryAction = RetryAction.NONE
            }
            store.resetAccountState()
            if (durableNamespace != null) {
                repository.activateAccountPersonalization(
                    namespace = durableNamespace,
                    epoch = retainedEpoch,
                    seedFromLegacyIfNew = false,
                    recoverSchedules = false,
                )
                repository.suspendAccountPersonalization(durableNamespace)
            } else {
                repository.restoreLegacyPersonalization()
            }
            synchronized(lifecycleLock) {
                secureStorageAvailable = true
                accountStorageResetEligible = false
                remindAfterEpochSeconds = 0L
            }
        }
        publishViewerState()
        _state.value = AccountState.Welcome
    }

    /** Starts RFC 8628 device authorization without blocking the main thread. */
    fun startTvSignIn() {
        initialize()
        requireSecureStorage()
        clearReminderForSignIn()
        val operationGeneration = beginOperation(RetryAction.TV_SIGN_IN, clearProviderPolling = true)
        _state.value = AccountState.Loading
        val job = scope.launch(start = CoroutineStart.LAZY) {
            var stage = TvSignInStage.REQUESTING_CODE
            try {
                val authorization = auth.requestDeviceAuthorization()
                if (!isCurrent(operationGeneration)) return@launch
                stage = TvSignInStage.POLLING_FOR_APPROVAL
                var policy = DevicePollingPolicy.start(
                    serverIntervalSeconds = authorization.intervalSeconds,
                    expiresAtEpochSeconds = authorization.expiresAtEpochSeconds,
                    nowElapsedMillis = SystemClock.elapsedRealtime(),
                )
                publishDeviceCode(operationGeneration, authorization, "Waiting for approval")

                while (isActive && isCurrent(operationGeneration)) {
                    if (!awaitPollDeadline(operationGeneration, authorization, policy)) break
                    if (policy.isExpired(epochSeconds())) {
                        publishError(
                            generation = operationGeneration,
                            title = "Sign-in code expired",
                            message = "Get a new code and try again.",
                            retryable = true,
                            retry = RetryAction.TV_SIGN_IN,
                        )
                        break
                    }
                    when (val result = auth.poll(authorization.deviceCode)) {
                        is TokenPollResult.Authorized -> {
                            stage = TvSignInStage.SYNCHRONIZING_ACCOUNT
                            acceptTokensAndSynchronize(operationGeneration, result.tokens)
                            break
                        }
                        TokenPollResult.Pending -> {
                            policy = policy.afterPending(SystemClock.elapsedRealtime())
                            publishDeviceCode(operationGeneration, authorization, "Waiting for approval")
                        }
                        TokenPollResult.SlowDown -> {
                            policy = policy.afterSlowDown(SystemClock.elapsedRealtime())
                            publishDeviceCode(operationGeneration, authorization, "Still waiting for approval")
                        }
                        TokenPollResult.Denied -> {
                            publishError(
                                operationGeneration,
                                "Sign-in was declined",
                                "Start again when you are ready.",
                                retryable = true,
                                retry = RetryAction.TV_SIGN_IN,
                            )
                            break
                        }
                        TokenPollResult.Expired -> {
                            publishError(
                                operationGeneration,
                                "Sign-in code expired",
                                "Get a new code and try again.",
                                retryable = true,
                                retry = RetryAction.TV_SIGN_IN,
                            )
                            break
                        }
                        is TokenPollResult.Failed -> {
                            if (result.retryable) {
                                policy = policy.afterRetryableFailure(SystemClock.elapsedRealtime())
                                publishDeviceCode(
                                    operationGeneration,
                                    authorization,
                                    "Connection interrupted; retrying",
                                )
                            } else {
                                publishError(
                                    operationGeneration,
                                    "Sign-in could not be completed",
                                    result.message,
                                    retryable = false,
                                    retry = RetryAction.TV_SIGN_IN,
                                )
                                break
                            }
                        }
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                publishException(
                    operationGeneration,
                    title = stage.failureTitle,
                    error = error,
                    retry = if (stage == TvSignInStage.SYNCHRONIZING_ACCOUNT) {
                        retryForSyncFailure()
                    } else {
                        RetryAction.TV_SIGN_IN
                    },
                )
            }
        }
        installDeviceJob(operationGeneration, job)
    }

    /** Creates and persists a PKCE/state/nonce request before handing its HTTPS URL to a browser. */
    fun beginMobileSignIn(): String {
        initialize()
        requireSecureStorage()
        clearReminderForSignIn()
        beginOperation(RetryAction.MOBILE_SIGN_IN, clearProviderPolling = true)
        return try {
            val pending = auth.beginMobileAuthorization()
            store.put(MOBILE_AUTHORIZATION_RECORD, pending.toJson().toString())
            _state.value = AccountState.Welcome
            pending.authorizationUri
        } catch (error: Exception) {
            publishException(
                currentGeneration(),
                title = "Could not start sign-in",
                error = error,
                retry = RetryAction.MOBILE_SIGN_IN,
            )
            throw safePublicException(error)
        }
    }

    /** Validates the exact redirect, state, PKCE exchange, JWT signature, audience, and nonce. */
    fun completeMobileSignIn(callback: Uri) {
        initialize()
        requireSecureStorage()
        if (tokens == null && epochSeconds() < remindAfterEpochSeconds) {
            throw AuthException("This sign-in request was cancelled.", retryable = true)
        }
        val pending = store.get(MOBILE_AUTHORIZATION_RECORD)
            ?.let { MobileAuthorization.fromJson(JSONObject(it)) }
            ?: throw AuthException(
                "Start sign-in again before opening this callback.",
                retryable = true,
            )
        // Validate the exported Intent target and state before it is allowed to cancel device
        // polling, account refresh, or any other current session operation.
        auth.validateMobileCallback(callback.toString(), pending)
        val operationGeneration = beginOperation(
            RetryAction.MOBILE_SIGN_IN,
            clearProviderPolling = true,
        )
        _state.value = AccountState.Loading
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                val newTokens = auth.completeMobileAuthorization(callback.toString(), pending)
                if (!isCurrent(operationGeneration)) return@launch
                // A mismatched or malicious callback never reaches this point and therefore cannot
                // invalidate the legitimate pending authorization.
                synchronized(accountTransitionLock) {
                    synchronized(lifecycleLock) {
                        if (generation != operationGeneration) return@synchronized
                        stageAccountTokenTransition(
                            store = store,
                            activeSubject = activeAccount?.subject,
                            durableSubject = store.get(ACCOUNT_RECORD)
                                ?.let(StoredAccount::fromJson)
                                ?.subject,
                            interruptedSubject = readPendingSubject(),
                        )
                        activeAccount = null
                        store.put(TOKENS_RECORD, newTokens.toJson().toString())
                        store.remove(MOBILE_AUTHORIZATION_RECORD)
                        tokens = newTokens
                    }
                }
                if (!isCurrent(operationGeneration)) return@launch
                synchronize(operationGeneration, pollWhenEmpty = true)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                publishException(
                    operationGeneration,
                    title = "Sign-in could not be completed",
                    error = error,
                    retry = RetryAction.MOBILE_SIGN_IN,
                )
            }
        }
        installSyncJob(operationGeneration, job)
    }

    fun refreshProviderSetup() {
        initialize()
        if (tokens == null) {
            chooseSignInRetry()
            return
        }
        startSynchronization(showLoading = true, pollWhenEmpty = true)
    }

    /**
     * Uploads exactly the provider revision the user previewed. Merely signing in, opening this
     * screen, or refreshing account state never sends local credentials to the account service.
     */
    fun confirmProviderAdoption(preview: ProviderAdoptionPreview) {
        initialize()
        requireSecureStorage()
        val operationGeneration = beginOperation(RetryAction.ADOPTION, clearProviderPolling = true)
        synchronized(lifecycleLock) { retryAdoption = preview }
        _state.value = AccountState.Loading
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                val pendingKey = operationMutex.withLock {
                    if (!isCurrent(operationGeneration)) return@withLock null
                    val account = activeAccount ?: throw AuthException(
                        "Sign in before saving a provider to your account.",
                        retryable = true,
                    )
                    if (synchronized(lifecycleLock) { activePersonalizationNamespace } == null) {
                        throw AuthException("Sign in before saving a provider to your account.", true)
                    }
                    // Providers are shared by every household viewer, so adoption is account-wide.
                    val namespace = ownerNamespaceOf(account.subject)
                    val managed = registry.managedLocalIds(account.subject)
                    if (preview.localProviderId in managed) {
                        throw ProviderAdoptionRevisionException("This provider is already account-managed.")
                    }
                    val configuration = repository.providerConfigurationForAdoption(preview.localProviderId)
                        ?: throw ProviderAdoptionRevisionException("This provider is no longer available.")
                    val prepared = prepareProviderAdoption(namespace, configuration)
                        ?: throw ProviderAdoptionRevisionException(
                            "This provider is disabled or does not have a valid server host.",
                        )
                    if (prepared.preview != preview) {
                        throw ProviderAdoptionRevisionException(
                            "This provider changed after the preview. Review it again before saving.",
                        )
                    }
                    val recordKey = adoptionRecordKey(namespace, preview.localProviderId)
                    val currentTokens = tokens ?: throw AuthException(
                        "Sign in before saving a provider to your account.",
                        retryable = true,
                    )
                    var validTokens = refreshIfNeeded(currentTokens, false, operationGeneration)
                    validTokens = compensateQuarantinedAdoptions(
                        account = account,
                        namespace = namespace,
                        localProviderId = preview.localProviderId,
                        initialTokens = validTokens,
                        operationGeneration = operationGeneration,
                    )
                    val pending = readOrCreatePendingAdoption(recordKey, prepared)
                    addPendingAdoptionIndex(namespace, preview.localProviderId)
                    val creation = try {
                        accountApi.createProvider(
                            validTokens.accessToken,
                            prepared.write,
                            pending.idempotencyKey,
                        )
                    } catch (_: AccountUnauthorized) {
                        validTokens = refreshIfNeeded(validTokens, true, operationGeneration)
                        try {
                            accountApi.createProvider(
                                validTokens.accessToken,
                                prepared.write,
                                pending.idempotencyKey,
                            )
                        } catch (_: AccountUnauthorized) {
                            throw AccountApiException("Account verification is temporarily unavailable. Try again shortly.", retryable = true)
                        }
                    }
                    val remote = creation.provider
                    store.put(
                        recordKey,
                        pending.withRemote(remote, creation.newlyCreated).toJson().toString(),
                    )
                    addAdoptionQuarantine(
                        namespace,
                        AdoptionQuarantineEntry(
                            localProviderId = preview.localProviderId,
                            remoteId = remote.id,
                            remoteRevision = remote.revision,
                            compensatable = creation.newlyCreated,
                        ),
                    )
                    val responseMatchesPending =
                        remote.adoptionRequestFingerprint() == pending.requestFingerprint &&
                            (pending.remoteId == null || pending.remoteId == remote.id) &&
                            (
                                pending.remoteRevision == null ||
                                    pending.remoteRevision == remote.revision
                                )
                    if (!responseMatchesPending) {
                        throw ProviderAdoptionRevisionException(
                            "The account provider changed after it was created. It remains quarantined and was not applied locally.",
                        )
                    }
                    val afterUpload = repository.providerAdoptionCandidates().firstOrNull { it.id == preview.localProviderId }
                    val stillConfirmed = afterUpload?.let {
                        previewProviderAdoption(namespace, it) == preview
                    } == true
                    if (!stillConfirmed) {
                        if (creation.newlyCreated) {
                            validTokens = compensateCreatedProvider(
                                validTokens,
                                remote,
                                operationGeneration,
                            )
                            removeAdoptionQuarantine(namespace, remote.id)
                            store.remove(recordKey)
                            removePendingAdoptionIndex(namespace, preview.localProviderId)
                        }
                        throw ProviderAdoptionRevisionException(
                            "The local provider changed while it was being saved. The account copy was quarantined; review it again before synchronizing.",
                        )
                    }
                    try {
                        registry.bindAdopted(
                            subject = account.subject,
                            remote = remote,
                            localId = preview.localProviderId,
                            expectedLocalRevision = preview.localConfigurationRevision,
                        )
                    } catch (binding: ManagedProviderBindingException) {
                        if (creation.newlyCreated) {
                            validTokens = compensateCreatedProvider(
                                validTokens,
                                remote,
                                operationGeneration,
                            )
                            removeAdoptionQuarantine(namespace, remote.id)
                            store.remove(recordKey)
                            removePendingAdoptionIndex(namespace, preview.localProviderId)
                        }
                        throw ProviderAdoptionRevisionException(
                            "The provider could not be bound to the selected local entry. Its account copy remains quarantined for safe review.",
                        ).also { it.addSuppressed(binding) }
                    }
                    removeAdoptionQuarantine(namespace, remote.id)
                    removePendingAdoptionIndex(namespace, preview.localProviderId)
                    recordKey
                } ?: return@launch
                synchronize(operationGeneration, pollWhenEmpty = false)
                store.remove(pendingKey)
                synchronized(lifecycleLock) {
                    if (generation == operationGeneration) retryAdoption = null
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                publishException(
                    operationGeneration,
                    title = "Provider was not saved to your account",
                    error = error,
                    retry = if (tokens == null) signInRetryAction() else RetryAction.ADOPTION,
                )
            }
        }
        installSyncJob(operationGeneration, job)
    }

    /** Claims and migrates legacy personalization only after the displayed dry-run is confirmed. */
    fun confirmPersonalizationMigration(preview: PersonalizationMigrationPreview) {
        initialize()
        requireSecureStorage()
        val operationGeneration = beginOperation(RetryAction.MIGRATION, clearProviderPolling = true)
        synchronized(lifecycleLock) { retryPersonalizationMigration = preview }
        _state.value = AccountState.Loading
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                operationMutex.withLock {
                    if (!isCurrent(operationGeneration)) return@withLock
                    val account = activeAccount ?: throw AuthException(
                        "Sign in before migrating this device's personalization.",
                        retryable = true,
                    )
                    val namespace = activePersonalizationNamespace
                        ?: throw AuthException(
                            "Sign in before migrating this device's personalization.",
                            retryable = true,
                        )
                    val expectedNamespace = accountPersonalizationNamespace(config.issuer, account.subject)
                    if (namespace != expectedNamespace) throw StaleAccountGenerationException()
                    val currentPreview = repository.previewFirstAccountPersonalization(namespace)
                        .toMigrationPreview(namespace)
                    if (currentPreview != preview) {
                        throw PersonalizationMigrationRevisionException(
                            "Local personalization changed after the preview. Review the updated counts before migrating.",
                        )
                    }
                    val owner = store.get(PERSONALIZATION_OWNER_RECORD)
                    if (owner != null && owner != namespace) {
                        throw PersonalizationMigrationRevisionException(
                            "This device's legacy personalization was already assigned to another account.",
                        )
                    }
                    if (owner == null) {
                        val checkpoint = PersonalizationMigrationCheckpoint(
                            accountNamespace = namespace,
                            migrationEventAt = System.currentTimeMillis(),
                        )
                        // These durable records precede every account-scoped copy and schedulable write.
                        store.put(PERSONALIZATION_OWNER_RECORD, namespace)
                        store.put(
                            personalizationMigrationRecordKey(namespace),
                            checkpoint.toJson().toString(),
                        )
                    }
                    migrateFirstAccountPersonalization(namespace, operationGeneration)
                    synchronized(lifecycleLock) {
                        if (generation == operationGeneration) retryPersonalizationMigration = null
                    }
                }
                if (isCurrent(operationGeneration)) {
                    synchronize(operationGeneration, pollWhenEmpty = false)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                publishException(
                    operationGeneration,
                    title = "Personalization was not migrated",
                    error = error,
                    retry = RetryAction.MIGRATION,
                )
            }
        }
        installSyncJob(operationGeneration, job)
    }

    /**
     * Defers only the account prompt. When no account exists it also cancels an unfinished login;
     * no pre-account provider, preference, database history, or provider-vault record is changed.
     */
    fun continueLocally() {
        initialize()
        val reminder = epochSeconds() + reminderDays.toLong() * SECONDS_PER_DAY
        var cancelledInitialSignIn = false
        var cancelledTokens: TokenBundle? = null
        var cancellationGeneration = 0L
        synchronized(lifecycleLock) {
            val signInOperation = retryAction == RetryAction.TV_SIGN_IN ||
                retryAction == RetryAction.MOBILE_SIGN_IN
            cancelledInitialSignIn = AccountPromptPolicy.shouldCancelInitialSignIn(
                hasActiveAccount = activeAccount != null,
                hasTokens = tokens != null,
                signInOperationActive = signInOperation,
            )
            if (cancelledInitialSignIn) {
                generation += 1
                cancellationGeneration = generation
                deviceJob?.cancel()
                syncJob?.cancel()
                providerPollingJob?.cancel()
                deviceJob = null
                syncJob = null
                providerPollingJob = null
                cancelledTokens = tokens
                // Token acceptance also uses lifecycleLock. Whichever side wins the race therefore
                // has a deterministic result: either acceptance sees the new generation and stops,
                // or this cancellation removes the just-persisted token before returning.
                store.remove(TOKENS_RECORD, MOBILE_AUTHORIZATION_RECORD)
                tokens = null
                retryAction = RetryAction.NONE
            }
            store.put(REMINDER_RECORD, reminder.toString())
            remindAfterEpochSeconds = reminder
        }
        if (cancelledInitialSignIn) {
            _state.value = AccountState.Welcome
            cleanupCancelledInitialSignIn(cancellationGeneration, cancelledTokens)
        }
    }

    /**
     * Waits for any non-cancellable provider reconciliation that crossed the cancellation edge,
     * then applies normal ownership-aware sign-out rules. A local/adopted provider is detached and
     * retained; only an unchanged provider created by that cancelled account flow is removed.
     */
    private fun cleanupCancelledInitialSignIn(
        operationGeneration: Long,
        cancelledTokens: TokenBundle?,
    ) {
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                operationMutex.withLock {
                    if (!isCurrent(operationGeneration)) return@withLock
                    val subjects = linkedSetOf<String>()
                    activeAccount?.subject?.let(subjects::add)
                    store.get(ACCOUNT_RECORD)
                        ?.let(StoredAccount::fromJson)
                        ?.subject
                        ?.let(subjects::add)
                    readPendingSubject()?.let(subjects::add)
                    subjects += readPendingAccountCleanupSubjects(store)
                    withContext(NonCancellable) {
                        subjects.forEach { subject -> registry.signOut(subject) }
                    }
                    synchronized(lifecycleLock) {
                        if (generation != operationGeneration) return@synchronized
                        store.remove(
                            ACCOUNT_RECORD,
                            PENDING_SUBJECT_RECORD,
                            PENDING_ACCOUNT_CLEANUP_RECORD,
                        )
                        activeAccount = null
                    }
                }
                cancelledTokens?.let { scope.launch { auth.revoke(it) } }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // Keep any durable ownership record intact. A later sign-in or explicit sign-out
                // can then retry cleanup without guessing which local providers are user-owned.
            }
        }
        installSyncJob(operationGeneration, job)
    }

    /**
     * Explicit sign-out revokes tokens and removes only unchanged ACCOUNT_CREATED providers.
     * Existing/adopted providers are detached and retained with their IDs, history, and secrets.
     */
    fun signOut() {
        initialize()
        val oldTokens: TokenBundle?
        val operationGeneration: Long
        var namespaceToCancel: String? = null
        synchronized(accountTransitionLock) {
            synchronized(lifecycleLock) {
                generation += 1
                operationGeneration = generation
                deviceJob?.cancel()
                syncJob?.cancel()
                providerPollingJob?.cancel()
                deviceJob = null
                syncJob = null
                providerPollingJob = null
                oldTokens = tokens
                retryAction = RetryAction.NONE
                namespaceToCancel = activePersonalizationNamespace
                if (namespaceToCancel != null) {
                    activePersonalizationNamespace = null
                    accountEpoch += 1L
                }
                activeViewer = ViewerProfile.MAIN
            }
            namespaceToCancel?.let(repository::deactivateAccountPersonalization)
        }
        publishViewerState()
        _state.value = AccountState.Loading
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                operationMutex.withLock {
                    if (!isCurrent(operationGeneration)) return@withLock
                    val subjects = linkedSetOf<String>()
                    activeAccount?.subject?.let(subjects::add)
                    store.get(ACCOUNT_RECORD)
                        ?.let(StoredAccount::fromJson)
                        ?.subject
                        ?.let(subjects::add)
                    readPendingSubject()?.let(subjects::add)
                    subjects += readPendingAccountCleanupSubjects(store)
                    withContext(NonCancellable) {
                        subjects.forEach { subject -> registry.signOut(subject) }
                    }
                    synchronized(lifecycleLock) {
                        if (generation != operationGeneration) return@synchronized
                        store.remove(
                            TOKENS_RECORD,
                            ACCOUNT_RECORD,
                            MOBILE_AUTHORIZATION_RECORD,
                            REMINDER_RECORD,
                            PENDING_SUBJECT_RECORD,
                            PENDING_ACCOUNT_CLEANUP_RECORD,
                            VIEWER_SELECTION_RECORD,
                            VIEWER_LIST_RECORD,
                        )
                        tokens = null
                        activeAccount = null
                        remindAfterEpochSeconds = 0L
                    }
                    _viewers.value = ViewerProfilesState()
                }
                oldTokens?.let { scope.launch { auth.revoke(it) } }
                if (isCurrent(operationGeneration)) _state.value = AccountState.Welcome
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                // Retain the account mapping and tokens if safe provider cleanup could not finish.
                // A retry can then make a deterministic ownership decision rather than orphaning
                // an unknown partially managed provider.
                publishException(
                    operationGeneration,
                    title = "Could not sign out safely",
                    error = error,
                    retry = RetryAction.SIGN_OUT,
                )
            }
        }
        installSyncJob(operationGeneration, job)
    }

    /** Returns a browser URL only for a mobile-auth retry; other retries start asynchronously. */
    fun retry(): String? = when (synchronized(lifecycleLock) { retryAction }) {
        RetryAction.MOBILE_SIGN_IN -> beginMobileSignIn()
        RetryAction.TV_SIGN_IN -> null.also { startTvSignIn() }
        RetryAction.SYNC -> null.also { refreshProviderSetup() }
        RetryAction.SIGN_OUT -> null.also { signOut() }
        RetryAction.ADOPTION -> null.also {
            val preview = synchronized(lifecycleLock) { retryAdoption }
            if (preview != null) confirmProviderAdoption(preview) else refreshProviderSetup()
        }
        RetryAction.MIGRATION -> null.also {
            val preview = synchronized(lifecycleLock) { retryPersonalizationMigration }
            if (preview != null) confirmPersonalizationMigration(preview) else refreshProviderSetup()
        }
        RetryAction.NONE -> if (isTelevisionDevice()) {
            null.also { startTvSignIn() }
        } else {
            beginMobileSignIn()
        }
    }

    /** Throttled refresh invoked by MainActivity without delaying foreground rendering. */
    fun onAppForeground() {
        initialize()
        if (!secureStorageAvailable || tokens == null) return
        val now = SystemClock.elapsedRealtime()
        val shouldRefresh = synchronized(lifecycleLock) {
            if (now - lastForegroundSyncElapsedMillis < FOREGROUND_SYNC_INTERVAL_MILLIS) {
                false
            } else {
                lastForegroundSyncElapsedMillis = now
                syncJob?.isActive != true
            }
        }
        if (shouldRefresh) startSynchronization(showLoading = false, pollWhenEmpty = false)
    }

    /** Reloads the account-wide household viewer list. Safe to call from the main thread. */
    fun refreshViewers() {
        initialize()
        scope.launch { refreshViewersNow() }
    }

    /**
     * Switches this device to [profile]. Providers and their credentials stay shared; only the
     * personalization partition, its boundary epoch, caches and background work change.
     */
    fun selectViewer(profile: ViewerProfile) {
        initialize()
        scope.launch {
            runViewerOperation("switching viewers") {
                if (!switchViewer(profile)) throw StaleAccountGenerationException()
            }
        }
    }

    /** Creates a blank viewer; nothing from another viewer is copied or seeded. */
    fun createViewer(name: String, isKids: Boolean) {
        initialize()
        scope.launch {
            runViewerOperation("adding a viewer") {
                val normalized = normalizedViewerName(name) ?: throw ViewerNameException()
                val response = sendJson(viewerProfilesUrl(), "POST", viewerProfileCreateBody(normalized, isKids), null)
                    ?: throw AccountReauthenticationRequired()
                val created = parseViewerProfileBody(response.body)
                _viewers.update { state -> state.copy(profiles = (state.profiles.filterNot { it.id == created.id } + created)) }
                refreshViewersNow()
            }
        }
    }

    fun renameViewer(profile: ViewerProfile, name: String) {
        initialize()
        scope.launch {
            runViewerOperation("renaming a viewer") {
                val normalized = normalizedViewerName(name) ?: throw ViewerNameException()
                val response = sendJson(viewerProfilesUrl(profile.id), "PATCH", viewerProfileRenameBody(normalized), null)
                    ?: throw AccountReauthenticationRequired()
                val renamed = parseViewerProfileBody(response.body)
                if (renamed.id != profile.id) throw ViewerProfileResponseException()
                _viewers.update { state -> state.copy(profiles = state.profiles.map { if (it.id == renamed.id) renamed else it }) }
                // Same id keeps the same namespace; this only refreshes the displayed name.
                synchronized(lifecycleLock) { activeViewer.takeIf { it.id == renamed.id } }
                    ?.let { switchViewer(renamed, expectedViewerId = it.id) }
                refreshViewersNow()
            }
        }
    }

    /** Deletes a non-primary viewer. Deleting the selected viewer returns the device to Main. */
    fun deleteViewer(profile: ViewerProfile) {
        initialize()
        scope.launch {
            runViewerOperation("removing a viewer") {
                if (profile.isDefault) throw AccountCatalogHttpException(statusCode = 403, retryable = false)
                sendJson(viewerProfilesUrl(profile.id), "DELETE", "", null) ?: throw AccountReauthenticationRequired()
                _viewers.update { state -> state.copy(profiles = state.profiles.filterNot { it.id == profile.id }) }
                val removedActive = synchronized(lifecycleLock) { activeViewer.id == profile.id && !activeViewer.isDefault }
                if (removedActive) {
                    val primary = _viewers.value.profiles.firstOrNull(ViewerProfile::isDefault) ?: ViewerProfile.MAIN
                    switchViewer(primary, expectedViewerId = profile.id)
                }
                refreshViewersNow()
            }
        }
    }

    fun clearViewerMessage() {
        _viewers.update { it.copy(message = null) }
    }

    private suspend fun runViewerOperation(action: String, block: suspend () -> Unit) {
        _viewers.update { it.copy(busy = true, message = null) }
        try {
            block()
            _viewers.update { it.copy(busy = false) }
        } catch (cancelled: CancellationException) {
            _viewers.update { it.copy(busy = false) }
            throw cancelled
        } catch (error: Exception) {
            val message = if (error is ViewerNameException) {
                "Enter a name of up to $MAX_VIEWER_NAME_CHARS characters."
            } else {
                viewerProfileErrorMessage(error, action)
            }
            _viewers.update { it.copy(busy = false, message = message) }
        }
    }

    private suspend fun refreshViewersNow(): List<ViewerProfile>? = viewerOperationMutex.withLock {
        val available = synchronized(lifecycleLock) {
            activeAccount != null && tokens != null && activePersonalizationNamespace != null
        }
        if (!available) return@withLock null
        _viewers.update { it.copy(loading = true) }
        try {
            val response = get(viewerProfilesUrl())
            if (response == null) {
                _viewers.update { it.copy(loading = false) }
                return@withLock null
            }
            val profiles = parseViewerProfileList(response.body)
            _viewers.update { it.copy(loading = false, profiles = profiles, message = null) }
            synchronized(lifecycleLock) { activeAccount?.subject }?.let { subject ->
                runCatching { store.put(VIEWER_LIST_RECORD, storedViewerListJson(ownerNamespaceOf(subject), profiles)) }
            }
            reconcileActiveViewer(profiles)
            profiles
        } catch (cancelled: CancellationException) {
            _viewers.update { it.copy(loading = false) }
            throw cancelled
        } catch (error: Exception) {
            _viewers.update { it.copy(loading = false, message = viewerProfileErrorMessage(error, "loading viewers")) }
            null
        }
    }

    /** Keeps the selection consistent with the server list, including deletion elsewhere. */
    private fun reconcileActiveViewer(profiles: List<ViewerProfile>) {
        val current = synchronized(lifecycleLock) { activeViewer }
        val match = if (current.isDefault) {
            profiles.firstOrNull(ViewerProfile::isDefault)
        } else {
            profiles.firstOrNull { it.id == current.id && !it.isDefault }
        }
        when {
            match == null && !current.isDefault -> {
                val primary = profiles.firstOrNull(ViewerProfile::isDefault) ?: ViewerProfile.MAIN
                switchViewer(
                    primary,
                    expectedViewerId = current.id,
                    message = "${current.name} is no longer on this account. Switched to ${primary.name}.",
                )
            }
            match != null && match != current -> switchViewer(match, expectedViewerId = current.id)
        }
    }

    /** A viewer-scoped request reported the selected viewer missing; return to the primary one. */
    private fun restoreMissingViewer(namespace: String) {
        val missing = synchronized(lifecycleLock) {
            activeViewer.takeIf { activePersonalizationNamespace == namespace && !it.isDefault }
        } ?: return
        _viewers.update { state -> state.copy(profiles = state.profiles.filterNot { it.id == missing.id }) }
        val primary = _viewers.value.profiles.firstOrNull(ViewerProfile::isDefault) ?: ViewerProfile.MAIN
        runCatching {
            switchViewer(
                primary,
                expectedViewerId = missing.id,
                message = "${missing.name} is no longer on this account. Switched to ${primary.name}.",
            )
        }.onFailure { Log.w("AccountSession", "Viewer restore failed: ${it.javaClass.simpleName}") }
    }

    /**
     * Moves the materialized personalization view to [target]. The transition reuses the account
     * overlay switch, so the boundary epoch advances, cached home/recommendation reads become
     * stale, the previous viewer's workers are cancelled with their outboxes retained, and every
     * in-flight catalog response captured for the previous viewer is discarded.
     */
    private fun switchViewer(
        target: ViewerProfile,
        expectedViewerId: String? = null,
        message: String? = null,
    ): Boolean {
        var resync = false
        val applied = timedSynchronized(accountTransitionLock, "AccountSession.switchViewer") synchronized@ {
            val plan = synchronized(lifecycleLock) {
                val account = activeAccount ?: return@synchronized null
                val current = activePersonalizationNamespace ?: return@synchronized null
                if (expectedViewerId != null && activeViewer.id != expectedViewerId) return@synchronized null
                ViewerSwitchPlan(
                    subject = account.subject,
                    currentNamespace = current,
                    previousViewer = activeViewer,
                    ownerNamespace = ownerNamespaceOf(account.subject),
                    targetNamespace = viewerNamespaceOf(account.subject, target),
                )
            } ?: return@synchronized false
            repository.registerViewerNamespace(plan.targetNamespace, plan.ownerNamespace, target.isKids)
            val epoch = synchronized(lifecycleLock) {
                if (activeAccount?.subject != plan.subject || activePersonalizationNamespace != plan.currentNamespace) {
                    return@synchronized null
                }
                store.put(VIEWER_SELECTION_RECORD, StoredViewerSelection(plan.ownerNamespace, target).toJson())
                activeViewer = target
                if (plan.targetNamespace == plan.currentNamespace) return@synchronized 0L
                generation += 1L
                syncJob?.cancel()
                providerPollingJob?.cancel()
                syncJob = null
                providerPollingJob = null
                activePersonalizationNamespace = plan.targetNamespace
                accountEpoch += 1L
                resync = tokens != null
                accountEpoch
            } ?: return@synchronized false
            if (epoch == 0L) return@synchronized true
            try {
                repository.activateAccountPersonalization(
                    namespace = plan.targetNamespace,
                    epoch = epoch,
                    seedFromLegacyIfNew = false,
                    recoverSchedules = false,
                )
                if (resync) repository.recoverAccountPersonalizationSchedules(plan.targetNamespace)
                true
            } catch (failure: Exception) {
                // Return both sides to the overlay the repository still selects, failing closed.
                val restoreEpoch = synchronized(lifecycleLock) {
                    if (activePersonalizationNamespace != plan.targetNamespace) return@synchronized null
                    activePersonalizationNamespace = plan.currentNamespace
                    activeViewer = plan.previousViewer
                    accountEpoch += 1L
                    runCatching {
                        store.put(
                            VIEWER_SELECTION_RECORD,
                            StoredViewerSelection(plan.ownerNamespace, plan.previousViewer).toJson(),
                        )
                    }
                    accountEpoch
                }
                restoreEpoch?.let { restored ->
                    runCatching {
                        repository.activateAccountPersonalization(plan.currentNamespace, restored, false, recoverSchedules = false)
                    }.exceptionOrNull()?.let(failure::addSuppressed)
                }
                resync = false
                throw failure
            }
        }
        publishViewerState(message)
        if (resync) startSynchronization(showLoading = false, pollWhenEmpty = false)
        return applied
    }

    private fun publishViewerState(message: String? = null) {
        val (available, viewer) = synchronized(lifecycleLock) {
            (activeAccount != null && activePersonalizationNamespace != null) to activeViewer
        }
        _viewers.update { current ->
            current.copy(
                available = available,
                active = viewer,
                profiles = if (available) current.profiles else emptyList(),
                message = message ?: current.message.takeIf { available },
            )
        }
    }

    private fun ownerNamespaceOf(subject: String): String = accountPersonalizationNamespace(config.issuer, subject)

    private fun viewerNamespaceOf(subject: String, viewer: ViewerProfile): String =
        accountViewerNamespace(config.issuer, subject, viewer.id)

    /** The last household list seen for [subject]; empty when unknown or written for another account. */
    private fun storedViewerListFor(subject: String): List<ViewerProfile> =
        runCatching { store.get(VIEWER_LIST_RECORD) }.getOrNull()
            ?.let { parseStoredViewerList(it, ownerNamespaceOf(subject)) }
            .orEmpty()

    /** The persisted viewer for [subject]; a missing, unreadable or foreign record selects Main. */
    private fun storedViewerFor(subject: String): ViewerProfile {
        val owner = ownerNamespaceOf(subject)
        return runCatching { store.get(VIEWER_SELECTION_RECORD) }.getOrNull()
            ?.let(StoredViewerSelection::fromJson)
            ?.takeIf { it.ownerNamespace == owner }
            ?.profile
            ?: ViewerProfile.MAIN
    }

    private fun viewerProfilesUrl(id: String? = null): String {
        val base = config.catalogBaseUrl.trimEnd('/') + "/v1/me/profiles"
        return if (id == null) base else "$base/${id.also { require(it.isValidViewerProfileId()) }}"
    }

    override fun isTrustedCatalogBase(catalogBaseUrl: String): Boolean = config.acceptsCatalogBase(catalogBaseUrl)

    override fun activeNamespace(catalogBaseUrl: String): String? {
        initialize()
        if (initializationComplete.count != 0L) return null
        if (!config.acceptsCatalogBase(catalogBaseUrl)) return null
        return synchronized(lifecycleLock) {
            activePersonalizationNamespace.takeIf {
                it != null && tokens != null && activeAccount != null
            }
        }
    }

    override fun activeOwnerNamespace(catalogBaseUrl: String): String? {
        initialize()
        if (initializationComplete.count != 0L) return null
        if (!config.acceptsCatalogBase(catalogBaseUrl)) return null
        val subject = synchronized(lifecycleLock) {
            activeAccount?.subject?.takeIf { activePersonalizationNamespace != null && tokens != null }
        } ?: return null
        return ownerNamespaceOf(subject)
    }

    override fun isActive(namespace: String): Boolean {
        if (initializationComplete.count != 0L) return false
        return synchronized(lifecycleLock) {
            if (namespace == LEGACY_PERSONALIZATION_NAMESPACE) {
                activePersonalizationNamespace == null
            } else {
                namespace == activePersonalizationNamespace && tokens != null && activeAccount != null
            }
        }
    }

    override suspend fun get(
        url: String,
        expectedNamespace: String?,
        headers: Map<String, String>,
    ): AccountCatalogResponse? = authorizedCatalogRequest(
        url = url,
        expectedNamespace = expectedNamespace,
        execute = { token, viewer ->
            catalogHttp.getCancellable(url, bearer = token, headers = headers.withoutViewerSelector() + viewer)
        },
    )

    override suspend fun sendJson(
        url: String,
        method: String,
        body: String,
        expectedNamespace: String?,
    ): AccountCatalogResponse? = authorizedCatalogRequest(
        url = url,
        expectedNamespace = expectedNamespace,
        execute = { token, viewer -> catalogHttp.sendJsonCancellable(url, method, body, token, viewer) },
    )

    override suspend fun sendJsonWithHeaders(
        url: String,
        method: String,
        body: String,
        expectedNamespace: String?,
        headers: Map<String, String>,
    ): AccountCatalogResponse? = authorizedCatalogRequest(
        url = url,
        expectedNamespace = expectedNamespace,
        execute = { token, viewer ->
            catalogHttp.sendJsonCancellable(url, method, body, token, headers.withoutViewerSelector() + viewer)
        },
    )

    /**
     * Performs one no-redirect first-party request and exactly one forced refresh/retry on 401.
     * The catalog never receives a token for an arbitrary provider host, even transiently.
     */
    private suspend fun authorizedCatalogRequest(
        url: String,
        expectedNamespace: String?,
        execute: suspend (token: String, viewer: Map<String, String>) -> HttpResult,
    ): AccountCatalogResponse? = withContext(Dispatchers.IO) {
        if (!config.acceptsCatalogApiTarget(url)) return@withContext null
        val snapshot = catalogAccessSnapshot(expectedNamespace) ?: return@withContext null
        // The viewer selector is captured with the namespace, so a request started for one viewer
        // keeps that viewer even if the household switches before it is sent or retried. Absent
        // means the primary viewer, which keeps older servers and existing data compatible.
        val viewerHeaders = snapshot.viewerId
            ?.takeIf { config.isViewerScopedCatalogTarget(url) }
            ?.let { mapOf(VIEWER_PROFILE_HEADER to it) }
            .orEmpty()
        val response = requestWithAccountTokenRefresh(
            token = { force, rejected -> catalogToken(snapshot, force, rejected).accessToken },
            execute = { token -> execute(token, viewerHeaders) },
        )
        if (response.status == 404 && viewerHeaders.isNotEmpty() &&
            response.body.accountCatalogErrorCode() == PROFILE_NOT_FOUND_ERROR
        ) {
            // The selected viewer was deleted elsewhere. Never publish this response; restore the
            // primary viewer instead and let callers discard their stale work.
            scope.launch { restoreMissingViewer(snapshot.namespace) }
            throw StaleAccountGenerationException()
        }
        if (response.status !in 200..299 && response.status != 304) {
            throw AccountCatalogHttpException(
                statusCode = response.status,
                retryable = response.status in setOf(401, 408, 425, 429) || response.status in 500..599,
                errorCode = response.body.accountCatalogErrorCode(),
                retryAfterSeconds = response.headers.safeHeader("retry-after")?.toLongOrNull(),
                requestId = response.headers.safeHeader("x-request-id"),
            )
        }
        if (!catalogSnapshotIsCurrent(snapshot)) throw StaleAccountGenerationException()
        AccountCatalogResponse(
            namespace = snapshot.namespace,
            body = response.body,
            statusCode = response.status,
            headers = response.headers,
        )
    }

    private fun catalogAccessSnapshot(expectedNamespace: String?): CatalogAccessSnapshot? =
        synchronized(lifecycleLock) {
            val namespace = activePersonalizationNamespace ?: return@synchronized null
            val account = activeAccount ?: return@synchronized null
            val bundle = tokens ?: return@synchronized null
            if (expectedNamespace != null && namespace != expectedNamespace) {
                throw StaleAccountGenerationException()
            }
            CatalogAccessSnapshot(
                namespace = namespace,
                subject = account.subject,
                epoch = accountEpoch,
                tokens = bundle,
                viewerId = activeViewer.takeUnless(ViewerProfile::isDefault)?.id,
            )
        }

    private suspend fun catalogToken(
        snapshot: CatalogAccessSnapshot,
        force: Boolean,
        rejectedToken: String?,
    ): TokenBundle = tokenRefreshMutex.withLock {
        val current = synchronized(lifecycleLock) {
            if (!catalogSnapshotIsCurrentLocked(snapshot)) throw StaleAccountGenerationException()
            checkNotNull(tokens)
        }
        val alreadyRotated = rejectedToken != null && current.accessToken != rejectedToken
        if ((!force && !current.accessNeedsRefresh()) || alreadyRotated) return@withLock current
        val refreshed = try {
            auth.refresh(current)
        } catch (error: AuthException) {
            if (error.requiresReauthentication) expireCatalogAuthentication(snapshot, current)
            throw error
        }
        synchronized(lifecycleLock) {
            if (!catalogSnapshotIsCurrentLocked(snapshot) || tokens != current) {
                throw StaleAccountGenerationException()
            }
            store.put(TOKENS_RECORD, refreshed.toJson().toString())
            tokens = refreshed
        }
        refreshed
    }

    private fun expireCatalogAuthentication(
        snapshot: CatalogAccessSnapshot,
        bundle: TokenBundle,
    ) {
        var namespaceToSuspend: String? = null
        var expiryGeneration: Long? = null
        synchronized(accountTransitionLock) {
            synchronized(lifecycleLock) {
                if (!catalogSnapshotIsCurrentLocked(snapshot) || tokens != bundle) return
                store.remove(TOKENS_RECORD)
                tokens = null
                namespaceToSuspend = activePersonalizationNamespace
                generation += 1L
                expiryGeneration = generation
                deviceJob?.cancel()
                syncJob?.cancel()
                providerPollingJob?.cancel()
                deviceJob = null
                syncJob = null
                providerPollingJob = null
            }
            namespaceToSuspend?.let(repository::suspendAccountPersonalization)
        }
        val publishedGeneration = expiryGeneration ?: return
        synchronized(lifecycleLock) {
            if (generation != publishedGeneration || tokens != null) return@synchronized
            retryAction = signInRetryAction()
            _state.value = AccountState.Error(
                title = "Sign-in required",
                message = "Sign in again to synchronize your account.",
                retryable = true,
                requiresSignIn = true,
            )
        }
    }

    private fun catalogSnapshotIsCurrent(snapshot: CatalogAccessSnapshot): Boolean =
        synchronized(lifecycleLock) { catalogSnapshotIsCurrentLocked(snapshot) }

    private fun catalogSnapshotIsCurrentLocked(snapshot: CatalogAccessSnapshot): Boolean =
        accountEpoch == snapshot.epoch &&
            activePersonalizationNamespace == snapshot.namespace &&
            activeAccount?.subject == snapshot.subject &&
            tokens != null

    private fun startSynchronization(
        showLoading: Boolean,
        pollWhenEmpty: Boolean,
        expectedGeneration: Long? = null,
    ) {
        val operationGeneration = synchronized(lifecycleLock) {
            // A concurrent caller may act as soon as initialize publishes readiness. Its newer
            // sign-out/sign-in/refresh must win over this deferred initial refresh.
            if (expectedGeneration != null && generation != expectedGeneration) return
            generation += 1
            deviceJob?.cancel()
            syncJob?.cancel()
            providerPollingJob?.cancel()
            providerPollingJob = null
            generation.also { retryAction = RetryAction.SYNC }
        }
        if (showLoading) _state.value = AccountState.Loading
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                synchronize(operationGeneration, pollWhenEmpty)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                publishException(
                    operationGeneration,
                    title = "Account synchronization failed",
                    error = error,
                    retry = retryForSyncFailure(),
                )
            }
        }
        installSyncJob(operationGeneration, job)
    }

    private suspend fun acceptTokensAndSynchronize(
        operationGeneration: Long,
        newTokens: TokenBundle,
    ) {
        if (!isCurrent(operationGeneration)) return
        synchronized(accountTransitionLock) {
            synchronized(lifecycleLock) {
                if (generation != operationGeneration) return
                stageAccountTokenTransition(
                    store = store,
                    activeSubject = activeAccount?.subject,
                    durableSubject = store.get(ACCOUNT_RECORD)
                        ?.let(StoredAccount::fromJson)
                        ?.subject,
                    interruptedSubject = readPendingSubject(),
                )
                activeAccount = null
                store.put(TOKENS_RECORD, newTokens.toJson().toString())
                tokens = newTokens
            }
        }
        synchronize(operationGeneration, pollWhenEmpty = true)
    }

    private suspend fun synchronize(operationGeneration: Long, pollWhenEmpty: Boolean) {
        val providerCount = operationMutex.withLock {
            if (!isCurrent(operationGeneration)) return
            val currentTokens = tokens ?: throw AuthException(
                "Sign in again to synchronize your account.",
                retryable = true,
            )
            val validTokens = refreshIfNeeded(
                currentTokens,
                force = false,
                operationGeneration = operationGeneration,
            )
            if (!isCurrent(operationGeneration)) return
            val bootstrap = try {
                accountApi.bootstrap(validTokens.accessToken)
            } catch (_: AccountUnauthorized) {
                val refreshed = refreshIfNeeded(
                    validTokens,
                    force = true,
                    operationGeneration = operationGeneration,
                )
                try {
                    accountApi.bootstrap(refreshed.accessToken)
                } catch (_: AccountUnauthorized) {
                    throw AccountApiException("Account verification is temporarily unavailable. Try again shortly.", retryable = true)
                }
            }
            if (!isCurrent(operationGeneration)) return

            val previousAccount = activeAccount
            val previousNamespace = synchronized(lifecycleLock) { activePersonalizationNamespace }
            val interruptedSubject = readPendingSubject()
            val cleanupSubjects = readPendingAccountCleanupSubjects(store)
            val operationCleanupSubjects = linkedSetOf<String>().apply {
                addAll(cleanupSubjects)
                previousAccount?.subject?.let(::add)
                interruptedSubject?.let(::add)
                add(bootstrap.accountSubject)
            }
            // Persist the subject before the first provider write. If the process stops between
            // repository reconciliation and account-summary persistence, explicit sign-out can
            // still find and safely clean up only this subject's ACCOUNT_CREATED providers.
            appendPendingAccountCleanupSubjects(
                store,
                operationCleanupSubjects,
            )
            store.put(PENDING_SUBJECT_RECORD, bootstrap.accountSubject)
            val bootstrapNamespace = accountPersonalizationNamespace(
                config.issuer,
                bootstrap.accountSubject,
            )
            val providersForReconcile = providersExcludingQuarantinedAdoptions(
                accountSubject = bootstrap.accountSubject,
                namespace = bootstrapNamespace,
                providers = bootstrap.providers,
            )
            val (result, storedAccount, adoptionCandidates, managedProviderIds) =
                withContext(NonCancellable) {
                operationCleanupSubjects
                    .filter { it != bootstrap.accountSubject }
                    .forEach { subject -> registry.signOut(subject) }
                val reconcileResult = registry.reconcile(
                    bootstrap.accountSubject,
                    providersForReconcile,
                )
                val localProviderCount = registry.localProviderCount()
                val account = StoredAccount(
                    subject = bootstrap.accountSubject,
                    name = bootstrap.accountName,
                    setupUrl = bootstrap.providerSetupUrl,
                    managedProviderCount = reconcileResult.managedCount,
                    localProviderCount = localProviderCount,
                )
                // Providers are account-wide; personalization follows the selected household viewer.
                val namespace = accountPersonalizationNamespace(config.issuer, account.subject)
                val viewer = storedViewerFor(account.subject)
                val viewerNamespace = viewerNamespaceOf(account.subject, viewer)
                synchronized(accountTransitionLock) {
                    try {
                        repository.registerViewerNamespace(viewerNamespace, namespace, viewer.isKids)
                        val activationPlan = synchronized(lifecycleLock) {
                            if (generation != operationGeneration) {
                                throw CancellationException(
                                    "Stale account synchronization discarded",
                                )
                            }
                            // A same-subject reauthentication republishes network capability over
                            // the already selected durable account overlay; it is not a boundary
                            // change and must not detour through legacy personalization.
                            val alreadyPublished = activePersonalizationNamespace == viewerNamespace
                            AccountActivationPlan(
                                epoch = if (alreadyPublished) accountEpoch else accountEpoch + 1L,
                                alreadyPublished = alreadyPublished,
                            )
                        }
                        val published = synchronized(lifecycleLock) {
                            if (generation != operationGeneration) {
                                false
                            } else {
                                store.put(ACCOUNT_RECORD, account.toJson().toString())
                                activeAccount = account
                                activeViewer = viewer
                                activePersonalizationNamespace = viewerNamespace
                                accountEpoch = activationPlan.epoch.coerceAtLeast(1L)
                                retryAction = RetryAction.NONE
                                true
                            }
                        }
                        if (!published) {
                            if (!activationPlan.alreadyPublished) {
                                repository.deactivateAccountPersonalization(viewerNamespace)
                            }
                            throw CancellationException(
                                "Stale account synchronization discarded",
                            )
                        }
                        repository.activateAccountPersonalization(
                            namespace = viewerNamespace,
                            epoch = activationPlan.epoch.coerceAtLeast(1L),
                            seedFromLegacyIfNew = false,
                            recoverSchedules = false,
                        )
                        // Recovered workers call back through AccountCatalogAccess, so they are
                        // armed only after the exact namespace capability has been published.
                        repository.activateManagedProviderBackgroundWork(namespace)
                        repository.recoverAccountPersonalizationSchedules(viewerNamespace)
                        synchronized(lifecycleLock) {
                            if (generation != operationGeneration) throw CancellationException("Stale account synchronization discarded")
                            store.remove(PENDING_SUBJECT_RECORD)
                            removePendingAccountCleanupSubjects(store, operationCleanupSubjects)
                        }
                    } catch (cancelled: CancellationException) {
                        // Ownership reconciliation is safely durable, while the pending journal is
                        // intentionally retained for the winning operation to finish or clean up.
                        throw cancelled
                    } catch (activationFailure: Exception) {
                        val retainedBoundary = repository.personalizationBoundary.value
                            .takeIf { it.namespace.isAccountPersonalizationNamespace() }
                        synchronized(lifecycleLock) {
                            if (generation == operationGeneration) {
                                // Keep encrypted records for restart/retry, but revoke every
                                // in-memory bearer capability. A network/activation failure is not
                                // consent to move subsequent offline history into legacy state.
                                tokens = null
                                activePersonalizationNamespace = retainedBoundary?.namespace
                                accountEpoch = retainedBoundary?.epoch ?: accountEpoch
                                activeAccount = when (retainedBoundary?.namespace) {
                                    viewerNamespace -> account
                                    previousNamespace?.takeIf { previousAccount != null } -> previousAccount
                                    else -> null
                                }
                                if (retainedBoundary?.namespace == viewerNamespace) activeViewer = viewer
                                if (activeAccount == null) activeViewer = ViewerProfile.MAIN
                            }
                        }
                        retainedBoundary?.namespace?.let { retainedNamespace ->
                            runCatching {
                                repository.suspendAccountPersonalization(retainedNamespace)
                            }.exceptionOrNull()?.let(activationFailure::addSuppressed)
                        }
                        throw activationFailure
                    }
                }
                val managedIds = registry.managedLocalIds(account.subject)
                val candidates = buildList {
                    repository.providerAdoptionCandidates()
                        .filterNot { it.id in managedIds }
                        .forEach { profile ->
                            previewProviderAdoption(namespace, profile)?.let(::add)
                        }
                }.sortedWith(
                    compareBy<ProviderAdoptionPreview> { it.displayName.lowercase() }
                        .thenBy(ProviderAdoptionPreview::localProviderId),
                )
                AccountSynchronizationPreparation(
                    result = reconcileResult,
                    account = account,
                    adoptionCandidates = candidates,
                    managedProviderIds = managedIds,
                )
            }
            if (!isCurrent(operationGeneration)) return
            publishViewerState()
            val accountNamespace = accountPersonalizationNamespace(config.issuer, storedAccount.subject)
            val viewerNamespace = synchronized(lifecycleLock) { activePersonalizationNamespace } ?: return
            // Only the primary viewer inherits this device's pre-account history. Other household
            // viewers start blank and never receive copied history or recommendation seeds.
            val primaryViewer = viewerNamespace == accountNamespace
            if (primaryViewer) {
                migrateFirstAccountPersonalization(
                    accountNamespace = accountNamespace,
                    operationGeneration = operationGeneration,
                )
            }
            val migrationPreview = if (primaryViewer && store.get(PERSONALIZATION_OWNER_RECORD) == null) {
                repository.previewFirstAccountPersonalization(accountNamespace)
                    .toMigrationPreview(accountNamespace)
            } else {
                null
            }
            if (isCurrent(operationGeneration)) {
                repository.scheduleAccountPersonalizationRefresh(
                    viewerNamespace,
                    managedProviderIds,
                )
            }
            val synchronization = repository.accountSynchronizationStatus(viewerNamespace)
            if (isCurrent(operationGeneration)) {
                _state.value = storedAccount.toState(
                    adoptionCandidates,
                    migrationPreview,
                    synchronization,
                )
            }
            result.managedCount
        }
        if (pollWhenEmpty && providerCount == 0 && isCurrent(operationGeneration)) {
            startProviderPolling(operationGeneration)
        }
        // Best effort: also detects a selected viewer that was deleted on another device.
        if (isCurrent(operationGeneration)) refreshViewersNow()
    }

    private fun startProviderPolling(operationGeneration: Long) {
        synchronized(lifecycleLock) {
            providerPollingJob?.cancel()
            providerPollingJob = scope.launch {
                val deadline = SystemClock.elapsedRealtime() + PROVIDER_POLL_DURATION_MILLIS
                while (
                    isActive &&
                    isCurrent(operationGeneration) &&
                    SystemClock.elapsedRealtime() < deadline
                ) {
                    delay(PROVIDER_POLL_INTERVAL_MILLIS)
                    if (!isCurrent(operationGeneration) || tokens == null) break
                    try {
                        synchronize(operationGeneration, pollWhenEmpty = false)
                        if ((state.value as? AccountState.Ready)?.providerCount?.let { it > 0 } == true) {
                            break
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        if (tokens == null) {
                            publishException(
                                operationGeneration,
                                title = "Sign-in required",
                                error = error,
                                retry = signInRetryAction(),
                            )
                            break
                        }
                        // The visible NeedsProvider state remains usable while a bounded background
                        // retry absorbs transient portal/API interruptions.
                    }
                }
            }
        }
    }

    private suspend fun refreshIfNeeded(
        bundle: TokenBundle,
        force: Boolean,
        operationGeneration: Long,
    ): TokenBundle = tokenRefreshMutex.withLock {
        val current = synchronized(lifecycleLock) {
            if (generation != operationGeneration) {
                throw CancellationException("Stale account refresh discarded")
            }
            tokens ?: throw CancellationException("Account token disappeared during refresh")
        }
        if (current != bundle || (!force && !current.accessNeedsRefresh())) return@withLock current
        val refreshed = try {
            auth.refresh(current)
        } catch (error: AuthException) {
            if (error.requiresReauthentication) expireAuthentication(current, operationGeneration)
            throw error
        }
        synchronized(lifecycleLock) {
            if (generation != operationGeneration || tokens != current) {
                throw CancellationException("Stale account refresh discarded")
            }
            store.put(TOKENS_RECORD, refreshed.toJson().toString())
            tokens = refreshed
        }
        refreshed
    }

    /** Token expiry is not sign-out: existing managed/local providers stay usable and mapped. */
    private fun expireAuthentication(bundle: TokenBundle, operationGeneration: Long) {
        var namespaceToSuspend: String? = null
        var expiryGeneration: Long? = null
        synchronized(accountTransitionLock) {
            synchronized(lifecycleLock) {
                if (generation != operationGeneration || tokens != bundle) return
                store.remove(TOKENS_RECORD)
                tokens = null
                namespaceToSuspend = activePersonalizationNamespace
                generation += 1L
                expiryGeneration = generation
                deviceJob?.cancel()
                syncJob?.cancel()
                providerPollingJob?.cancel()
                deviceJob = null
                syncJob = null
                providerPollingJob = null
            }
            namespaceToSuspend?.let(repository::suspendAccountPersonalization)
        }
        val publishedGeneration = expiryGeneration ?: return
        synchronized(lifecycleLock) {
            if (generation != publishedGeneration || tokens != null) return@synchronized
            retryAction = signInRetryAction()
            _state.value = AccountState.Error(
                title = "Sign-in required",
                message = "Sign in again to synchronize your account.",
                retryable = true,
                requiresSignIn = true,
            )
        }
    }

    private fun readPendingSubject(): String? = store.get(PENDING_SUBJECT_RECORD)?.also { subject ->
        if (subject.isBlank() || subject.length > MAX_SUBJECT_CHARS || '\u0000' in subject) {
            throw AccountStorageException("Secure account state is unreadable")
        }
    }

    private suspend fun compensateCreatedProvider(
        initialTokens: TokenBundle,
        remote: RemoteProviderProfile,
        operationGeneration: Long,
    ): TokenBundle = compensateCreatedProvider(
        initialTokens = initialTokens,
        remoteId = remote.id,
        remoteRevision = remote.revision,
        operationGeneration = operationGeneration,
    )

    private suspend fun compensateCreatedProvider(
        initialTokens: TokenBundle,
        remoteId: String,
        remoteRevision: Long,
        operationGeneration: Long,
    ): TokenBundle {
        var validTokens = initialTokens
        try {
            accountApi.deleteCreatedProvider(
                validTokens.accessToken,
                remoteId,
                remoteRevision,
            )
        } catch (_: AccountUnauthorized) {
            validTokens = refreshIfNeeded(validTokens, true, operationGeneration)
            try {
                accountApi.deleteCreatedProvider(
                    validTokens.accessToken,
                    remoteId,
                    remoteRevision,
                )
            } catch (_: AccountUnauthorized) {
                throw AccountApiException("Account verification is temporarily unavailable. Try again shortly.", retryable = true)
            }
        }
        return validTokens
    }

    /** Clears a prior orphan before a newly reviewed revision is allowed to create another row. */
    private suspend fun compensateQuarantinedAdoptions(
        account: StoredAccount,
        namespace: String,
        localProviderId: Long,
        initialTokens: TokenBundle,
        operationGeneration: Long,
    ): TokenBundle {
        val quarantine = readAdoptionQuarantine(namespace)
        val targets = quarantine.entries.filter { it.localProviderId == localProviderId }
        if (targets.isEmpty()) return initialTokens
        val alreadyBound = registry.boundRemoteIds(account.subject)
        var validTokens = initialTokens
        var unresolved = false
        targets.forEach { entry ->
            if (entry.remoteId in alreadyBound) {
                removeAdoptionQuarantine(namespace, entry.remoteId)
            } else if (entry.compensatable) {
                validTokens = compensateCreatedProvider(
                    initialTokens = validTokens,
                    remoteId = entry.remoteId,
                    remoteRevision = entry.remoteRevision,
                    operationGeneration = operationGeneration,
                )
                removeAdoptionQuarantine(namespace, entry.remoteId)
            } else {
                // A 200 replay or fingerprint-only crash recovery can describe a provider edited
                // after its original creation. Never delete that row; replay the same key and try
                // to bind it, while bootstrap reconciliation continues to quarantine it.
                unresolved = true
            }
        }
        // Rotate only after every row proven to be this client's exact 201 revision was removed.
        if (!unresolved) store.remove(adoptionRecordKey(namespace, localProviderId))
        return validTokens
    }

    /**
     * Quarantined remote rows are omitted from bootstrap until exact-revision compensation or an
     * already-durable explicit binding resolves them. They can therefore never materialize as a
     * new ACCOUNT_CREATED local provider after a post-success race or process death.
     */
    private suspend fun providersExcludingQuarantinedAdoptions(
        accountSubject: String,
        namespace: String,
        providers: List<RemoteProviderProfile>,
    ): List<RemoteProviderProfile> {
        val responseBoundaryBlocked = recoverPendingAdoptionResponseBoundaries(
            accountSubject,
            namespace,
            providers,
        )
        val quarantine = readAdoptionQuarantine(namespace)
        val boundRemoteIds = registry.boundRemoteIds(accountSubject)
        val liveRemoteIds = providers.mapTo(hashSetOf(), RemoteProviderProfile::id)
        val unresolved = quarantine.entries.filter { entry ->
            when {
                entry.remoteId in boundRemoteIds -> {
                    store.remove(adoptionRecordKey(namespace, entry.localProviderId))
                    false
                }
                entry.remoteId !in liveRemoteIds -> {
                    store.remove(adoptionRecordKey(namespace, entry.localProviderId))
                    false
                }
                else -> true
            }
        }
        writeAdoptionQuarantine(namespace, unresolved)
        val blocked = unresolved.mapTo(responseBoundaryBlocked.toMutableSet(), AdoptionQuarantineEntry::remoteId)
        return providers.filterNot { it.id in blocked }
    }

    /**
     * Recovers the narrow crash between a committed POST and receipt/persistence of its response.
     * A unique fingerprint match is promoted into the exact-revision quarantine. Ambiguous exact
     * matches are conservatively hidden until replaying the UUIDv4 key identifies the created row.
     */
    private suspend fun recoverPendingAdoptionResponseBoundaries(
        accountSubject: String,
        namespace: String,
        providers: List<RemoteProviderProfile>,
    ): Set<String> {
        val index = readPendingAdoptionIndex(namespace)
        if (index.localProviderIds.isEmpty()) return emptySet()
        val boundRemoteIds = registry.boundRemoteIds(accountSubject)
        val providersById = providers.associateBy(RemoteProviderProfile::id)
        val retainedLocalIds = linkedSetOf<Long>()
        val blockedRemoteIds = linkedSetOf<String>()
        index.localProviderIds.sorted().forEach { localProviderId ->
            val recordKey = adoptionRecordKey(namespace, localProviderId)
            val pending = store.get(recordKey)?.let(PendingProviderAdoption::fromJson)
                ?: return@forEach
            val knownRemoteId = pending.remoteId
            if (knownRemoteId != null) {
                val remote = providersById[knownRemoteId]
                when {
                    knownRemoteId in boundRemoteIds -> store.remove(recordKey)
                    remote == null -> {
                        removeAdoptionQuarantine(namespace, knownRemoteId)
                        store.remove(recordKey)
                    }
                    else -> {
                        val recoveryFence = adoptionRecoveryFence(
                            pending.remoteRevision,
                            pending.remoteCompensatable,
                            remote.revision,
                        )
                        addAdoptionQuarantine(
                            namespace,
                            AdoptionQuarantineEntry(
                                localProviderId,
                                remote.id,
                                recoveryFence.remoteRevision,
                                recoveryFence.compensatable,
                            ),
                        )
                        retainedLocalIds += localProviderId
                        blockedRemoteIds += remote.id
                    }
                }
                return@forEach
            }

            val matches = pendingAdoptionRemoteCandidates(pending.requestFingerprint, providers)
                .filterNot { it.id in boundRemoteIds }
            when (matches.size) {
                0 -> {
                    // The POST may have committed and then been edited before this bootstrap.
                    // With no durable remote id there is no safe way to distinguish that row
                    // from another unbound account provider. Fail closed until an explicit retry
                    // replays the persisted idempotency key and identifies the exact row.
                    retainedLocalIds += localProviderId
                    providers.asSequence()
                        .map(RemoteProviderProfile::id)
                        .filterNot { it in boundRemoteIds }
                        .toCollection(blockedRemoteIds)
                }
                1 -> {
                    val remote = matches.single()
                    store.put(
                        recordKey,
                        pending.withRemote(remote, compensatable = false).toJson().toString(),
                    )
                    addAdoptionQuarantine(
                        namespace,
                        AdoptionQuarantineEntry(
                            localProviderId,
                            remote.id,
                            remote.revision,
                            compensatable = false,
                        ),
                    )
                    retainedLocalIds += localProviderId
                    blockedRemoteIds += remote.id
                }
                else -> {
                    retainedLocalIds += localProviderId
                    matches.mapTo(blockedRemoteIds, RemoteProviderProfile::id)
                }
            }
        }
        writePendingAdoptionIndex(namespace, retainedLocalIds)
        return blockedRemoteIds
    }

    private fun readPendingAdoptionIndex(namespace: String): AdoptionPendingIndex {
        val key = pendingAdoptionIndexRecordKey(namespace)
        return store.get(key)?.let(AdoptionPendingIndex::fromJson)
            ?.also { require(it.accountNamespace == namespace) }
            ?: AdoptionPendingIndex(namespace)
    }

    private fun addPendingAdoptionIndex(namespace: String, localProviderId: Long) {
        val current = readPendingAdoptionIndex(namespace)
        writePendingAdoptionIndex(namespace, current.localProviderIds + localProviderId)
    }

    private fun removePendingAdoptionIndex(namespace: String, localProviderId: Long) {
        val current = readPendingAdoptionIndex(namespace)
        writePendingAdoptionIndex(namespace, current.localProviderIds - localProviderId)
    }

    private fun writePendingAdoptionIndex(namespace: String, localProviderIds: Set<Long>) {
        val key = pendingAdoptionIndexRecordKey(namespace)
        if (localProviderIds.isEmpty()) {
            store.remove(key)
        } else {
            store.put(
                key,
                AdoptionPendingIndex(namespace, localProviderIds).toJson().toString(),
            )
        }
    }

    private fun pendingAdoptionIndexRecordKey(namespace: String): String {
        require(namespace.isAccountPersonalizationNamespace())
        return "api_${namespace.removePrefix("acct-")}"
    }

    private fun readAdoptionQuarantine(namespace: String): AdoptionQuarantine {
        val key = adoptionQuarantineRecordKey(namespace)
        return store.get(key)?.let(AdoptionQuarantine::fromJson)
            ?.also { require(it.accountNamespace == namespace) }
            ?: AdoptionQuarantine(namespace)
    }

    private fun addAdoptionQuarantine(namespace: String, entry: AdoptionQuarantineEntry) {
        val current = readAdoptionQuarantine(namespace)
        writeAdoptionQuarantine(
            namespace,
            current.entries.filterNot { it.remoteId == entry.remoteId } + entry,
        )
    }

    private fun removeAdoptionQuarantine(namespace: String, remoteId: String) {
        val current = readAdoptionQuarantine(namespace)
        writeAdoptionQuarantine(namespace, current.entries.filterNot { it.remoteId == remoteId })
    }

    private fun writeAdoptionQuarantine(
        namespace: String,
        entries: List<AdoptionQuarantineEntry>,
    ) {
        val key = adoptionQuarantineRecordKey(namespace)
        if (entries.isEmpty()) {
            store.remove(key)
        } else {
            store.put(key, AdoptionQuarantine(namespace, entries).toJson().toString())
        }
    }

    private fun adoptionQuarantineRecordKey(namespace: String): String {
        require(namespace.isAccountPersonalizationNamespace())
        return "aq_${namespace.removePrefix("acct-")}"
    }

    /** Resumes only a migration whose user-confirmed owner marker is already durable. */
    private suspend fun migrateFirstAccountPersonalization(
        accountNamespace: String,
        operationGeneration: Long,
    ) {
        if (!accountNamespace.isAccountPersonalizationNamespace()) {
            throw AccountStorageException("Secure personalization migration state is unreadable")
        }
        val owner = store.get(PERSONALIZATION_OWNER_RECORD)
        when {
            owner == null -> return
            !owner.isAccountPersonalizationNamespace() -> {
                throw AccountStorageException("Secure personalization migration state is unreadable")
            }
            owner != accountNamespace -> return
        }
        val recordKey = personalizationMigrationRecordKey(accountNamespace)
        val storedCheckpoint = store.get(recordKey)
        var checkpoint = storedCheckpoint
            ?.let(PersonalizationMigrationCheckpoint::fromJson)
            ?: PersonalizationMigrationCheckpoint(
                accountNamespace = accountNamespace,
                migrationEventAt = System.currentTimeMillis(),
            )
        if (checkpoint.accountNamespace != accountNamespace) {
            throw AccountStorageException("Secure personalization migration state is unreadable")
        }
        if (checkpoint.complete) return
        if (storedCheckpoint == null) {
            // Persist the favorite event timestamp before any network-schedulable outbox write.
            store.put(recordKey, checkpoint.toJson().toString())
        }

        repository.providersSnapshot()
            .sortedBy { it.id }
            .forEach { provider ->
                if (!isCurrent(operationGeneration)) {
                    throw CancellationException("Stale personalization migration discarded")
                }
                if (provider.id in checkpoint.completedProviderIds) return@forEach
                repository.migrateFirstAccountPersonalization(
                    provider.id,
                    accountNamespace,
                    checkpoint.migrationEventAt,
                )
                checkpoint = checkpoint.withCompletedProvider(provider.id)
                store.put(recordKey, checkpoint.toJson().toString())
            }
        if (!isCurrent(operationGeneration)) {
            throw CancellationException("Stale personalization migration discarded")
        }
        checkpoint = checkpoint.copy(complete = true)
        store.put(recordKey, checkpoint.toJson().toString())
    }

    private fun personalizationMigrationRecordKey(accountNamespace: String): String {
        require(accountNamespace.isAccountPersonalizationNamespace())
        return "pm_${accountNamespace.removePrefix("acct-")}"
    }

    private fun readOrCreatePendingAdoption(
        recordKey: String,
        prepared: PreparedProviderAdoption,
    ): PendingProviderAdoption {
        val existing = store.get(recordKey)?.let(PendingProviderAdoption::fromJson)
        if (existing != null) {
            if (
                existing.localConfigurationRevision != prepared.preview.localConfigurationRevision ||
                existing.confirmationToken != prepared.preview.confirmationToken ||
                existing.requestFingerprint != prepared.write.fingerprint()
            ) {
                throw ProviderAdoptionRevisionException(
                    "This provider changed after the previous confirmation. Review it again before saving.",
                )
            }
            return existing
        }
        return PendingProviderAdoption(
            localConfigurationRevision = prepared.preview.localConfigurationRevision,
            confirmationToken = prepared.preview.confirmationToken,
            requestFingerprint = prepared.write.fingerprint(),
            idempotencyKey = UUID.randomUUID().toString(),
        ).also { pending -> store.put(recordKey, pending.toJson().toString()) }
    }

    private fun adoptionRecordKey(namespace: String, localProviderId: Long): String {
        require(namespace.isAccountPersonalizationNamespace() && localProviderId > 0L)
        return adoptionCheckpointRecordKey(namespace, localProviderId)
    }

    private suspend fun awaitPollDeadline(
        operationGeneration: Long,
        authorization: DeviceAuthorization,
        policy: DevicePollingPolicy,
    ): Boolean {
        while (isCurrent(operationGeneration)) {
            val nowElapsed = SystemClock.elapsedRealtime()
            val waitMillis = policy.delayUntilPollMillis(nowElapsed)
            if (waitMillis <= 0L) return true
            if (policy.isExpired(epochSeconds())) return true
            publishDeviceCode(operationGeneration, authorization, "Waiting for approval")
            delay(waitMillis.coerceAtMost(COUNTDOWN_TICK_MILLIS))
        }
        return false
    }

    private fun publishDeviceCode(
        operationGeneration: Long,
        authorization: DeviceAuthorization,
        status: String,
    ) {
        if (!isCurrent(operationGeneration)) return
        _state.value = AccountState.DeviceCode(
            auth = authorization,
            secondsRemaining = (authorization.expiresAtEpochSeconds - epochSeconds()).coerceAtLeast(0),
            status = status,
        )
    }

    private fun publishException(
        generation: Long,
        title: String,
        error: Exception,
        retry: RetryAction,
    ) {
        val public = accountPublicError(error)
        publishError(generation, title, public.message, public.retryable, retry)
    }

    private fun publishError(
        generation: Long,
        title: String,
        message: String,
        retryable: Boolean,
        retry: RetryAction,
    ) {
        if (!isCurrent(generation)) return
        synchronized(lifecycleLock) { retryAction = retry }
        _state.value = AccountState.Error(title, message, retryable)
    }

    private fun safePublicException(error: Exception): IllegalStateException =
        IllegalStateException(accountPublicError(error).message)

    private fun requireSecureStorage() {
        if (!secureStorageAvailable) {
            throw AccountStorageException("Secure account state is unavailable")
        }
    }

    private fun clearReminderForSignIn() {
        if (remindAfterEpochSeconds == 0L) return
        store.remove(REMINDER_RECORD)
        remindAfterEpochSeconds = 0L
    }

    private fun chooseSignInRetry() {
        if (isTelevisionDevice()) startTvSignIn() else {
            publishError(
                currentGeneration(),
                "Sign-in required",
                "Sign in again to synchronize your account.",
                retryable = true,
                retry = RetryAction.MOBILE_SIGN_IN,
            )
        }
    }

    private fun retryForSyncFailure(): RetryAction =
        if (tokens == null) signInRetryAction() else RetryAction.SYNC

    private fun signInRetryAction(): RetryAction =
        if (isTelevisionDevice()) RetryAction.TV_SIGN_IN else RetryAction.MOBILE_SIGN_IN

    private fun installDeviceJob(operationGeneration: Long, job: Job) {
        synchronized(lifecycleLock) {
            if (generation != operationGeneration) {
                job.cancel()
                return
            }
            deviceJob = job
            job.invokeOnCompletion {
                synchronized(lifecycleLock) {
                    if (deviceJob === job) deviceJob = null
                }
            }
            job.start()
        }
    }

    private fun installSyncJob(operationGeneration: Long, job: Job) {
        synchronized(lifecycleLock) {
            if (generation != operationGeneration) {
                job.cancel()
                return
            }
            syncJob = job
            job.invokeOnCompletion {
                synchronized(lifecycleLock) {
                    if (syncJob === job) syncJob = null
                }
            }
            job.start()
        }
    }

    private fun beginOperation(retry: RetryAction, clearProviderPolling: Boolean): Long =
        synchronized(lifecycleLock) {
            generation += 1
            deviceJob?.cancel()
            syncJob?.cancel()
            if (clearProviderPolling) providerPollingJob?.cancel()
            deviceJob = null
            syncJob = null
            if (clearProviderPolling) providerPollingJob = null
            retryAction = retry
            generation
        }

    private fun currentGeneration(): Long = synchronized(lifecycleLock) { generation }

    private fun isCurrent(candidate: Long): Boolean = synchronized(lifecycleLock) {
        generation == candidate
    }

    private fun isTelevisionDevice(): Boolean {
        val mode = appContext.resources.configuration.uiMode and Configuration.UI_MODE_TYPE_MASK
        return mode == Configuration.UI_MODE_TYPE_TELEVISION ||
            appContext.packageManager.hasSystemFeature(PackageManager.FEATURE_LEANBACK)
    }

    private data class StoredAccount(
        val subject: String,
        val name: String?,
        val setupUrl: String,
        val managedProviderCount: Int,
        val localProviderCount: Int,
    ) {
        fun toState(
            adoptionCandidates: List<ProviderAdoptionPreview> = emptyList(),
            personalizationMigration: PersonalizationMigrationPreview? = null,
            synchronization: AccountSynchronizationStatus = AccountSynchronizationStatus(),
        ): AccountState = if (managedProviderCount > 0) {
            AccountState.Ready(
                name,
                managedProviderCount,
                adoptionCandidates,
                personalizationMigration,
                synchronization,
            )
        } else {
            AccountState.NeedsProvider(
                setupUrl,
                name,
                localProviderCount,
                adoptionCandidates,
                personalizationMigration,
                synchronization,
            )
        }

        fun toJson(): JSONObject = JSONObject()
            .put("schema", ACCOUNT_SCHEMA)
            .put("subject", subject)
            .putOpt("name", name)
            .put("setup_url", setupUrl)
            .put("managed_provider_count", managedProviderCount)
            .put("local_provider_count", localProviderCount)

        companion object {
            fun fromJson(raw: String): StoredAccount {
                try {
                    val json = JSONObject(raw)
                    require(json.strictInt("schema") == ACCOUNT_SCHEMA)
                    val subject = json.requiredString("subject", MAX_SUBJECT_CHARS)
                    val name = json.optionalString("name", MAX_ACCOUNT_NAME_CHARS)
                    val setupUrl = json.requiredString("setup_url", MAX_URL_CHARS)
                    require(isCredentialFreeHttpsUrl(setupUrl, allowQuery = true))
                    val managed = json.strictInt("managed_provider_count")
                    val local = json.strictInt("local_provider_count")
                    require(managed in 0..MAX_PROVIDER_COUNT && local in 0..MAX_PROVIDER_COUNT)
                    return StoredAccount(subject, name, setupUrl, managed, local)
                } catch (_: Exception) {
                    throw AccountStorageException("Secure account state is unreadable")
                }
            }
        }
    }

    private data class CatalogAccessSnapshot(
        val namespace: String,
        val subject: String,
        val epoch: Long,
        val tokens: TokenBundle,
        val viewerId: String? = null,
    )

    private data class ViewerSwitchPlan(
        val subject: String,
        val currentNamespace: String,
        val previousViewer: ViewerProfile,
        val ownerNamespace: String,
        val targetNamespace: String,
    )

    private class ViewerNameException : IllegalArgumentException("Viewer name is invalid")

    private data class AccountStartupWork(
        val generation: Long,
        val namespace: String?,
        val epoch: Long,
        val showLoading: Boolean,
    )

    private data class AccountActivationPlan(
        val epoch: Long,
        val alreadyPublished: Boolean,
    )

    private data class PendingProviderAdoption(
        val localConfigurationRevision: Long,
        val confirmationToken: String,
        val requestFingerprint: String,
        val idempotencyKey: String,
        val remoteId: String? = null,
        val remoteRevision: Long? = null,
        val remoteCompensatable: Boolean = false,
    ) {
        fun withRemote(
            remote: RemoteProviderProfile,
            compensatable: Boolean,
        ): PendingProviderAdoption = copy(
            remoteId = remote.id,
            remoteRevision = remote.revision,
            remoteCompensatable = compensatable,
        )

        fun toJson(): JSONObject = JSONObject()
            .put("schema", ADOPTION_SCHEMA)
            .put("local_revision", localConfigurationRevision)
            .put("confirmation_token", confirmationToken)
            .put("request_fingerprint", requestFingerprint)
            .put("idempotency_key", idempotencyKey)
            .putOpt("remote_id", remoteId)
            .putOpt("remote_revision", remoteRevision)
            .put("remote_compensatable", remoteCompensatable)

        companion object {
            fun fromJson(raw: String): PendingProviderAdoption = try {
                val json = JSONObject(raw)
                require(json.strictInt("schema") == ADOPTION_SCHEMA)
                val localRevision = json.requiredLong("local_revision")
                val confirmation = json.requiredString("confirmation_token", 128)
                val fingerprint = json.requiredString("request_fingerprint", 128)
                val idempotency = json.requiredString("idempotency_key", 128)
                val remoteId = json.optionalString("remote_id", 128)
                require(
                    localRevision > 0L &&
                        fingerprint.matches(Regex("[0-9a-f]{48}")) &&
                        isCanonicalUuidV4(idempotency) &&
                        (remoteId == null || isCanonicalUuidV4(remoteId)),
                )
                PendingProviderAdoption(
                    localConfigurationRevision = localRevision,
                    confirmationToken = confirmation,
                    requestFingerprint = fingerprint,
                    idempotencyKey = idempotency,
                    remoteId = remoteId,
                    remoteRevision = json.optLong("remote_revision").takeIf { it > 0L },
                    remoteCompensatable = json.optBoolean("remote_compensatable", false),
                )
            } catch (_: Exception) {
                throw AccountStorageException("Secure provider adoption state is unreadable")
            }
        }
    }

    private data class PersonalizationMigrationCheckpoint(
        val accountNamespace: String,
        val migrationEventAt: Long,
        val completedProviderIds: Set<Long> = emptySet(),
        val complete: Boolean = false,
    ) {
        fun withCompletedProvider(providerId: Long): PersonalizationMigrationCheckpoint {
            require(providerId > 0L)
            return copy(completedProviderIds = completedProviderIds + providerId)
        }

        fun toJson(): JSONObject = JSONObject()
            .put("schema", PERSONALIZATION_MIGRATION_SCHEMA)
            .put("account_namespace", accountNamespace)
            .put("migration_event_at", migrationEventAt)
            .put(
                "completed_provider_ids",
                JSONArray().also { ids -> completedProviderIds.sorted().forEach(ids::put) },
            )
            .put("complete", complete)

        companion object {
            fun fromJson(raw: String): PersonalizationMigrationCheckpoint = try {
                val json = JSONObject(raw)
                require(json.strictInt("schema") == PERSONALIZATION_MIGRATION_SCHEMA)
                val namespace = json.requiredString("account_namespace", 64)
                require(namespace.isAccountPersonalizationNamespace())
                val migrationEventAt = json.requiredLong("migration_event_at")
                require(migrationEventAt > 0L)
                val ids = json.getJSONArray("completed_provider_ids")
                require(ids.length() <= MAX_PROVIDER_COUNT)
                val completed = buildSet {
                    repeat(ids.length()) { index ->
                        val id = ids.getLong(index)
                        require(id > 0L)
                        add(id)
                    }
                }
                PersonalizationMigrationCheckpoint(
                    accountNamespace = namespace,
                    migrationEventAt = migrationEventAt,
                    completedProviderIds = completed,
                    complete = json.getBoolean("complete"),
                )
            } catch (_: Exception) {
                throw AccountStorageException("Secure personalization migration state is unreadable")
            }
        }
    }

    private data class AdoptionQuarantineEntry(
        val localProviderId: Long,
        val remoteId: String,
        val remoteRevision: Long,
        val compensatable: Boolean = false,
    ) {
        init {
            require(localProviderId > 0L && isCanonicalUuidV4(remoteId) && remoteRevision > 0L)
        }
    }

    private data class AdoptionPendingIndex(
        val accountNamespace: String,
        val localProviderIds: Set<Long> = emptySet(),
    ) {
        fun toJson(): JSONObject = JSONObject()
            .put("schema", ADOPTION_PENDING_INDEX_SCHEMA)
            .put("account_namespace", accountNamespace)
            .put(
                "local_provider_ids",
                JSONArray().also { array -> localProviderIds.sorted().forEach { array.put(it) } },
            )

        companion object {
            fun fromJson(raw: String): AdoptionPendingIndex = try {
                val json = JSONObject(raw)
                require(json.strictInt("schema") == ADOPTION_PENDING_INDEX_SCHEMA)
                val namespace = json.requiredString("account_namespace", 64)
                require(namespace.isAccountPersonalizationNamespace())
                val array = json.getJSONArray("local_provider_ids")
                require(array.length() in 1..MAX_PROVIDER_COUNT)
                val ids = buildSet {
                    repeat(array.length()) { index ->
                        val id = array.getLong(index)
                        require(id > 0L)
                        add(id)
                    }
                }
                AdoptionPendingIndex(namespace, ids)
            } catch (_: Exception) {
                throw AccountStorageException("Secure provider adoption state is unreadable")
            }
        }
    }

    private data class AdoptionQuarantine(
        val accountNamespace: String,
        val entries: List<AdoptionQuarantineEntry> = emptyList(),
    ) {
        fun toJson(): JSONObject = JSONObject()
            .put("schema", ADOPTION_QUARANTINE_SCHEMA)
            .put("account_namespace", accountNamespace)
            .put(
                "entries",
                JSONArray().also { array ->
                    entries.sortedBy(AdoptionQuarantineEntry::remoteId).forEach { entry ->
                        array.put(
                            JSONObject()
                                .put("local_provider_id", entry.localProviderId)
                                .put("remote_id", entry.remoteId)
                                .put("remote_revision", entry.remoteRevision)
                                .put("compensatable", entry.compensatable),
                        )
                    }
                },
            )

        companion object {
            fun fromJson(raw: String): AdoptionQuarantine = try {
                val json = JSONObject(raw)
                require(json.strictInt("schema") == ADOPTION_QUARANTINE_SCHEMA)
                val namespace = json.requiredString("account_namespace", 64)
                require(namespace.isAccountPersonalizationNamespace())
                val array = json.getJSONArray("entries")
                require(array.length() in 1..MAX_PROVIDER_COUNT)
                val entries = buildList(array.length()) {
                    repeat(array.length()) { index ->
                        val entry = array.getJSONObject(index)
                        val localId = entry.requiredLong("local_provider_id")
                        val remoteId = entry.requiredString("remote_id", 128)
                        val revision = entry.requiredLong("remote_revision")
                        require(localId > 0L && isCanonicalUuidV4(remoteId) && revision > 0L)
                        add(
                            AdoptionQuarantineEntry(
                                localId,
                                remoteId,
                                revision,
                                entry.optBoolean("compensatable", false),
                            ),
                        )
                    }
                }
                require(entries.map(AdoptionQuarantineEntry::remoteId).toSet().size == entries.size)
                AdoptionQuarantine(namespace, entries)
            } catch (_: Exception) {
                throw AccountStorageException("Secure provider adoption state is unreadable")
            }
        }
    }

    private enum class RetryAction {
        NONE,
        TV_SIGN_IN,
        MOBILE_SIGN_IN,
        SYNC,
        SIGN_OUT,
        ADOPTION,
        MIGRATION,
    }

    private data class AccountInitializationSnapshot(
        val tokens: TokenBundle?,
        val account: StoredAccount?,
        val reminderEpochSeconds: Long,
        val namespace: String?,
        val viewer: ViewerProfile = ViewerProfile.MAIN,
        val viewers: List<ViewerProfile> = emptyList(),
    )

    private data class AccountSynchronizationPreparation(
        val result: ManagedProviderReconcileResult,
        val account: StoredAccount,
        val adoptionCandidates: List<ProviderAdoptionPreview>,
        val managedProviderIds: Set<Long>,
    )

    companion object {
        fun get(context: Context): AccountSession {
            val application = context.applicationContext as? OpenIptvApplication
                ?: error("OpenIPTV application is unavailable")
            return application.container.accountSession
        }

        private const val TOKENS_RECORD = "tokens"
        private const val MOBILE_AUTHORIZATION_RECORD = "mobile_authorization"
        private const val ACCOUNT_RECORD = ACCOUNT_SUMMARY_RECORD
        private const val REMINDER_RECORD = "reminder"
        private const val PENDING_SUBJECT_RECORD = "pending_subject"
        private const val PERSONALIZATION_OWNER_RECORD = "personalization_owner"
        private const val VIEWER_SELECTION_RECORD = "viewer_selection"
        private const val VIEWER_LIST_RECORD = "viewer_list"
        private const val PROFILE_NOT_FOUND_ERROR = "profile_not_found"
        private const val ACCOUNT_SCHEMA = 1
        private const val ADOPTION_SCHEMA = 1
        private const val PERSONALIZATION_MIGRATION_SCHEMA = 1
        private const val ADOPTION_QUARANTINE_SCHEMA = 1
        private const val ADOPTION_PENDING_INDEX_SCHEMA = 1
        private const val MAX_REMINDER_DAYS = 365
        private const val MAX_PROVIDER_COUNT = 100_000
        private const val MAX_SUBJECT_CHARS = 1024
        private const val MAX_ACCOUNT_NAME_CHARS = 1024
        private const val MAX_URL_CHARS = 4096
        private const val SECONDS_PER_DAY = 86_400L
        private const val COUNTDOWN_TICK_MILLIS = 1_000L
        private const val PROVIDER_POLL_INTERVAL_MILLIS = 5_000L
        private const val PROVIDER_POLL_DURATION_MILLIS = 10 * 60 * 1_000L
        private const val FOREGROUND_SYNC_INTERVAL_MILLIS = 5 * 60 * 1_000L
        private const val STARTUP_RECOVERY_MAX_ATTEMPTS = 3
        private const val STARTUP_RECOVERY_RETRY_MILLIS = 1_000L
    }
}

internal enum class TvSignInStage(val failureTitle: String) {
    REQUESTING_CODE("Could not create a sign-in code"),
    POLLING_FOR_APPROVAL("Sign-in could not be completed"),
    SYNCHRONIZING_ACCOUNT("Account synchronization failed"),
}

internal class AccountReauthenticationRequired : RuntimeException(
    "Sign in again in Settings > OpenIPTV account to load your catalog.",
)

internal class ProviderAdoptionRevisionException(message: String) : RuntimeException(message)
internal class PersonalizationMigrationRevisionException(message: String) : RuntimeException(message)

internal data class AccountPublicError(val message: String, val retryable: Boolean)

internal fun accountPublicError(error: Exception): AccountPublicError = when (error) {
    is AuthException -> AccountPublicError(
        error.message.orEmpty().ifBlank { ACCOUNT_AUTH_ERROR },
        error.retryable,
    )
    is AccountApiException -> AccountPublicError(
        error.message.orEmpty().ifBlank { ACCOUNT_SYNC_ERROR },
        error.retryable,
    )
    is AccountUnauthorized,
    is AccountReauthenticationRequired,
    -> AccountPublicError("Sign in again to synchronize your account.", true)
    is AccountStorageException -> AccountPublicError(
        "Secure account state is unavailable. Providers already saved on this device were not changed.",
        false,
    )
    is UnsupportedAccountProviderException -> AccountPublicError(
        "An account provider type is not supported by this app version.",
        false,
    )
    is InvalidAccountProviderConfigurationException,
    is AccountPayloadException,
    -> AccountPublicError("The account provider configuration is invalid.", false)
    is ProviderAdoptionRevisionException -> AccountPublicError(
        error.message.orEmpty().ifBlank { "Review the provider again before saving it." },
        true,
    )
    is PersonalizationMigrationRevisionException -> AccountPublicError(
        error.message.orEmpty().ifBlank { "Review the migration counts and try again." },
        true,
    )
    is AccountProviderAdoptionConflict -> AccountPublicError(
        "This provider adoption request conflicts with an earlier request. Refresh the account and try again.",
        true,
    )
    else -> AccountPublicError(ACCOUNT_SYNC_ERROR, true)
}

private fun JSONObject.strictInt(name: String): Int {
    val raw = opt(name)
    return when (raw) {
        is Byte -> raw.toInt()
        is Short -> raw.toInt()
        is Int -> raw
        else -> throw AccountStorageException("Secure account state is unreadable")
    }
}

private fun String.accountCatalogErrorCode(): String? = runCatching {
    JSONObject(this).optString("code").trim().takeIf(String::isNotEmpty)
}.getOrNull()

private fun Map<String, List<String>>.safeHeader(name: String): String? =
    entries.firstOrNull { (key, _) -> key.equals(name, ignoreCase = true) }
        ?.value
        ?.singleOrNull()
        ?.trim()
        ?.takeIf(String::isNotEmpty)

private fun epochSeconds(): Long = System.currentTimeMillis() / 1_000L

/** Only the session chooses a viewer; a caller-supplied selector could cross viewers. */
private fun Map<String, String>.withoutViewerSelector(): Map<String, String> =
    filterKeys { !it.equals(VIEWER_PROFILE_HEADER, ignoreCase = true) }

private fun AccountPersonalizationMigrationCounts.toMigrationPreview(
    accountNamespace: String,
): PersonalizationMigrationPreview? {
    if (total <= 0) return null
    require(accountNamespace.isAccountPersonalizationNamespace())
    val token = UUID.nameUUIDFromBytes(
        listOf(
            "openiptv-personalization-migration-preview-v1",
            accountNamespace,
            eligibleProviders,
            favorites,
            progress,
            watched,
            interactions,
            recommendationSnapshots,
        ).joinToString("|").toByteArray(Charsets.UTF_8),
    ).toString()
    return PersonalizationMigrationPreview(
        eligibleProviders = eligibleProviders,
        favorites = favorites,
        progress = progress,
        watched = watched,
        interactions = interactions,
        recommendationSnapshots = recommendationSnapshots,
        confirmationToken = token,
    )
}

private const val ACCOUNT_AUTH_ERROR = "Authentication request failed."
private const val ACCOUNT_SYNC_ERROR =
    "Account synchronization failed. Your local providers were not changed."

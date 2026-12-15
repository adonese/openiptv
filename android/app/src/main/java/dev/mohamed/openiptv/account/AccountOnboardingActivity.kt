package dev.mohamed.openiptv.account

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.net.Uri
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowForward
import androidx.compose.material.icons.automirrored.rounded.Logout
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.CloudSync
import androidx.compose.material.icons.rounded.Devices
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.OpenInBrowser
import androidx.compose.material.icons.rounded.QrCode2
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.scale
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.mohamed.openiptv.data.AccountSynchronizationStatus
import dev.mohamed.openiptv.ui.OpenIptvTheme
import dev.mohamed.openiptv.ui.accountSyncNeedsAction
import dev.mohamed.openiptv.ui.countLabel
import dev.mohamed.openiptv.ui.tvFocusRingColor
import dev.mohamed.openiptv.ui.userFacingErrorReason
import java.security.MessageDigest
import java.util.Locale

class AccountOnboardingActivity : ComponentActivity() {
    private val session by lazy(LazyThreadSafetyMode.NONE) {
        AccountSession.get(applicationContext)
    }
    private var message by mutableStateOf<OnboardingMessage?>(null)
    private var confirmSignOut by mutableStateOf(false)
    private var adoptionToConfirm by mutableStateOf<ProviderAdoptionPreview?>(null)
    private var migrationToConfirm by mutableStateOf<PersonalizationMigrationPreview?>(null)
    private var returnToCaller = false
    private var handledCallbackDigest: ByteArray? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        WindowCompat.getInsetsController(window, window.decorView).apply {
            isAppearanceLightStatusBars = false
            isAppearanceLightNavigationBars = false
        }
        returnToCaller = savedInstanceState?.getBoolean(STATE_RETURN_TO_CALLER)
            ?: AccountOnboardingLauncher.returnsToCaller(intent)
        handledCallbackDigest = savedInstanceState?.getByteArray(STATE_HANDLED_CALLBACK_DIGEST)
        if (isTelevisionDevice()) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }

        val currentSession = runCatching { session }.getOrNull()
        if (currentSession != null) {
            runAccountAction(
                title = "Account setup is unavailable",
                fallbackMessage = "OpenIPTV can still be used with providers saved on this device.",
            ) {
                currentSession.initialize()
            }
            handleMobileCallback(intent)
        }

        setContent {
            val state = if (currentSession != null) {
                currentSession.state.collectAsStateWithLifecycle().value
            } else {
                AccountState.Error(
                    title = "Account setup is unavailable",
                    message = "OpenIPTV can still use providers and preferences saved on this device.",
                    retryable = false,
                )
            }
            val television = isTelevisionDevice()
            OpenIptvTheme(darkTheme = true, dynamic = false) {
                AccountOnboardingScreen(
                    state = state,
                    isTelevision = television,
                    message = message,
                    confirmSignOut = confirmSignOut,
                    adoptionToConfirm = adoptionToConfirm,
                    migrationToConfirm = migrationToConfirm,
                    onDismissMessage = { message = null },
                    onDismissSignOut = { confirmSignOut = false },
                    onConfirmSignOut = ::signOut,
                    onDismissAdoption = { adoptionToConfirm = null },
                    onConfirmAdoption = { preview ->
                        adoptionToConfirm = null
                        runAccountAction(
                            title = "Provider could not be saved",
                            fallbackMessage = "No local provider was changed.",
                        ) { session.confirmProviderAdoption(preview) }
                    },
                    onDismissMigration = { migrationToConfirm = null },
                    onConfirmMigration = { preview ->
                        migrationToConfirm = null
                        runAccountAction(
                            title = "Favorites and watch history weren't copied",
                            fallbackMessage = "Nothing changed on this device.",
                        ) { session.confirmPersonalizationMigration(preview) }
                    },
                    onStartTvSignIn = ::startTvSignIn,
                    onStartMobileSignIn = ::startMobileSignIn,
                    onOpenDeviceSignIn = { url ->
                        openWebPage(url, "Could not open the sign-in page")
                    },
                    onRefreshProviderSetup = ::refreshProviderSetup,
                    onOpenProviderSetup = { url ->
                        openWebPage(url, "Could not open provider setup")
                    },
                    onContinueLocally = ::continueLocallyAndExit,
                    onOpenApp = ::resumeApplication,
                    onManageAccount = ::openAccountManagement,
                    onRequestSignOut = { confirmSignOut = true },
                    onRequestAdoption = { preview -> adoptionToConfirm = preview },
                    onRequestMigration = { preview -> migrationToConfirm = preview },
                    onRetry = ::retry,
                    onResetAccountStorage = ::resetAccountStorage,
                    onBack = ::handleBack,
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (AccountOnboardingLauncher.returnsToCaller(intent)) returnToCaller = true
        setIntent(intent)
        handleMobileCallback(intent)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean(STATE_RETURN_TO_CALLER, returnToCaller)
        handledCallbackDigest?.let { outState.putByteArray(STATE_HANDLED_CALLBACK_DIGEST, it) }
        super.onSaveInstanceState(outState)
    }

    private fun handleMobileCallback(intent: Intent?) {
        val callback = intent?.data ?: return
        // Authorization codes are single-use. Consume the Activity payload before dispatch so a
        // rotation or process recreation cannot replay a callback that was already handled.
        intent.data = null
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(callback.toString().toByteArray(Charsets.UTF_8))
        if (handledCallbackDigest?.let { MessageDigest.isEqual(it, digest) } == true) return
        try {
            session.completeMobileSignIn(callback)
            handledCallbackDigest = digest
        } catch (error: Exception) {
            showError(
                title = "Sign-in could not be completed",
                error = error,
                fallbackMessage = "Return to OpenIPTV and start sign-in again.",
            )
        }
    }

    private fun startTvSignIn() {
        runAccountAction(
            title = "Could not create a sign-in code",
            fallbackMessage = "Check the connection and try again.",
        ) {
            session.startTvSignIn()
        }
    }

    private fun startMobileSignIn() {
        val signInUrl = runCatching { session.beginMobileSignIn() }
            .getOrElse { error ->
                showError(
                    title = "Could not start sign-in",
                    error = error,
                    fallbackMessage = "Check the connection and try again.",
                )
                return
            }
        openWebPage(signInUrl, "Could not open the sign-in page")
    }

    private fun refreshProviderSetup() {
        runAccountAction(
            title = "Could not check provider setup",
            fallbackMessage = "Your providers saved on this device are still available.",
        ) {
            session.refreshProviderSetup()
        }
    }

    private fun retry() {
        val externalUrl = runCatching { session.retry() }
            .getOrElse { error ->
                showError(
                    title = "Account setup is still unavailable",
                    error = error,
                    fallbackMessage = "Check the connection and try again.",
                )
                return
            }
        if (externalUrl != null) {
            openWebPage(externalUrl, "Could not open the sign-in page")
        }
    }

    private fun resetAccountStorage() {
        runAccountAction(
            title = "Account sign-in could not be reset",
            fallbackMessage = "Local providers and viewing history remain unchanged.",
        ) {
            session.resetUnavailableAccountStorage()
        }
    }

    private fun signOut() {
        confirmSignOut = false
        runAccountAction(
            title = "Could not sign out",
            fallbackMessage = "No local provider or preference was removed.",
        ) {
            session.signOut()
        }
    }

    private fun openAccountManagement() {
        val accountUrl = runCatching { AccountAuthConfig.from(this).accountBaseUrl }
            .getOrElse { error ->
                showError(
                    title = "Could not open account management",
                    error = error,
                    fallbackMessage = "Account configuration is unavailable.",
                )
                return
            }
        openWebPage(accountUrl, "Could not open account management")
    }

    private fun handleBack() {
        if (returnToCaller) {
            finish()
        } else {
            continueLocallyAndExit()
        }
    }

    private fun continueLocallyAndExit() {
        // This only records the reminder choice. Provider records, credentials, playback state,
        // and every pre-account preference remain owned by their existing stores.
        runCatching { session.continueLocally() }
        resumeApplication()
    }

    private fun resumeApplication() {
        if (!AccountOnboardingLauncher.resumeApplication(this, returnToCaller)) {
            message = OnboardingMessage(
                title = "Could not return to OpenIPTV",
                text = "Press Back to return to the app, or try again.",
            )
        }
    }

    private fun openWebPage(rawUrl: String, failureTitle: String) {
        val url = rawUrl.trim()
        val uri = runCatching { Uri.parse(url) }.getOrNull()
        if (
            url.length !in 1..MAX_EXTERNAL_URL_LENGTH ||
            uri == null ||
            !uri.scheme.equals("https", ignoreCase = true) ||
            uri.host.isNullOrBlank() ||
            uri.userInfo != null
        ) {
            message = OnboardingMessage(
                title = failureTitle,
                text = "The account service returned an invalid secure web address.",
            )
            return
        }

        val browserIntent = Intent(Intent.ACTION_VIEW, uri).apply {
            addCategory(Intent.CATEGORY_BROWSABLE)
        }
        if (runCatching { startActivity(browserIntent) }.isFailure) {
            message = OnboardingMessage(
                title = failureTitle,
                text = "No compatible browser is available. Use the QR code or type the address shown on screen.",
            )
        }
    }

    private inline fun runAccountAction(
        title: String,
        fallbackMessage: String,
        action: () -> Unit,
    ) {
        runCatching(action).onFailure { error ->
            showError(title, error, fallbackMessage)
        }
    }

    private fun showError(title: String, error: Throwable, fallbackMessage: String) {
        message = OnboardingMessage(
            title = title,
            text = userFacingErrorReason(error) ?: fallbackMessage,
        )
    }

    private fun Context.isTelevisionDevice(): Boolean {
        val mode = resources.configuration.uiMode and Configuration.UI_MODE_TYPE_MASK
        return mode == Configuration.UI_MODE_TYPE_TELEVISION ||
            packageManager.hasSystemFeature(PackageManager.FEATURE_LEANBACK)
    }

    private companion object {
        private const val MAX_EXTERNAL_URL_LENGTH = 8_192
        private const val STATE_RETURN_TO_CALLER = "account.return_to_caller"
        private const val STATE_HANDLED_CALLBACK_DIGEST = "account.handled_callback_digest"
    }
}

internal object AccountOnboardingTestTags {
    const val Screen = "account-onboarding-screen"
    const val Loading = "account-onboarding-loading"
    const val Welcome = "account-onboarding-welcome"
    const val DeviceCode = "account-onboarding-device-code"
    const val NeedsProvider = "account-onboarding-needs-provider"
    const val Ready = "account-onboarding-ready"
    const val Error = "account-onboarding-error"
    const val QrCode = "account-onboarding-qr-code"
    const val UserCode = "account-onboarding-user-code"
    const val FallbackUrl = "account-onboarding-fallback-url"
    const val Countdown = "account-onboarding-countdown"
    const val PrimaryAction = "account-onboarding-primary-action"
    const val SecondaryAction = "account-onboarding-secondary-action"
    const val TertiaryAction = "account-onboarding-tertiary-action"
    const val MessageDialog = "account-onboarding-message-dialog"
    const val SignOutDialog = "account-onboarding-sign-out-dialog"
    const val AdoptionDialog = "account-onboarding-adoption-dialog"
    const val MigrationDialog = "account-onboarding-migration-dialog"
}

private data class OnboardingMessage(
    val title: String,
    val text: String,
)

private enum class ActionStyle {
    Primary,
    Secondary,
    Tertiary,
}

private data class OnboardingAction(
    val label: String,
    val icon: ImageVector,
    val style: ActionStyle,
    val onClick: () -> Unit,
)

@Composable
private fun AccountOnboardingScreen(
    state: AccountState,
    isTelevision: Boolean,
    message: OnboardingMessage?,
    confirmSignOut: Boolean,
    adoptionToConfirm: ProviderAdoptionPreview?,
    migrationToConfirm: PersonalizationMigrationPreview?,
    onDismissMessage: () -> Unit,
    onDismissSignOut: () -> Unit,
    onConfirmSignOut: () -> Unit,
    onDismissAdoption: () -> Unit,
    onConfirmAdoption: (ProviderAdoptionPreview) -> Unit,
    onDismissMigration: () -> Unit,
    onConfirmMigration: (PersonalizationMigrationPreview) -> Unit,
    onStartTvSignIn: () -> Unit,
    onStartMobileSignIn: () -> Unit,
    onOpenDeviceSignIn: (String) -> Unit,
    onRefreshProviderSetup: () -> Unit,
    onOpenProviderSetup: (String) -> Unit,
    onContinueLocally: () -> Unit,
    onOpenApp: () -> Unit,
    onManageAccount: () -> Unit,
    onRequestSignOut: () -> Unit,
    onRequestAdoption: (ProviderAdoptionPreview) -> Unit,
    onRequestMigration: (PersonalizationMigrationPreview) -> Unit,
    onRetry: () -> Unit,
    onResetAccountStorage: () -> Unit,
    onBack: () -> Unit,
) {
    BackHandler(onBack = onBack)
    val screenKey = state.focusKey()
    val initialFocusRequester = remember(screenKey) { FocusRequester() }
    val messageFocusRequester = remember(message) { FocusRequester() }
    val signOutCancelFocusRequester = remember(confirmSignOut) { FocusRequester() }
    val adoptionCancelFocusRequester = remember(adoptionToConfirm) { FocusRequester() }
    val migrationCancelFocusRequester = remember(migrationToConfirm) { FocusRequester() }
    val hasActions = state !is AccountState.Loading
    val overlayVisible = message != null || confirmSignOut || adoptionToConfirm != null || migrationToConfirm != null

    LaunchedEffect(screenKey, isTelevision) {
        if (isTelevision && hasActions && !overlayVisible) {
            withFrameNanos { }
            runCatching { initialFocusRequester.requestFocus() }
        }
    }
    LaunchedEffect(message, isTelevision) {
        if (isTelevision && message != null) {
            withFrameNanos { }
            runCatching { messageFocusRequester.requestFocus() }
        }
    }
    LaunchedEffect(confirmSignOut, isTelevision) {
        if (isTelevision && confirmSignOut) {
            withFrameNanos { }
            // Default to the non-destructive choice on a remote-controlled device.
            runCatching { signOutCancelFocusRequester.requestFocus() }
        }
    }
    LaunchedEffect(adoptionToConfirm, isTelevision) {
        if (isTelevision && adoptionToConfirm != null) {
            withFrameNanos { }
            // Credential upload is consequential; default remote focus stays on Cancel.
            runCatching { adoptionCancelFocusRequester.requestFocus() }
        }
    }
    LaunchedEffect(migrationToConfirm, isTelevision) {
        if (isTelevision && migrationToConfirm != null) {
            withFrameNanos { }
            runCatching { migrationCancelFocusRequester.requestFocus() }
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(
                Brush.linearGradient(
                    colors = listOf(
                        MaterialTheme.colorScheme.surfaceContainer,
                        MaterialTheme.colorScheme.background,
                        MaterialTheme.colorScheme.surfaceContainerLowest,
                    ),
                ),
            )
            .systemBarsPadding()
            .testTag(AccountOnboardingTestTags.Screen),
    ) {
        when (state) {
            AccountState.Loading -> LoadingContent(isTelevision)
            AccountState.Welcome -> AccountWelcomeContent(
                isTelevision = isTelevision,
                initialFocusRequester = initialFocusRequester,
                onSignIn = if (isTelevision) onStartTvSignIn else onStartMobileSignIn,
                onContinueLocally = onContinueLocally,
            )
            is AccountState.DeviceCode -> DeviceCodeContent(
                state = state,
                isTelevision = isTelevision,
                initialFocusRequester = initialFocusRequester,
                onOpenSignIn = onOpenDeviceSignIn,
                onNewCode = onStartTvSignIn,
                onContinueLocally = onContinueLocally,
            )
            is AccountState.NeedsProvider -> NeedsProviderContent(
                state = state,
                isTelevision = isTelevision,
                initialFocusRequester = initialFocusRequester,
                onRefresh = onRefreshProviderSetup,
                onOpenSetup = onOpenProviderSetup,
                onContinueLocally = onContinueLocally,
                onRequestAdoption = onRequestAdoption,
                onRequestMigration = onRequestMigration,
                onRequestSignOut = onRequestSignOut,
            )
            is AccountState.Ready -> ReadyContent(
                state = state,
                isTelevision = isTelevision,
                initialFocusRequester = initialFocusRequester,
                onOpenApp = onOpenApp,
                onManageAccount = onManageAccount,
                onRequestSignOut = onRequestSignOut,
                onRequestAdoption = onRequestAdoption,
                onRequestMigration = onRequestMigration,
                onRetrySync = onRefreshProviderSetup,
            )
            is AccountState.Error -> ErrorContent(
                state = state,
                isTelevision = isTelevision,
                initialFocusRequester = initialFocusRequester,
                onRetry = onRetry,
                onResetAccountStorage = onResetAccountStorage,
                onContinueLocally = onContinueLocally,
            )
        }
    }

    if (message != null) {
        AlertDialog(
            onDismissRequest = onDismissMessage,
            modifier = Modifier.testTag(AccountOnboardingTestTags.MessageDialog),
            icon = { Icon(Icons.Rounded.ErrorOutline, contentDescription = null) },
            title = { Text(message.title) },
            text = { Text(message.text) },
            confirmButton = {
                Button(
                    onClick = onDismissMessage,
                    modifier = Modifier.focusRequester(messageFocusRequester),
                ) {
                    Text("OK")
                }
            },
        )
    }

    if (confirmSignOut) {
        AlertDialog(
            onDismissRequest = onDismissSignOut,
            modifier = Modifier.testTag(AccountOnboardingTestTags.SignOutDialog),
            icon = { Icon(Icons.AutoMirrored.Rounded.Logout, contentDescription = null) },
            title = { Text("Sign out of OpenIPTV?") },
            text = {
                Text(
                    "Providers from your account are removed from this device. " +
                        "Providers you added here, their sign-in details, your settings and watch history stay.",
                )
            },
            confirmButton = {
                Button(onClick = onConfirmSignOut) {
                    Text("Sign out")
                }
            },
            dismissButton = {
                TextButton(
                    onClick = onDismissSignOut,
                    modifier = Modifier.focusRequester(signOutCancelFocusRequester),
                ) {
                    Text("Cancel")
                }
            },
        )
    }

    if (adoptionToConfirm != null) {
        AlertDialog(
            onDismissRequest = onDismissAdoption,
            modifier = Modifier.testTag(AccountOnboardingTestTags.AdoptionDialog),
            icon = { Icon(Icons.Rounded.CloudSync, contentDescription = null) },
            title = { Text("Save this provider to your account?") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(adoptionToConfirm.displayName.ifBlank { "IPTV provider" }, fontWeight = FontWeight.SemiBold)
                    Text("${providerKindLabel(adoptionToConfirm.kind)} at ${adoptionToConfirm.sanitizedHost}")
                    Text(
                        "Only after you confirm, OpenIPTV securely uploads this provider's " +
                            "configuration and credentials. Viewing history and device preferences stay local.",
                    )
                }
            },
            confirmButton = {
                Button(onClick = { onConfirmAdoption(adoptionToConfirm) }) {
                    Text("Save to account")
                }
            },
            dismissButton = {
                TextButton(
                    onClick = onDismissAdoption,
                    modifier = Modifier.focusRequester(adoptionCancelFocusRequester),
                ) {
                    Text("Cancel")
                }
            },
        )
    }

    if (migrationToConfirm != null) {
        AlertDialog(
            onDismissRequest = onDismissMigration,
            modifier = Modifier.testTag(AccountOnboardingTestTags.MigrationDialog),
            icon = { Icon(Icons.Rounded.CloudSync, contentDescription = null) },
            title = { Text("Copy this device's favorites and watch history to your account?") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Favorites: ${migrationToConfirm.favorites}")
                    Text("In progress: ${migrationToConfirm.progress}")
                    Text("Watched: ${migrationToConfirm.watched}")
                    Text("Nothing is removed from this device.")
                }
            },
            confirmButton = {
                Button(onClick = { onConfirmMigration(migrationToConfirm) }) {
                    Text("Copy to account")
                }
            },
            dismissButton = {
                TextButton(
                    onClick = onDismissMigration,
                    modifier = Modifier.focusRequester(migrationCancelFocusRequester),
                ) {
                    Text("Not now")
                }
            },
        )
    }
}

@Composable
private fun LoadingContent(isTelevision: Boolean) {
    OnboardingStateLayout(
        stateTag = AccountOnboardingTestTags.Loading,
        isTelevision = isTelevision,
        eyebrow = "OPENIPTV ACCOUNT",
        title = "Checking your account…",
        description = "Loading your saved providers.",
        visual = null,
        actions = emptyList(),
        initialFocusRequester = null,
    ) {
        CircularProgressIndicator(
            modifier = Modifier.padding(top = 20.dp).size(if (isTelevision) 42.dp else 34.dp),
            color = MaterialTheme.colorScheme.primary,
            trackColor = Color.White.copy(alpha = 0.12f),
        )
    }
}

@Composable
internal fun AccountWelcomeContent(
    isTelevision: Boolean,
    initialFocusRequester: FocusRequester,
    onSignIn: () -> Unit,
    onContinueLocally: () -> Unit,
) {
    val primaryLabel = if (isTelevision) "Sign in with phone" else "Sign in"
    val primaryIcon = if (isTelevision) Icons.Rounded.Devices else Icons.Rounded.OpenInBrowser
    OnboardingStateLayout(
        stateTag = AccountOnboardingTestTags.Welcome,
        isTelevision = isTelevision,
        eyebrow = "OPENIPTV ACCOUNT",
        title = "Welcome to OpenIPTV",
        description = if (isTelevision) {
            "Sign in on your phone to add your IPTV service and use it across your devices."
        } else {
            "Sign in to add your IPTV service and use it across your devices."
        },
        visual = null,
        actions = listOf(
            OnboardingAction(primaryLabel, primaryIcon, ActionStyle.Primary, onSignIn),
            OnboardingAction(
                "Continue without signing in",
                Icons.AutoMirrored.Rounded.ArrowForward,
                ActionStyle.Secondary,
                onContinueLocally,
            ),
        ),
        initialFocusRequester = initialFocusRequester,
    ) {
        Text(
            "You can also use providers saved on this device or add one without an account.",
            modifier = Modifier.padding(top = 16.dp),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.bodyMedium,
        )
    }
}

@Composable
private fun DeviceCodeContent(
    state: AccountState.DeviceCode,
    isTelevision: Boolean,
    initialFocusRequester: FocusRequester,
    onOpenSignIn: (String) -> Unit,
    onNewCode: () -> Unit,
    onContinueLocally: () -> Unit,
) {
    val qrUrl = state.auth.verificationUriComplete.ifBlank { state.auth.verificationUri }
    OnboardingStateLayout(
        stateTag = AccountOnboardingTestTags.DeviceCode,
        isTelevision = isTelevision,
        eyebrow = "STEP 1 OF 2  •  SIGN IN",
        title = "Scan to sign in",
        description = "Scan the QR code with your phone, then sign in. This screen will update automatically.",
        visual = {
            QrPanel(
                value = qrUrl,
                fallbackUrl = state.auth.verificationUri,
                description = "QR code to sign in to OpenIPTV",
                isTelevision = isTelevision,
            )
        },
        actions = buildList {
            if (!isTelevision) {
                add(
                    OnboardingAction(
                        "Open sign-in page",
                        Icons.Rounded.OpenInBrowser,
                        ActionStyle.Primary,
                    ) { onOpenSignIn(qrUrl) },
                )
            }
            add(
                OnboardingAction(
                    "Get a new code",
                    Icons.Rounded.Refresh,
                    if (isTelevision) ActionStyle.Primary else ActionStyle.Secondary,
                    onNewCode,
                ),
            )
            add(
                OnboardingAction(
                    "Continue locally",
                    Icons.AutoMirrored.Rounded.ArrowForward,
                    ActionStyle.Tertiary,
                    onContinueLocally,
                ),
            )
        },
        initialFocusRequester = initialFocusRequester,
    ) {
        Text(
            text = "CODE",
            modifier = Modifier.padding(top = 22.dp),
            color = MaterialTheme.colorScheme.secondary,
            fontSize = 12.sp,
            fontWeight = FontWeight.Bold,
            letterSpacing = 1.8.sp,
        )
        SelectionContainer {
            Text(
                text = state.auth.userCode,
                modifier = Modifier
                    .padding(top = 4.dp)
                    .testTag(AccountOnboardingTestTags.UserCode)
                    .semantics {
                        contentDescription = "OpenIPTV sign-in code ${state.auth.userCode}"
                    },
                color = MaterialTheme.colorScheme.onSurface,
                fontFamily = FontFamily.Monospace,
                fontSize = if (isTelevision) 40.sp else 34.sp,
                fontWeight = FontWeight.Black,
                letterSpacing = 4.sp,
            )
        }
        DeviceStatus(
            status = state.status,
            secondsRemaining = state.secondsRemaining,
            isTelevision = isTelevision,
        )
    }
}

@Composable
private fun NeedsProviderContent(
    state: AccountState.NeedsProvider,
    isTelevision: Boolean,
    initialFocusRequester: FocusRequester,
    onRefresh: () -> Unit,
    onOpenSetup: (String) -> Unit,
    onContinueLocally: () -> Unit,
    onRequestAdoption: (ProviderAdoptionPreview) -> Unit,
    onRequestMigration: (PersonalizationMigrationPreview) -> Unit,
    onRequestSignOut: () -> Unit,
) {
    val adoption = state.adoptionCandidates.firstOrNull()
    OnboardingStateLayout(
        stateTag = AccountOnboardingTestTags.NeedsProvider,
        isTelevision = isTelevision,
        eyebrow = "STEP 2 OF 2  •  ADD PROVIDER",
        title = state.accountName?.takeIf(String::isNotBlank)?.let { "One more step, $it" }
            ?: "Now add your IPTV service",
        description = if (isTelevision) {
            "Add your IPTV service on the page open on your phone, or scan this QR code to reopen it."
        } else {
            "Add the server address and IPTV credentials supplied by your provider in the secure account portal."
        },
        visual = {
            QrPanel(
                value = state.setupUrl,
                fallbackUrl = state.setupUrl,
                description = "QR code to add an IPTV provider",
                isTelevision = isTelevision,
            )
        },
        actions = buildList {
            state.personalizationMigration?.let { migration ->
                add(
                    OnboardingAction(
                        "Copy favorites and history",
                        Icons.Rounded.CloudSync,
                        ActionStyle.Primary,
                    ) { onRequestMigration(migration) },
                )
            }
            if (adoption != null) {
                add(
                    OnboardingAction(
                        "Save existing provider",
                        Icons.Rounded.CloudSync,
                        if (state.personalizationMigration == null) ActionStyle.Primary else ActionStyle.Secondary,
                    ) { onRequestAdoption(adoption) },
                )
            }
            add(
                OnboardingAction(
                    "Check again",
                    Icons.Rounded.Refresh,
                    if (adoption == null) ActionStyle.Primary else ActionStyle.Secondary,
                    onRefresh,
                ),
            )
            add(
                OnboardingAction(
                    "Sign out",
                    Icons.AutoMirrored.Rounded.Logout,
                    ActionStyle.Tertiary,
                    onRequestSignOut,
                ),
            )
            add(
                OnboardingAction(
                    "Open setup page",
                    Icons.Rounded.OpenInBrowser,
                    ActionStyle.Secondary,
                ) { onOpenSetup(state.setupUrl) },
            )
            add(
                OnboardingAction(
                    "Continue locally",
                    Icons.AutoMirrored.Rounded.ArrowForward,
                    ActionStyle.Tertiary,
                    onContinueLocally,
                ),
            )
        },
        initialFocusRequester = initialFocusRequester,
    ) {
        val localProviderText = when (state.localProviderCount) {
            0 -> "Use the server address and sign-in details from your IPTV provider."
            1 -> "Your provider saved on this device is still available."
            else -> "Your ${state.localProviderCount} providers saved on this device are still available."
        }
        Surface(
            modifier = Modifier.fillMaxWidth().padding(top = 22.dp),
            color = MaterialTheme.colorScheme.primary.copy(alpha = 0.09f),
            shape = RoundedCornerShape(16.dp),
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.22f)),
        ) {
            Row(
                modifier = Modifier.padding(16.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(Icons.Rounded.Lock, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                Text(localProviderText, color = MaterialTheme.colorScheme.onSurface, style = MaterialTheme.typography.bodyMedium)
            }
        }
    }
}

/** What the Ready screen says about the account's providers, including a sync that failed. */
internal fun readyProviderSummary(providerCount: Int, synchronization: AccountSynchronizationStatus): String {
    val failed = synchronization.providerErrors
    val ready = if (providerCount == 1) "Your provider is ready to watch." else "$providerCount providers are ready to watch."
    return when {
        failed > 0 && failed >= providerCount ->
            "${if (providerCount <= 1) "Your provider" else "Your providers"} couldn't sync just now."
        failed > 0 -> "$failed of $providerCount providers couldn't sync just now. The others are ready to watch."
        synchronization.quarantinedProgressFailures > 0 -> "$ready Some watch progress couldn't sync."
        else -> ready
    }
}

@Composable
private fun ReadyContent(
    state: AccountState.Ready,
    isTelevision: Boolean,
    initialFocusRequester: FocusRequester,
    onOpenApp: () -> Unit,
    onManageAccount: () -> Unit,
    onRequestSignOut: () -> Unit,
    onRequestAdoption: (ProviderAdoptionPreview) -> Unit,
    onRequestMigration: (PersonalizationMigrationPreview) -> Unit,
    onRetrySync: () -> Unit,
) {
    val adoption = state.adoptionCandidates.firstOrNull()
    val syncFailed = state.synchronization.providerErrors > 0
    OnboardingStateLayout(
        stateTag = AccountOnboardingTestTags.Ready,
        isTelevision = isTelevision,
        eyebrow = if (syncFailed) "SIGNED IN" else "ALL SET",
        title = state.accountName?.takeIf(String::isNotBlank)?.let { "Welcome, $it" }
            ?: "Your account is connected",
        description = readyProviderSummary(state.providerCount, state.synchronization),
        visual = {
            SuccessPanel(isTelevision)
        },
        actions = buildList {
            add(
                OnboardingAction(
                    "Start watching",
                    Icons.AutoMirrored.Rounded.ArrowForward,
                    ActionStyle.Primary,
                    onOpenApp,
                ),
            )
            state.personalizationMigration?.let { migration ->
                add(
                    OnboardingAction(
                        "Copy favorites and history",
                        Icons.Rounded.CloudSync,
                        ActionStyle.Secondary,
                    ) { onRequestMigration(migration) },
                )
            }
            if (adoption != null) {
                add(
                    OnboardingAction(
                        "Save another local provider",
                        Icons.Rounded.CloudSync,
                        ActionStyle.Secondary,
                    ) { onRequestAdoption(adoption) },
                )
            }
            if (accountSyncNeedsAction(state)) {
                add(OnboardingAction("Sync now", Icons.Rounded.Refresh, ActionStyle.Secondary, onRetrySync))
            }
            add(OnboardingAction("Manage account", Icons.Rounded.OpenInBrowser, ActionStyle.Secondary, onManageAccount))
            add(OnboardingAction("Sign out", Icons.AutoMirrored.Rounded.Logout, ActionStyle.Tertiary, onRequestSignOut))
        },
        initialFocusRequester = initialFocusRequester,
    ) {
        Surface(
            modifier = Modifier.fillMaxWidth().padding(top = 22.dp),
            color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.78f),
            shape = RoundedCornerShape(16.dp),
        ) {
            Row(
                modifier = Modifier.padding(16.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (syncFailed) {
                    Icon(Icons.Rounded.ErrorOutline, contentDescription = null, tint = MaterialTheme.colorScheme.error)
                    Text(
                        "Choose Sync now to try again. Lists already on this device still play.",
                        color = MaterialTheme.colorScheme.onSurface,
                        style = MaterialTheme.typography.bodyMedium,
                    )
                } else {
                    Icon(Icons.Rounded.CloudSync, contentDescription = null, tint = MaterialTheme.colorScheme.secondary)
                    Text(
                        "Provider changes in your account sync to this device automatically.",
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
            }
        }
    }
}

@Composable
private fun ErrorContent(
    state: AccountState.Error,
    isTelevision: Boolean,
    initialFocusRequester: FocusRequester,
    onRetry: () -> Unit,
    onResetAccountStorage: () -> Unit,
    onContinueLocally: () -> Unit,
) {
    OnboardingStateLayout(
        stateTag = AccountOnboardingTestTags.Error,
        isTelevision = isTelevision,
        eyebrow = "ACCOUNT SETUP",
        title = state.title,
        description = state.message,
        visual = null,
        actions = buildList {
            if (state.retryable) {
                add(OnboardingAction(if (state.requiresSignIn) "Sign in again" else "Try again", Icons.Rounded.Refresh, ActionStyle.Primary, onRetry))
            }
            if (state.title == ACCOUNT_STORAGE_UNAVAILABLE_TITLE) {
                add(
                    OnboardingAction(
                        "Reset account sign-in",
                        Icons.Rounded.Refresh,
                        ActionStyle.Primary,
                        onResetAccountStorage,
                    ),
                )
            }
            add(
                OnboardingAction(
                    "Continue with local providers",
                    Icons.AutoMirrored.Rounded.ArrowForward,
                    if (state.retryable || state.title == ACCOUNT_STORAGE_UNAVAILABLE_TITLE) {
                        ActionStyle.Secondary
                    } else {
                        ActionStyle.Primary
                    },
                    onContinueLocally,
                ),
            )
        },
        initialFocusRequester = initialFocusRequester,
    ) {
        Surface(
            modifier = Modifier.fillMaxWidth().padding(top = 22.dp),
            color = MaterialTheme.colorScheme.error.copy(alpha = 0.09f),
            shape = RoundedCornerShape(16.dp),
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.24f)),
        ) {
            Row(
                modifier = Modifier.padding(16.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(Icons.Rounded.ErrorOutline, contentDescription = null, tint = MaterialTheme.colorScheme.error)
                Text(
                    "Your local providers, credentials, preferences, and viewing history are safe and remain usable.",
                    color = MaterialTheme.colorScheme.onSurface,
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
        }
    }
}

@Composable
private fun OnboardingStateLayout(
    stateTag: String,
    isTelevision: Boolean,
    eyebrow: String,
    title: String,
    description: String,
    visual: (@Composable () -> Unit)?,
    actions: List<OnboardingAction>,
    initialFocusRequester: FocusRequester?,
    details: @Composable ColumnScope.() -> Unit,
) {
    BoxWithConstraints(
        modifier = Modifier
            .fillMaxSize()
            .padding(
                horizontal = if (isTelevision) 52.dp else 20.dp,
                vertical = if (isTelevision) 28.dp else 16.dp,
            )
            .testTag(stateTag),
    ) {
        val twoPane = visual != null && maxWidth >= 820.dp && maxHeight >= 460.dp
        val horizontalActions = isTelevision && maxWidth >= 560.dp
        val scrollState = rememberScrollState()
        if (twoPane) {
            Row(
                modifier = Modifier.widthIn(max = 1320.dp).fillMaxSize().align(Alignment.Center),
                horizontalArrangement = Arrangement.spacedBy(42.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(
                    modifier = Modifier
                        .weight(1.12f)
                        .fillMaxHeight()
                        .verticalScroll(scrollState)
                        .wrapContentHeight(Alignment.CenterVertically)
                        .focusGroup(),
                ) {
                    OnboardingHeader(isTelevision, eyebrow, title, description)
                    details()
                    if (actions.isNotEmpty()) {
                        Spacer(Modifier.height(if (isTelevision) 26.dp else 20.dp))
                        ActionBar(
                            actions = actions,
                            horizontal = isTelevision,
                            initialFocusRequester = initialFocusRequester,
                        )
                    }
                }
                Box(
                    modifier = Modifier.weight(0.88f).fillMaxHeight(),
                    contentAlignment = Alignment.Center,
                ) {
                    visual()
                }
            }
        } else {
            Column(
                modifier = Modifier
                    .widthIn(max = 720.dp)
                    .fillMaxSize()
                    .align(Alignment.Center)
                    .verticalScroll(scrollState)
                    .wrapContentHeight(Alignment.CenterVertically)
                    .focusGroup(),
            ) {
                OnboardingHeader(isTelevision, eyebrow, title, description)
                details()
                if (visual != null) {
                    Spacer(Modifier.height(24.dp))
                    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                        visual()
                    }
                }
                if (actions.isNotEmpty()) {
                    Spacer(Modifier.height(if (isTelevision) 26.dp else 22.dp))
                    ActionBar(
                        actions = actions,
                        horizontal = horizontalActions,
                        initialFocusRequester = initialFocusRequester,
                    )
                    Spacer(Modifier.height(8.dp))
                }
            }
        }
    }
}

@Composable
private fun OnboardingHeader(
    isTelevision: Boolean,
    eyebrow: String,
    title: String,
    description: String,
) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Surface(
            modifier = Modifier.size(if (isTelevision) 42.dp else 36.dp),
            color = MaterialTheme.colorScheme.primary.copy(alpha = 0.14f),
            shape = RoundedCornerShape(12.dp),
        ) {
            Box(contentAlignment = Alignment.Center) {
                Icon(
                    Icons.Rounded.QrCode2,
                    contentDescription = null,
                    modifier = Modifier.size(if (isTelevision) 24.dp else 20.dp),
                    tint = MaterialTheme.colorScheme.primary,
                )
            }
        }
        Spacer(Modifier.width(12.dp))
        Text(
            "OPEN IPTV",
            color = MaterialTheme.colorScheme.onSurface,
            fontWeight = FontWeight.Black,
            fontSize = if (isTelevision) 17.sp else 15.sp,
            letterSpacing = 1.2.sp,
        )
    }
    Text(
        text = eyebrow,
        modifier = Modifier.padding(top = if (isTelevision) 30.dp else 24.dp),
        color = MaterialTheme.colorScheme.secondary,
        fontWeight = FontWeight.Bold,
        fontSize = 12.sp,
        letterSpacing = 1.7.sp,
    )
    Text(
        text = title,
        modifier = Modifier.padding(top = 8.dp),
        color = MaterialTheme.colorScheme.onSurface,
        fontSize = if (isTelevision) 42.sp else 32.sp,
        lineHeight = if (isTelevision) 48.sp else 38.sp,
        fontWeight = FontWeight.Black,
    )
    Text(
        text = description,
        modifier = Modifier.padding(top = 14.dp).widthIn(max = 680.dp),
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        fontSize = if (isTelevision) 19.sp else 17.sp,
        lineHeight = if (isTelevision) 28.sp else 25.sp,
    )
}

@Composable
private fun DeviceStatus(status: String, secondsRemaining: Long, isTelevision: Boolean) {
    Surface(
        modifier = Modifier.fillMaxWidth().padding(top = 18.dp),
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.88f),
        shape = RoundedCornerShape(16.dp),
        border = BorderStroke(1.dp, Color.White.copy(alpha = 0.08f)),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 13.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            CircularProgressIndicator(
                modifier = Modifier.size(if (isTelevision) 24.dp else 20.dp),
                strokeWidth = 2.dp,
                color = MaterialTheme.colorScheme.primary,
                trackColor = Color.White.copy(alpha = 0.1f),
            )
            Column(Modifier.weight(1f)) {
                Text(
                    status.ifBlank { "Waiting for sign-in…" },
                    color = MaterialTheme.colorScheme.onSurface,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    text = "${formatCountdown(secondsRemaining)} remaining",
                    modifier = Modifier
                        .padding(top = 2.dp)
                        .testTag(AccountOnboardingTestTags.Countdown)
                        .semantics {
                            contentDescription = "${formatCountdownForAccessibility(secondsRemaining)} remaining"
                        },
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    fontFamily = FontFamily.Monospace,
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
        }
    }
}

@Composable
private fun QrPanel(
    value: String,
    fallbackUrl: String,
    description: String,
    isTelevision: Boolean,
) {
    // Keying only by URL is intentional: DeviceCode publishes a new countdown state each second,
    // but encoding and allocating the bitmap happens once for the lifetime of this URL.
    val qrImage: ImageBitmap? = remember(value) {
        runCatching { QrCodeRenderer.render(value, QR_BITMAP_SIZE).asImageBitmap() }.getOrNull()
    }
    Card(
        modifier = Modifier.widthIn(max = if (isTelevision) 410.dp else 350.dp),
        shape = RoundedCornerShape(if (isTelevision) 28.dp else 22.dp),
        colors = CardDefaults.cardColors(containerColor = Color(0xFFFDFEFF)),
        elevation = CardDefaults.cardElevation(defaultElevation = 12.dp),
    ) {
        Column(
            modifier = Modifier.padding(if (isTelevision) 24.dp else 18.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            if (qrImage != null) {
                Image(
                    bitmap = qrImage,
                    contentDescription = description,
                    modifier = Modifier
                        .size(if (isTelevision) 300.dp else 230.dp)
                        .testTag(AccountOnboardingTestTags.QrCode),
                )
            } else {
                Box(
                    modifier = Modifier
                        .size(if (isTelevision) 300.dp else 230.dp)
                        .background(Color(0xFFF0F2F5), RoundedCornerShape(12.dp)),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        "QR unavailable",
                        color = Color(0xFF273142),
                        fontWeight = FontWeight.SemiBold,
                    )
                }
            }
            Text(
                text = "Scan with your phone",
                modifier = Modifier.padding(top = 12.dp),
                color = Color(0xFF131A24),
                textAlign = TextAlign.Center,
                fontSize = if (isTelevision) 19.sp else 17.sp,
                fontWeight = FontWeight.Bold,
            )
            HorizontalDivider(Modifier.padding(vertical = 14.dp), color = Color(0xFFE0E5EA))
            Text(
                "Or visit this secure address",
                color = Color(0xFF5B6572),
                style = MaterialTheme.typography.labelMedium,
            )
            SelectionContainer {
                Text(
                    text = fallbackUrl,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 5.dp)
                        .testTag(AccountOnboardingTestTags.FallbackUrl),
                    color = Color(0xFF183D72),
                    fontFamily = FontFamily.Monospace,
                    fontSize = if (isTelevision) 14.sp else 12.sp,
                    lineHeight = if (isTelevision) 20.sp else 18.sp,
                    textAlign = TextAlign.Center,
                )
            }
        }
    }
}

@Composable
private fun SuccessPanel(isTelevision: Boolean) {
    Surface(
        modifier = Modifier.size(if (isTelevision) 330.dp else 240.dp),
        color = MaterialTheme.colorScheme.primary.copy(alpha = 0.08f),
        shape = CircleShape,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.2f)),
    ) {
        Box(contentAlignment = Alignment.Center) {
            Surface(
                modifier = Modifier.size(if (isTelevision) 160.dp else 116.dp),
                color = MaterialTheme.colorScheme.primary.copy(alpha = 0.16f),
                shape = CircleShape,
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        Icons.Rounded.CheckCircle,
                        contentDescription = "Account setup complete",
                        modifier = Modifier.size(if (isTelevision) 94.dp else 70.dp),
                        tint = MaterialTheme.colorScheme.primary,
                    )
                }
            }
        }
    }
}

@Composable
private fun ActionBar(
    actions: List<OnboardingAction>,
    horizontal: Boolean,
    initialFocusRequester: FocusRequester?,
) {
    if (horizontal) {
        Column(
            modifier = Modifier.fillMaxWidth().focusGroup(),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            actions.chunked(MAX_ACTIONS_PER_TELEVISION_ROW).forEachIndexed { rowIndex, rowActions ->
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    rowActions.forEachIndexed { columnIndex, action ->
                        val actionIndex = rowIndex * MAX_ACTIONS_PER_TELEVISION_ROW + columnIndex
                        OnboardingActionButton(
                            action = action,
                            modifier = Modifier.weight(1f),
                            focusRequester = initialFocusRequester.takeIf { actionIndex == 0 },
                            testTag = actionTag(actionIndex),
                        )
                    }
                }
            }
        }
    } else {
        Column(
            modifier = Modifier.fillMaxWidth().focusGroup(),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            actions.forEachIndexed { index, action ->
                OnboardingActionButton(
                    action = action,
                    modifier = Modifier.fillMaxWidth(),
                    focusRequester = initialFocusRequester.takeIf { index == 0 },
                    testTag = actionTag(index),
                )
            }
        }
    }
}

@Composable
private fun OnboardingActionButton(
    action: OnboardingAction,
    modifier: Modifier,
    focusRequester: FocusRequester?,
    testTag: String,
) {
    var focused by remember { mutableStateOf(false) }
    val scale by animateFloatAsState(if (focused) 1.045f else 1f, label = "account-action-scale")
    val focusedBorder by animateColorAsState(
        if (focused) tvFocusRingColor() else Color.Transparent,
        label = "account-action-border",
    )
    val actionModifier = modifier
        .heightIn(min = 54.dp)
        .scale(scale)
        .onFocusChanged { focused = it.isFocused }
        .then(if (focusRequester != null) Modifier.focusRequester(focusRequester) else Modifier)
        .testTag(testTag)
    val content: @Composable RowScope.() -> Unit = {
        Icon(action.icon, contentDescription = null, modifier = Modifier.size(19.dp))
        Spacer(Modifier.width(8.dp))
        Text(
            text = action.label,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.Center,
            fontWeight = FontWeight.SemiBold,
        )
    }

    when (action.style) {
        ActionStyle.Primary -> Button(
            onClick = action.onClick,
            modifier = actionModifier,
            colors = ButtonDefaults.buttonColors(
                containerColor = if (focused) Color.White else MaterialTheme.colorScheme.primary,
                contentColor = MaterialTheme.colorScheme.onPrimary,
            ),
            border = BorderStroke(if (focused) 2.dp else 1.dp, focusedBorder),
            content = content,
        )
        ActionStyle.Secondary -> OutlinedButton(
            onClick = action.onClick,
            modifier = actionModifier,
            colors = ButtonDefaults.outlinedButtonColors(
                containerColor = if (focused) Color.White.copy(alpha = 0.12f) else MaterialTheme.colorScheme.surfaceVariant,
                contentColor = MaterialTheme.colorScheme.onSurface,
            ),
            border = BorderStroke(if (focused) 2.dp else 1.dp, if (focused) focusedBorder else MaterialTheme.colorScheme.outline),
            content = content,
        )
        ActionStyle.Tertiary -> TextButton(
            onClick = action.onClick,
            modifier = actionModifier,
            colors = ButtonDefaults.textButtonColors(
                containerColor = if (focused) Color.White.copy(alpha = 0.08f) else Color.Transparent,
                contentColor = if (focused) Color.White else MaterialTheme.colorScheme.onSurfaceVariant,
            ),
            border = BorderStroke(if (focused) 2.dp else 1.dp, focusedBorder),
            content = content,
        )
    }
}

private fun AccountState.focusKey(): String = when (this) {
    AccountState.Loading -> "loading"
    AccountState.Welcome -> "welcome"
    is AccountState.DeviceCode -> "device:${auth.verificationUriComplete}"
    is AccountState.NeedsProvider -> "provider:$setupUrl"
    is AccountState.Ready -> "ready"
    is AccountState.Error -> "error:$title:$retryable"
}

private fun actionTag(index: Int): String = when (index) {
    0 -> AccountOnboardingTestTags.PrimaryAction
    1 -> AccountOnboardingTestTags.SecondaryAction
    else -> AccountOnboardingTestTags.TertiaryAction
}

private fun formatCountdown(seconds: Long): String {
    val safeSeconds = seconds.coerceAtLeast(0)
    return String.format(Locale.ROOT, "%d:%02d", safeSeconds / 60, safeSeconds % 60)
}

private fun formatCountdownForAccessibility(seconds: Long): String {
    val safeSeconds = seconds.coerceAtLeast(0)
    val minutes = (safeSeconds / 60).toInt()
    val remainder = (safeSeconds % 60).toInt()
    return listOfNotNull(
        countLabel(minutes, "minute").takeIf { minutes > 0 },
        countLabel(remainder, "second").takeIf { remainder > 0 || minutes == 0 },
    ).joinToString(" ")
}

private fun providerKindLabel(kind: String): String = when (kind.lowercase(Locale.ROOT)) {
    "xtream" -> "Xtream provider"
    "m3u" -> "M3U playlist"
    "stalker" -> "Stalker portal"
    "jellyfin" -> "Jellyfin server"
    "catalog_server" -> "OpenIPTV server"
    else -> "IPTV provider"
}

private const val QR_BITMAP_SIZE = 512
private const val MAX_ACTIONS_PER_TELEVISION_ROW = 2

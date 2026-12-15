package dev.mohamed.openiptv

import android.Manifest
import android.annotation.SuppressLint
import android.app.AppOpsManager
import android.app.PictureInPictureParams
import android.content.ClipData
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Rect
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Process
import android.provider.Settings
import android.util.Rational
import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.core.view.WindowCompat
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.mohamed.openiptv.account.AccountOnboardingLauncher
import dev.mohamed.openiptv.playback.AutoPictureInPictureGate
import dev.mohamed.openiptv.playback.PlaybackRuntime
import dev.mohamed.openiptv.ui.AppUpdateDialogHost
import dev.mohamed.openiptv.ui.AppDeviceClass
import dev.mohamed.openiptv.ui.AppViewModel
import dev.mohamed.openiptv.ui.LivePlayerHardwareAction
import dev.mohamed.openiptv.ui.OpenIptvApp
import dev.mohamed.openiptv.ui.LoadingPane
import dev.mohamed.openiptv.ui.OpenIptvTheme
import dev.mohamed.openiptv.ui.StartupFailurePane
import dev.mohamed.openiptv.ui.StartupState
import dev.mohamed.openiptv.ui.livePlayerHardwareActionFor
import dev.mohamed.openiptv.update.AppRelease
import dev.mohamed.openiptv.update.AppUpdateState
import dev.mohamed.openiptv.update.DownloadedAppUpdate
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : ComponentActivity() {
    private val viewModel: AppViewModel by viewModels { AppViewModel.factory(application) }
    private val appUpdateManager by lazy {
        (application as OpenIptvApplication).container.appUpdateManager
    }
    private val bootstrapState = androidx.compose.runtime.mutableStateOf<StartupState>(StartupState.Loading)
    private var bootstrapJob: Job? = null
    private var accountGateReady = false
    private var inPictureInPicture = androidx.compose.runtime.mutableStateOf(false)
    private var pictureInPictureAvailable = androidx.compose.runtime.mutableStateOf(false)
    private val autoPictureInPictureGate = AutoPictureInPictureGate()
    private val notificationPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { }
    private var updateDownloadJob: Job? = null
    private var pendingUpdateInstall: DownloadedAppUpdate? = null
    private val installPermissionSettings = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) {
        handleInstallPermissionResult()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        installSplashScreen()
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        pictureInPictureAvailable.value = isPictureInPictureAvailable()
        val debugDeviceClassOverride = debugDeviceClassOverride(intent)
        setContent {
            when (val startup = bootstrapState.value) {
                StartupState.Loading -> OpenIptvTheme {
                    Surface(modifier = Modifier.fillMaxSize()) { LoadingPane("Opening library") }
                }
                is StartupState.Failed -> OpenIptvTheme {
                    Surface(modifier = Modifier.fillMaxSize()) {
                        StartupFailurePane(
                            message = startup.message,
                            requestInitialFocus = isTelevisionDevice(),
                            onRetry = ::startBootstrap,
                        )
                    }
                }
                StartupState.Ready -> {
                    val appState by viewModel.state.collectAsStateWithLifecycle()
                    SideEffect {
                        WindowCompat.getInsetsController(window, window.decorView).apply {
                            isAppearanceLightStatusBars = !appState.settings.darkTheme
                            isAppearanceLightNavigationBars = !appState.settings.darkTheme
                        }
                    }
                    OpenIptvApp(
                        viewModel = viewModel,
                        inPictureInPicture = inPictureInPicture.value,
                        pictureInPictureAvailable = pictureInPictureAvailable.value,
                        enterPictureInPicture = ::enterPlayerPictureInPicture,
                        openCurrentExternally = ::openCurrentExternally,
                        requestNotificationPermissionForRecording = ::requestNotificationPermissionForRecording,
                        deviceClassOverride = debugDeviceClassOverride,
                    )
                    AppUpdateDialogHost(
                        manager = appUpdateManager,
                        darkTheme = appState.settings.darkTheme,
                        dynamicColors = appState.settings.dynamicColors,
                        onInstall = ::downloadAndInstallUpdate,
                        onOpenInstallSettings = ::openInstallPermissionSettings,
                        onDismiss = ::dismissAppUpdate,
                    )
                }
            }
        }
        if (isTelevisionDevice()) {
            // Every Compose state paints an opaque full-screen background. On TV GPUs the
            // theme's window background is a redundant full-screen fill under each frame.
            window.setBackgroundDrawable(null)
        }
        startBootstrap()
    }

    private fun startBootstrap() {
        if (bootstrapJob?.isActive == true || bootstrapState.value == StartupState.Ready) return
        bootstrapState.value = StartupState.Loading
        bootstrapJob = lifecycleScope.launch {
            try {
                accountGateReady = withContext(Dispatchers.IO) {
                    val container = (application as OpenIptvApplication).container
                    // Opening an upgraded catalog can migrate many rows. Complete it before
                    // account initialization or ViewModel creation can touch SQLite on main.
                    container.database.writableDatabase
                    // Keep the existing fail-open account behavior for local-only installs.
                    runCatching { container.accountSession.initialize() }.isSuccess
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                bootstrapState.value = StartupState.Failed("Please try again.")
                return@launch
            }
            // Initialization has completed, so this existing gate cannot wait on its account
            // latch or trigger the first database open while the UI thread handles input.
            if (accountGateReady && AccountOnboardingLauncher.maybeLaunch(this@MainActivity, intent)) return@launch
            bootstrapState.value = StartupState.Ready
            handleDebugPlaybackIntent(intent)
            refreshAccountOnForeground()
            appUpdateManager.checkForUpdate()
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (bootstrapState.value != StartupState.Ready) return
        if (accountGateReady && AccountOnboardingLauncher.maybeLaunch(this, intent)) return
        handleDebugPlaybackIntent(intent)
    }

    override fun onStart() {
        super.onStart()
        // Back after a long time away: ask who is watching again, as at launch.
        dev.mohamed.openiptv.ui.ViewerLaunchGate.onForeground()
    }

    override fun onStop() {
        super.onStop()
        if (!isChangingConfigurations) dev.mohamed.openiptv.ui.ViewerLaunchGate.onBackground()
    }

    override fun onResume() {
        super.onResume()
        // Programme times follow the device's 12/24-hour choice, which can change while away.
        dev.mohamed.openiptv.ui.DeviceClock.update(this)
        if (bootstrapState.value == StartupState.Ready) refreshAccountOnForeground()
        pictureInPictureAvailable.value = isPictureInPictureAvailable()
    }

    private fun refreshAccountOnForeground() {
        lifecycleScope.launch(Dispatchers.IO) {
            // Account initialization must stay fail-open for upgraded local-only installations.
            runCatching {
                (application as OpenIptvApplication).container.accountSession.onAppForeground()
            }
            // The Fire TV keeps this process for days; a followed show may have aired since.
            (application as OpenIptvApplication).container.repository.scheduleAiringEpisodesRevalidation()
        }
    }

    override fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean, newConfig: Configuration) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        inPictureInPicture.value = isInPictureInPictureMode
    }

    @SuppressLint("RestrictedApi")
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (handleLivePlayerKey(event)) return true
        return super.dispatchKeyEvent(event)
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (
            autoPictureInPictureGate.shouldEnterOnUserLeave(
                hasActivePlayback = PlaybackRuntime.current.value != null,
                automaticEntryAllowed = !isTelevisionDevice(),
            )
        ) {
            enterPlayerPictureInPicture()
        }
    }

    private fun handleLivePlayerKey(event: KeyEvent): Boolean {
        if (bootstrapState.value != StartupState.Ready) return false
        return when (viewModel.state.value.livePlayerHardwareActionFor(event.keyCode, event.action, event.repeatCount)) {
            LivePlayerHardwareAction.ChannelUp -> {
                viewModel.playAdjacentChannel(1)
                true
            }
            LivePlayerHardwareAction.ChannelDown -> {
                viewModel.playAdjacentChannel(-1)
                true
            }
            LivePlayerHardwareAction.PreviousChannel -> {
                viewModel.playPreviousChannel()
                true
            }
            null -> false
        }
    }

    private fun enterPlayerPictureInPicture() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        if (!isPictureInPictureAvailable() || isInPictureInPictureMode) return
        val builder = PictureInPictureParams.Builder()
            .setAspectRatio(Rational(16, 9))
            .setSourceRectHint(currentWindowBounds())
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            builder
                .setAutoEnterEnabled(!isTelevisionDevice())
                .setSeamlessResizeEnabled(true)
        }
        runCatching { enterPictureInPictureMode(builder.build()) }
    }

    private fun openCurrentExternally(): Boolean {
        autoPictureInPictureGate.suppressNextUserLeave()
        val launched = viewModel.openCurrentExternally()
        if (!launched) autoPictureInPictureGate.clearSuppression()
        return launched
    }

    private fun currentWindowBounds(): Rect {
        val rect = Rect()
        val decorView = window.decorView
        if (!decorView.getGlobalVisibleRect(rect) || rect.isEmpty) {
            rect.set(0, 0, decorView.width, decorView.height)
        }
        return rect
    }

    private fun requestNotificationPermissionForRecording() {
        if (isTelevisionDevice()) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    private fun downloadAndInstallUpdate(release: AppRelease) {
        if (updateDownloadJob?.isActive == true) return
        val job = lifecycleScope.launch {
            val update = appUpdateManager.download(release) ?: return@launch
            continueUpdateInstallation(update)
        }
        updateDownloadJob = job
        job.invokeOnCompletion {
            if (updateDownloadJob === job) updateDownloadJob = null
        }
    }

    private fun continueUpdateInstallation(update: DownloadedAppUpdate) {
        if (canInstallUnknownPackages()) {
            launchPackageInstaller(update)
        } else {
            pendingUpdateInstall = update
            appUpdateManager.requireInstallPermission(update)
        }
    }

    private fun openInstallPermissionSettings() {
        val update = (appUpdateManager.state.value as? AppUpdateState.PermissionRequired)?.update
            ?: pendingUpdateInstall
            ?: return
        if (canInstallUnknownPackages()) {
            pendingUpdateInstall = null
            launchPackageInstaller(update)
            return
        }
        pendingUpdateInstall = update
        val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:$packageName"))
        } else {
            Intent(Settings.ACTION_SECURITY_SETTINGS)
        }
        val launched = runCatching { installPermissionSettings.launch(intent) }.isSuccess ||
            runCatching { installPermissionSettings.launch(Intent(Settings.ACTION_SECURITY_SETTINGS)) }.isSuccess
        if (!launched) {
            pendingUpdateInstall = null
            appUpdateManager.installLaunchFailed(update)
        }
    }

    private fun handleInstallPermissionResult() {
        val update = pendingUpdateInstall ?: return
        if (canInstallUnknownPackages()) {
            pendingUpdateInstall = null
            launchPackageInstaller(update)
        } else {
            appUpdateManager.installPermissionNotGranted(update)
        }
    }

    private fun launchPackageInstaller(update: DownloadedAppUpdate) {
        if (!update.file.isFile) {
            appUpdateManager.installLaunchFailed(update)
            return
        }
        val launched = runCatching {
            val uri = FileProvider.getUriForFile(this, "$packageName.updates", update.file)
            val installIntent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                clipData = ClipData.newRawUri("Open IPTV update", uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(installIntent)
        }.isSuccess
        if (launched) {
            pendingUpdateInstall = null
            appUpdateManager.markInstallLaunched()
        } else {
            pendingUpdateInstall = null
            appUpdateManager.installLaunchFailed(update)
        }
    }

    private fun dismissAppUpdate() {
        val downloadJob = updateDownloadJob
        updateDownloadJob = null
        pendingUpdateInstall = null
        appUpdateManager.dismiss()
        downloadJob?.cancel()
    }

    private fun canInstallUnknownPackages(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.O || packageManager.canRequestPackageInstalls()

    private fun isTelevisionDevice(): Boolean {
        val mode = resources.configuration.uiMode and Configuration.UI_MODE_TYPE_MASK
        return mode == Configuration.UI_MODE_TYPE_TELEVISION ||
            packageManager.hasSystemFeature(PackageManager.FEATURE_LEANBACK)
    }

    @Suppress("DEPRECATION")
    private fun isPictureInPictureAvailable(): Boolean {
        if (
            Build.VERSION.SDK_INT < Build.VERSION_CODES.O ||
            !packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)
        ) {
            return false
        }
        val appOps = getSystemService(AppOpsManager::class.java)
        val mode = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                appOps.unsafeCheckOpNoThrow(
                    AppOpsManager.OPSTR_PICTURE_IN_PICTURE,
                    Process.myUid(),
                    packageName,
                )
            } else {
                @Suppress("DEPRECATION")
                appOps.checkOpNoThrow(
                    AppOpsManager.OPSTR_PICTURE_IN_PICTURE,
                    Process.myUid(),
                    packageName,
                )
            }
        }.getOrDefault(AppOpsManager.MODE_ALLOWED)
        return mode == AppOpsManager.MODE_ALLOWED || mode == AppOpsManager.MODE_DEFAULT
    }

    private fun handleDebugPlaybackIntent(intent: Intent?) {
        if (!BuildConfig.DEBUG) return
        val mediaId = intent?.getStringExtra(EXTRA_MEDIA_ID)?.trim().orEmpty()
        if (mediaId.isBlank()) return
        when (intent?.action) {
            ACTION_DEBUG_PLAY_MEDIA -> viewModel.requestPlayAfterInitialization(mediaId)
            // Emulator review and timing: open a known title's Details without remote navigation.
            ACTION_DEBUG_OPEN_DETAILS -> viewModel.openDetailsAfterInitialization(mediaId)
        }
    }

    private fun debugDeviceClassOverride(intent: Intent?): AppDeviceClass? {
        if (!BuildConfig.DEBUG) return null
        return when (intent?.getStringExtra(EXTRA_DEBUG_DEVICE_CLASS)?.trim()?.lowercase()) {
            DEBUG_DEVICE_CLASS_TELEVISION -> AppDeviceClass.Television
            else -> null
        }
    }

    companion object {
        const val ACTION_DEBUG_PLAY_MEDIA = "dev.mohamed.openiptv.DEBUG_PLAY_MEDIA"
        const val ACTION_DEBUG_OPEN_DETAILS = "dev.mohamed.openiptv.DEBUG_OPEN_DETAILS"
        const val EXTRA_MEDIA_ID = "media_id"
        const val EXTRA_DEBUG_DEVICE_CLASS = "debug_device_class"
        const val DEBUG_DEVICE_CLASS_TELEVISION = "television"
    }
}

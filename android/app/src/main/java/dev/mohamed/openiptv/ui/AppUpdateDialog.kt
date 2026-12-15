package dev.mohamed.openiptv.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.mohamed.openiptv.update.AppRelease
import dev.mohamed.openiptv.update.AppUpdateManager
import dev.mohamed.openiptv.update.AppUpdateState
import dev.mohamed.openiptv.update.formatAppReleaseSize

internal object AppUpdateTestTags {
    const val Dialog = "app-update-dialog"
    const val Confirm = "app-update-confirm"
    const val Dismiss = "app-update-dismiss"
    const val Progress = "app-update-progress"
}

@Composable
internal fun AppUpdateDialogHost(
    manager: AppUpdateManager,
    darkTheme: Boolean,
    dynamicColors: Boolean,
    onInstall: (AppRelease) -> Unit,
    onOpenInstallSettings: () -> Unit,
    onDismiss: () -> Unit,
) {
    val state by manager.state.collectAsStateWithLifecycle()
    if (state == AppUpdateState.Idle) return
    OpenIptvTheme(darkTheme = darkTheme, dynamic = dynamicColors) {
        AppUpdateDialog(
            state = state,
            onInstall = onInstall,
            onOpenInstallSettings = onOpenInstallSettings,
            onDismiss = onDismiss,
        )
    }
}

@Composable
private fun AppUpdateDialog(
    state: AppUpdateState,
    onInstall: (AppRelease) -> Unit,
    onOpenInstallSettings: () -> Unit,
    onDismiss: () -> Unit,
) {
    val primaryFocusRequester = remember { FocusRequester() }
    val focusKey = when (state) {
        AppUpdateState.Idle -> "idle"
        is AppUpdateState.Available -> "available-${state.release.versionCode}"
        is AppUpdateState.Downloading -> "downloading-${state.release.versionCode}"
        is AppUpdateState.PermissionRequired -> "permission-${state.update.release.versionCode}"
        is AppUpdateState.Failed -> "failed-${state.release.versionCode}"
    }
    LaunchedEffect(focusKey) {
        withFrameNanos { }
        runCatching { primaryFocusRequester.requestFocus() }
    }

    val title = when (state) {
        AppUpdateState.Idle -> ""
        is AppUpdateState.Available -> "Update available"
        is AppUpdateState.Downloading -> "Downloading update"
        is AppUpdateState.PermissionRequired -> "Allow app updates"
        is AppUpdateState.Failed -> "Update not installed"
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        modifier = Modifier.testTag(AppUpdateTestTags.Dialog),
        title = {
            Text(title, fontWeight = FontWeight.SemiBold)
        },
        text = {
            when (state) {
                AppUpdateState.Idle -> Unit
                is AppUpdateState.Available -> {
                    Text(
                        "Open IPTV ${state.release.versionName} is available " +
                            "(${formatAppReleaseSize(state.release.apkSize)}). " +
                            "Download it now? Android will ask you to confirm the installation.",
                    )
                }
                is AppUpdateState.Downloading -> {
                    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Text("Downloading Open IPTV ${state.release.versionName}…")
                        MediaProgressBar(
                            progress = state.progressPercent / 100f,
                            modifier = Modifier.fillMaxWidth().height(4.dp).testTag(AppUpdateTestTags.Progress),
                            trackColor = MaterialTheme.colorScheme.onSurface.copy(alpha = .16f),
                        )
                        Text(
                            "${state.progressPercent}%",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                is AppUpdateState.PermissionRequired -> {
                    Text(
                        "Android needs permission to install updates from Open IPTV. " +
                            "Open system settings, enable “Allow from this source,” then return.",
                    )
                }
                is AppUpdateState.Failed -> Text(state.message)
            }
        },
        confirmButton = {
            when (state) {
                AppUpdateState.Idle -> Unit
                is AppUpdateState.Available -> {
                    FilledTonalButton(
                        onClick = { onInstall(state.release) },
                        modifier = Modifier.focusRequester(primaryFocusRequester).testTag(AppUpdateTestTags.Confirm),
                    ) {
                        Text("Install update")
                    }
                }
                is AppUpdateState.Downloading -> {
                    TextButton(
                        onClick = onDismiss,
                        modifier = Modifier.focusRequester(primaryFocusRequester).testTag(AppUpdateTestTags.Confirm),
                    ) {
                        Text("Cancel")
                    }
                }
                is AppUpdateState.PermissionRequired -> {
                    FilledTonalButton(
                        onClick = onOpenInstallSettings,
                        modifier = Modifier.focusRequester(primaryFocusRequester).testTag(AppUpdateTestTags.Confirm),
                    ) {
                        Text("Open settings")
                    }
                }
                is AppUpdateState.Failed -> {
                    FilledTonalButton(
                        onClick = { onInstall(state.release) },
                        modifier = Modifier.focusRequester(primaryFocusRequester).testTag(AppUpdateTestTags.Confirm),
                    ) {
                        Text("Try again")
                    }
                }
            }
        },
        dismissButton = {
            if (state !is AppUpdateState.Downloading && state != AppUpdateState.Idle) {
                TextButton(onClick = onDismiss, modifier = Modifier.testTag(AppUpdateTestTags.Dismiss)) {
                    Text("Not now")
                }
            }
        },
    )
}

package dev.mohamed.openiptv.ui

import android.os.SystemClock
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.mohamed.openiptv.account.AccountSession
import dev.mohamed.openiptv.account.MAX_VIEWER_NAME_CHARS
import dev.mohamed.openiptv.account.MAX_VIEWER_PROFILES
import dev.mohamed.openiptv.account.ViewerProfile
import dev.mohamed.openiptv.account.ViewerProfilesState
import dev.mohamed.openiptv.account.normalizedViewerName
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import androidx.compose.runtime.DisposableEffect

internal object ViewerProfileTestTags {
    const val Dialog = "viewer_profiles_dialog"
    const val TopBarAction = "viewer_profiles_top_bar_action"
    const val SettingsStatus = "viewer_profiles_settings_status"
    const val SettingsAction = "viewer_profiles_settings_action"
    const val Add = "viewer_profiles_add"
    const val Manage = "viewer_profiles_manage"
    const val NameField = "viewer_profiles_name"
    const val KidsToggle = "viewer_profiles_kids"
    const val Save = "viewer_profiles_save"
    const val Remove = "viewer_profiles_remove"
    const val Message = "viewer_profiles_message"
    const val Switching = "viewer_profiles_switching"
    fun tile(id: String) = "viewer_profiles_tile_$id"
}

/** The application account session, or null where the account feature is unavailable. */
@Composable
internal fun rememberViewerSession(): AccountSession? {
    val appContext = LocalContext.current.applicationContext
    return remember(appContext) { runCatching { AccountSession.get(appContext) }.getOrNull() }
}

@Composable
internal fun collectViewerState(session: AccountSession?): ViewerProfilesState =
    if (session == null) {
        ViewerProfilesState()
    } else {
        session.viewers.collectAsStateWithLifecycle().value
    }

internal fun ViewerProfile.displayLabel(): String = if (isKids) "$name (Kids)" else name

/** Main keeps the brand colour; other viewers get a stable colour from their id. */
private val ViewerAvatarColors = listOf(
    Color(0xFF1F7A63),
    Color(0xFF3B5BA0),
    Color(0xFF8A4A9C),
    Color(0xFFB0553B),
    Color(0xFF9A7A22),
    Color(0xFF2F7896),
    Color(0xFF9C3F63),
    Color(0xFF5C7A34),
)

internal fun ViewerProfile.avatarColor(): Color =
    if (isDefault) {
        ViewerAvatarColors.first()
    } else {
        ViewerAvatarColors[1 + Math.floorMod(id.hashCode(), ViewerAvatarColors.size - 1)]
    }

private fun avatarInitial(name: String): String =
    name.trim().firstOrNull()?.uppercaseChar()?.toString() ?: "?"

/** A viewer's square avatar: their colour and initial, as on the picker. */
@Composable
internal fun ViewerAvatar(profile: ViewerProfile, size: Dp, modifier: Modifier = Modifier) {
    ViewerAvatarFace(profile.avatarColor(), avatarInitial(profile.name), size, modifier)
}

@Composable
private fun ViewerAvatarFace(color: Color, initial: String, size: Dp, modifier: Modifier = Modifier) {
    Box(
        modifier
            .size(size)
            .background(color, RoundedCornerShape(size * .14f)),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            initial,
            color = Color.White,
            fontWeight = FontWeight.Bold,
            fontSize = (size.value * .46f).sp,
            maxLines = 1,
        )
    }
}

private sealed interface ViewerPickerMode {
    data object Pick : ViewerPickerMode
    data object Manage : ViewerPickerMode
    data object Add : ViewerPickerMode
    data class Edit(val profile: ViewerProfile) : ViewerPickerMode
    data class Switching(val target: ViewerProfile, val startedAt: Long, val boundaryEpoch: Long) : ViewerPickerMode
}

/**
 * Full-screen "Who's watching?" picker. Choosing a viewer keeps this screen up, showing only
 * that viewer, until the switch has been applied; the app then opens Home for them. Rare
 * actions (add, rename, remove) live under Manage viewers.
 */
@Composable
internal fun ViewerProfilesDialog(
    session: AccountSession,
    onDismiss: () -> Unit,
    onSwitched: () -> Unit = {},
    /** The app's personalization boundary; it advances once the switch reaches the UI. */
    boundaryEpoch: Long = 0L,
    /** Whether Home has rows to show; null when the caller does not wait for Home. */
    homeReady: Boolean? = null,
) {
    val state by session.viewers.collectAsStateWithLifecycle()
    var mode by remember { mutableStateOf<ViewerPickerMode>(ViewerPickerMode.Pick) }
    var confirmDelete by remember { mutableStateOf<ViewerProfile?>(null) }
    val television = LocalAppDeviceClass.current.isTelevision
    val latestOnSwitched by rememberUpdatedState(onSwitched)
    val latestOnDismiss by rememberUpdatedState(onDismiss)
    LaunchedEffect(session) {
        session.clearViewerMessage()
        session.refreshViewers()
    }
    val switching = mode as? ViewerPickerMode.Switching
    var applied by remember { mutableStateOf<ViewerPickerMode.Switching?>(null) }
    LaunchedEffect(switching, state.active.id, state.busy, state.message) {
        val target = switching?.target ?: return@LaunchedEffect
        when {
            state.active.id == target.id && !state.busy -> if (applied != switching) {
                // Open Home behind this screen at once, so it loads while the avatar shows.
                applied = switching
                latestOnSwitched()
            }
            !state.busy && state.message != null -> mode = ViewerPickerMode.Pick
        }
    }
    val latestBoundaryEpoch by rememberUpdatedState(boundaryEpoch)
    val latestHomeReady by rememberUpdatedState(homeReady)
    LaunchedEffect(applied) {
        val done = applied ?: return@LaunchedEffect
        // Like a streaming app, keep the avatar up until the new viewer's Home has rows, so
        // neither the previous viewer's screen nor an empty loading page shows in between.
        if (latestHomeReady != null) {
            withTimeoutOrNull(MAX_SWITCH_HOLD_MS) {
                snapshotFlow { latestBoundaryEpoch > done.boundaryEpoch && latestHomeReady == true }.first { it }
            }
        }
        val shown = SystemClock.uptimeMillis() - done.startedAt
        if (shown < MIN_SWITCH_DISPLAY_MS) delay(MIN_SWITCH_DISPLAY_MS - shown)
        latestOnDismiss()
    }
    Dialog(
        onDismissRequest = {
            mode = when (mode) {
                is ViewerPickerMode.Switching -> mode
                ViewerPickerMode.Pick -> {
                    onDismiss()
                    mode
                }
                ViewerPickerMode.Manage -> ViewerPickerMode.Pick
                ViewerPickerMode.Add, is ViewerPickerMode.Edit -> ViewerPickerMode.Manage
            }
        },
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
    ) {
        Surface(
            color = MaterialTheme.colorScheme.background,
            modifier = Modifier
                .fillMaxSize()
                .testTag(ViewerProfileTestTags.Dialog),
        ) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                when (val current = mode) {
                    ViewerPickerMode.Pick, ViewerPickerMode.Manage -> ViewerPicker(
                        state = state,
                        managing = current == ViewerPickerMode.Manage,
                        television = television,
                        onChoose = { profile ->
                            if (current == ViewerPickerMode.Manage) {
                                mode = ViewerPickerMode.Edit(profile)
                            } else if (profile.id == state.active.id) {
                                onDismiss()
                            } else {
                                session.clearViewerMessage()
                                mode = ViewerPickerMode.Switching(profile, SystemClock.uptimeMillis(), boundaryEpoch)
                                session.selectViewer(profile)
                            }
                        },
                        onAdd = { mode = ViewerPickerMode.Add },
                        onToggleManage = {
                            session.clearViewerMessage()
                            mode = if (current == ViewerPickerMode.Manage) ViewerPickerMode.Pick else ViewerPickerMode.Manage
                        },
                    )
                    is ViewerPickerMode.Switching -> ViewerSwitching(current.target, television)
                    ViewerPickerMode.Add, is ViewerPickerMode.Edit -> ViewerEditor(
                        profile = (current as? ViewerPickerMode.Edit)?.profile,
                        busy = state.busy,
                        television = television,
                        onCancel = { mode = ViewerPickerMode.Manage },
                        onSave = { name, kids ->
                            val editing = (current as? ViewerPickerMode.Edit)?.profile
                            if (editing == null) {
                                session.createViewer(name, kids)
                            } else if (name != editing.name) {
                                session.renameViewer(editing, name)
                            }
                            mode = ViewerPickerMode.Manage
                        },
                        onRemove = { confirmDelete = it },
                    )
                }
            }
        }
        confirmDelete?.let { profile ->
            AlertDialog(
                onDismissRequest = { confirmDelete = null },
                title = { Text("Remove ${profile.name}?") },
                text = { Text("Their history, My list and recommendations are deleted. Other viewers keep theirs.") },
                confirmButton = {
                    Button(
                        onClick = {
                            session.deleteViewer(profile)
                            confirmDelete = null
                            mode = ViewerPickerMode.Manage
                        },
                        colors = ButtonDefaults.buttonColors(
                            containerColor = MaterialTheme.colorScheme.error,
                            contentColor = MaterialTheme.colorScheme.onError,
                        ),
                    ) { Text("Remove") }
                },
                dismissButton = { TextButton(onClick = { confirmDelete = null }) { Text("Cancel") } },
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ViewerPicker(
    state: ViewerProfilesState,
    managing: Boolean,
    television: Boolean,
    onChoose: (ViewerProfile) -> Unit,
    onAdd: () -> Unit,
    onToggleManage: () -> Unit,
) {
    val tileSize = if (television) 132.dp else 96.dp
    val firstFocus = remember { FocusRequester() }
    val profiles = state.displayed
    val full = profiles.size >= MAX_VIEWER_PROFILES
    LaunchedEffect(managing) {
        // The dialog window attaches after composition; start the remote on the current viewer.
        delay(60)
        runCatching { firstFocus.requestFocus() }
    }
    Column(
        Modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = if (television) 64.dp else 24.dp, vertical = 32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            if (managing) "Manage viewers" else "Who's watching?",
            style = if (television) MaterialTheme.typography.displaySmall else MaterialTheme.typography.headlineMedium,
            fontWeight = FontWeight.SemiBold,
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(if (television) 48.dp else 32.dp))
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(if (television) 40.dp else 24.dp, Alignment.CenterHorizontally),
            verticalArrangement = Arrangement.spacedBy(28.dp),
            modifier = Modifier.fillMaxWidth(),
        ) {
            profiles.forEach { profile ->
                val active = profile.id == state.active.id
                ViewerTile(
                    label = profile.name,
                    detail = "Kids".takeIf { profile.isKids },
                    size = tileSize,
                    television = television,
                    editing = managing,
                    enabled = !state.busy,
                    description = buildString {
                        append(profile.displayLabel())
                        if (active) append(", watching now")
                        if (managing) append(", edit")
                    },
                    modifier = Modifier
                        .then(if (active) Modifier.focusRequester(firstFocus) else Modifier)
                        .testTag(ViewerProfileTestTags.tile(profile.id)),
                    onClick = { onChoose(profile) },
                ) {
                    ViewerAvatar(profile, tileSize)
                }
            }
            if (!full) {
                ViewerTile(
                    label = "Add viewer",
                    detail = null,
                    size = tileSize,
                    television = television,
                    editing = false,
                    enabled = !state.busy,
                    description = "Add viewer",
                    modifier = Modifier.testTag(ViewerProfileTestTags.Add),
                    onClick = onAdd,
                ) {
                    Box(
                        Modifier
                            .size(tileSize)
                            .border(2.dp, MaterialTheme.colorScheme.outline, RoundedCornerShape(tileSize * .14f)),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            Icons.Rounded.Add,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(tileSize * .4f),
                        )
                    }
                }
            }
        }
        val message = state.message
        if (message != null) {
            Spacer(Modifier.height(24.dp))
            Text(
                message,
                color = MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.bodyLarge,
                textAlign = TextAlign.Center,
                modifier = Modifier
                    .widthIn(max = 640.dp)
                    .semantics { liveRegion = LiveRegionMode.Polite }
                    .testTag(ViewerProfileTestTags.Message),
            )
        } else if (state.loading && state.profiles.isEmpty()) {
            Spacer(Modifier.height(24.dp))
            CircularProgressIndicator(Modifier.size(28.dp), strokeWidth = 3.dp)
        }
        Spacer(Modifier.height(if (television) 56.dp else 36.dp))
        OutlinedButton(
            onClick = onToggleManage,
            modifier = Modifier
                .heightIn(min = 48.dp)
                .televisionActionFocusOutline()
                .testTag(ViewerProfileTestTags.Manage),
        ) {
            if (!managing) {
                Icon(Icons.Rounded.Edit, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
            }
            Text(if (managing) "Done" else "Manage viewers")
        }
    }
}

/** One picker tile; on TV the focused tile grows and gains a light ring, as launchers do. */
@Composable
private fun ViewerTile(
    label: String,
    detail: String?,
    size: Dp,
    television: Boolean,
    editing: Boolean,
    enabled: Boolean,
    description: String,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
    face: @Composable () -> Unit,
) {
    var focused by remember { mutableStateOf(false) }
    val scale by animateFloatAsState(
        targetValue = if (focused && television) 1.08f else 1f,
        animationSpec = tween(durationMillis = 140),
        label = "viewer-tile-scale",
    )
    val interactionSource = remember { MutableInteractionSource() }
    val shape = RoundedCornerShape(size * .14f)
    Column(
        modifier = modifier
            .width(size + 24.dp)
            .onFocusChanged { focused = it.isFocused }
            .semantics(mergeDescendants = true) { contentDescription = description }
            .clickable(
                interactionSource = interactionSource,
                indication = null,
                enabled = enabled,
                role = Role.Button,
                onClick = onClick,
            ),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(
            Modifier
                .graphicsLayer {
                    scaleX = scale
                    scaleY = scale
                }
                .border(
                    width = 3.dp,
                    color = if (focused) MaterialTheme.colorScheme.onSurface else Color.Transparent,
                    shape = shape,
                )
                .padding(5.dp),
            contentAlignment = Alignment.Center,
        ) {
            face()
            if (editing) {
                Box(
                    Modifier
                        .size(size)
                        .background(Color.Black.copy(alpha = .45f), shape),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(Icons.Rounded.Edit, contentDescription = null, tint = Color.White, modifier = Modifier.size(size * .3f))
                }
            }
        }
        Spacer(Modifier.height(14.dp))
        Text(
            label,
            style = if (television) MaterialTheme.typography.titleMedium else MaterialTheme.typography.titleSmall,
            color = if (focused || !television) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
            fontWeight = if (focused) FontWeight.SemiBold else FontWeight.Normal,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.Center,
        )
        if (detail != null) {
            Text(
                detail,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.tertiary,
                maxLines = 1,
            )
        }
    }
}

/** Shown from the choice until the app has switched; hides the reload behind it. */
@Composable
private fun ViewerSwitching(target: ViewerProfile, television: Boolean) {
    val size = if (television) 156.dp else 112.dp
    Column(
        Modifier
            .semantics(mergeDescendants = true) { stateDescription = "Switching to ${target.displayLabel()}" }
            .testTag(ViewerProfileTestTags.Switching),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        ViewerAvatar(target, size)
        Spacer(Modifier.height(20.dp))
        Text(
            target.name,
            style = if (television) MaterialTheme.typography.headlineMedium else MaterialTheme.typography.headlineSmall,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Spacer(Modifier.height(28.dp))
        CircularProgressIndicator(Modifier.size(32.dp), strokeWidth = 3.dp)
    }
}

@Composable
private fun ViewerEditor(
    profile: ViewerProfile?,
    busy: Boolean,
    television: Boolean,
    onCancel: () -> Unit,
    onSave: (name: String, kids: Boolean) -> Unit,
    onRemove: (ViewerProfile) -> Unit,
) {
    var name by remember(profile) { mutableStateOf(profile?.name.orEmpty()) }
    var kids by remember(profile) { mutableStateOf(false) }
    val nameFocus = remember { FocusRequester() }
    LaunchedEffect(profile) {
        delay(60)
        runCatching { nameFocus.requestFocus() }
    }
    val valid = normalizedViewerName(name) != null
    val actionModifier = Modifier.heightIn(min = 48.dp).televisionActionFocusOutline()
    val previewColor = profile?.avatarColor() ?: ViewerAvatarColors[1]
    Column(
        Modifier
            .widthIn(max = 520.dp)
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 24.dp, vertical = 32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            if (profile == null) "Add viewer" else "Edit viewer",
            style = if (television) MaterialTheme.typography.headlineLarge else MaterialTheme.typography.headlineSmall,
            fontWeight = FontWeight.SemiBold,
        )
        Spacer(Modifier.height(28.dp))
        ViewerAvatarFace(previewColor, avatarInitial(name), if (television) 112.dp else 88.dp)
        Spacer(Modifier.height(28.dp))
        OutlinedTextField(
            value = name,
            onValueChange = { name = it.take(MAX_VIEWER_NAME_CHARS + 8) },
            label = { Text("Name") },
            singleLine = true,
            isError = name.isNotEmpty() && !valid,
            supportingText = if (name.isNotEmpty() && !valid) {
                { Text("Use 1 to $MAX_VIEWER_NAME_CHARS characters.") }
            } else {
                null
            },
            keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Words, imeAction = ImeAction.Done),
            modifier = Modifier
                .fillMaxWidth()
                .focusRequester(nameFocus)
                .testTag(ViewerProfileTestTags.NameField),
        )
        if (profile == null) {
            Spacer(Modifier.height(16.dp))
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Column(Modifier.weight(1f)) {
                    Text("Kids", style = MaterialTheme.typography.titleMedium)
                    Text(
                        "Recommends family titles. Not a parental lock.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(
                    checked = kids,
                    onCheckedChange = { kids = it },
                    modifier = Modifier.testTag(ViewerProfileTestTags.KidsToggle),
                )
            }
        }
        Spacer(Modifier.height(28.dp))
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterHorizontally),
        ) {
            OutlinedButton(onClick = onCancel, modifier = actionModifier) { Text("Cancel") }
            Button(
                onClick = { normalizedViewerName(name)?.let { onSave(it, kids) } },
                enabled = valid && !busy,
                modifier = actionModifier.testTag(ViewerProfileTestTags.Save),
            ) { Text(if (profile == null) "Add" else "Save") }
        }
        if (profile != null && !profile.isDefault) {
            Spacer(Modifier.height(20.dp))
            TextButton(
                onClick = { onRemove(profile) },
                enabled = !busy,
                modifier = actionModifier.testTag(ViewerProfileTestTags.Remove),
            ) { Text("Remove viewer", color = MaterialTheme.colorScheme.error) }
        }
    }
}

private const val MIN_SWITCH_DISPLAY_MS = 450L
private const val MAX_SWITCH_HOLD_MS = 4_000L

/** The personalization boundary whose TV Home last drew shelves; TV prepares rows off-thread. */
internal object HomeShelvesSignal {
    private val _renderedEpoch = MutableStateFlow(-1L)
    val renderedEpoch: StateFlow<Long> = _renderedEpoch.asStateFlow()

    fun rendered(boundaryEpoch: Long) {
        _renderedEpoch.value = boundaryEpoch
    }
}

/** Home has something for the viewer to land on. */
@Composable
internal fun rememberViewerHomeReady(state: AppUiState, television: Boolean): Boolean {
    val rendered by HomeShelvesSignal.renderedEpoch.collectAsStateWithLifecycle()
    if (state.route != AppRoute.Home) return false
    return if (television) {
        rendered == state.accountBoundaryEpoch
    } else {
        state.homeRows.isNotEmpty() || state.continuationFeed.sections.isNotEmpty()
    }
}

/**
 * When the app should ask "Who's watching?": once per app start, and again after it has been
 * away for a long time, as streaming apps do. The question is only asked when it is asked
 * promptly; it never pops up later over browsing.
 */
internal object ViewerLaunchGate {
    private val _pending = MutableStateFlow(true)
    val pending: StateFlow<Boolean> = _pending.asStateFlow()
    private var backgroundedAt = 0L

    fun onBackground() {
        backgroundedAt = SystemClock.elapsedRealtime()
    }

    fun onForeground() {
        val away = backgroundedAt.takeIf { it > 0L }?.let { SystemClock.elapsedRealtime() - it } ?: 0L
        backgroundedAt = 0L
        if (away >= LONG_AWAY_MS) _pending.value = true
    }

    fun consume() {
        _pending.value = false
    }

    private const val LONG_AWAY_MS = 2L * 60L * 60L * 1_000L
}

/** Shows the picker at launch when this account's household has more than one viewer. */
@Composable
internal fun LaunchViewerPicker(
    route: AppRoute,
    boundaryEpoch: Long,
    homeReady: Boolean,
    onSwitched: () -> Unit,
) {
    val session = rememberViewerSession() ?: return
    val pending by ViewerLaunchGate.pending.collectAsStateWithLifecycle()
    var visible by remember { mutableStateOf(false) }
    val latestRoute by rememberUpdatedState(route)
    LaunchedEffect(pending) {
        if (!pending) return@LaunchedEffect
        // The last known household is restored with the account, so this normally answers at
        // once; a first launch after sign-in waits briefly for the server's list.
        if (session.viewers.value.profiles.isEmpty()) session.refreshViewers()
        val household = withTimeoutOrNull(LAUNCH_PICKER_WAIT_MS) {
            session.viewers.first { it.available && it.profiles.isNotEmpty() }
        }
        ViewerLaunchGate.consume()
        val playing = latestRoute == AppRoute.Player || latestRoute == AppRoute.MultiView
        if (household != null && household.profiles.size > 1 && !playing) visible = true
    }
    if (visible) {
        val onModalActiveChange = LocalRouteModalActive.current
        DisposableEffect(Unit) {
            onModalActiveChange(true)
            onDispose { onModalActiveChange(false) }
        }
        ViewerProfilesDialog(
            session,
            onDismiss = { visible = false },
            onSwitched = onSwitched,
            boundaryEpoch = boundaryEpoch,
            homeReady = homeReady,
        )
    }
}

private const val LAUNCH_PICKER_WAIT_MS = 2_500L

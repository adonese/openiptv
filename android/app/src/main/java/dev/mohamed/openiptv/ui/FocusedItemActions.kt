package dev.mohamed.openiptv.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusState
import androidx.compose.ui.focus.onFocusChanged

/**
 * The item actions of the card that has focus, so the remote's Menu key opens what a long press
 * opens (remove from Continue watching, hide a channel, other channels for a match…). A long press
 * is undiscoverable on a TV remote; Menu is the key people try. With no such card focused, Menu
 * keeps its old job of moving focus to the tab bar.
 */
internal object FocusedItemActions {
    private var owner: Any? = null
    private var action: (() -> Unit)? = null

    fun focused(owner: Any, action: () -> Unit) {
        this.owner = owner
        this.action = action
    }

    fun released(owner: Any) {
        if (this.owner === owner) {
            this.owner = null
            action = null
        }
    }

    /** Opens the focused card's actions; false when no focused card has any. */
    fun open(): Boolean {
        val current = action ?: return false
        current()
        return true
    }

    internal fun clearForTest() {
        owner = null
        action = null
    }
}

/** Lets Menu open [itemActions] while this element has focus. A null action changes nothing. */
@Composable
internal fun Modifier.menuKeyOpens(itemActions: (() -> Unit)?): Modifier {
    if (itemActions == null) return this
    val owner = remember { Any() }
    val latest by rememberUpdatedState(itemActions)
    DisposableEffect(owner) { onDispose { FocusedItemActions.released(owner) } }
    val onFocus = remember(owner) {
        { state: FocusState ->
            if (state.isFocused) FocusedItemActions.focused(owner) { latest() } else FocusedItemActions.released(owner)
        }
    }
    return onFocusChanged(onFocus)
}

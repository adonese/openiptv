package dev.mohamed.openiptv.ui

import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AlertDialogDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.error
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp

internal object PinDialogTestTags {
    const val Input = "pin-dialog-input"
    const val Confirm = "pin-dialog-confirm"
    const val Cancel = "pin-dialog-cancel"
}

@Composable
internal fun PinEntryDialog(
    title: String,
    label: String,
    confirmText: String,
    onConfirm: (String) -> Unit,
    onDismiss: () -> Unit,
    confirmEnabled: (String) -> Boolean = { it.length in 4..8 },
    submitting: Boolean = false,
    errorMessage: String? = null,
) {
    var pin by remember(title, label) { mutableStateOf("") }
    val focusRequester = remember { FocusRequester() }
    val television = LocalAppDeviceClass.current.isTelevision
    val actionModifier = if (television) Modifier.heightIn(min = 48.dp) else Modifier
    val busy by rememberUpdatedState(submitting)
    val confirm by rememberUpdatedState(onConfirm)
    // Dialog content has its own Android ComposeView; keep the caller's text scale.
    val dialogDensity = LocalDensity.current
    RouteModalActiveEffect()
    fun submit() {
        if (!busy && confirmEnabled(pin)) confirm(pin)
    }

    LaunchedEffect(submitting, errorMessage, title, label) {
        if (!submitting) repeat(3) {
            androidx.compose.runtime.withFrameNanos { }
            if (runCatching { focusRequester.requestFocus() }.getOrDefault(false)) return@LaunchedEffect
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = if (television) MaterialTheme.colorScheme.surface else AlertDialogDefaults.containerColor,
        modifier = Modifier.consumeTvModalEscapingKeys(onBack = onDismiss),
        title = { CompositionLocalProvider(LocalDensity provides dialogDensity) { Text(title) } },
        text = {
            CompositionLocalProvider(LocalDensity provides dialogDensity) {
                OutlinedTextField(
                    value = pin,
                    onValueChange = { pin = it.filter(Char::isDigit).take(8) },
                    modifier = Modifier.focusRequester(focusRequester).testTag(PinDialogTestTags.Input)
                        .semantics { errorMessage?.let { error(it) } },
                    label = { Text(label) },
                    enabled = !submitting,
                    isError = errorMessage != null,
                    supportingText = errorMessage?.let { message -> ({ Text(message) }) },
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(
                        keyboardType = KeyboardType.NumberPassword,
                        imeAction = ImeAction.Done,
                    ),
                    keyboardActions = KeyboardActions(onDone = { submit() }),
                    singleLine = true,
                )
            }
        },
        confirmButton = {
            CompositionLocalProvider(LocalDensity provides dialogDensity) {
                TextButton(
                    enabled = !submitting && confirmEnabled(pin),
                    onClick = ::submit,
                    modifier = actionModifier.televisionActionFocusOutline().testTag(PinDialogTestTags.Confirm),
                ) {
                    Text(if (submitting) "Checking…" else confirmText)
                }
            }
        },
        dismissButton = {
            CompositionLocalProvider(LocalDensity provides dialogDensity) {
                // Back already closes the dialog while a PIN is checked; Cancel does the same.
                TextButton(
                    onClick = onDismiss,
                    modifier = actionModifier.televisionActionFocusOutline().testTag(PinDialogTestTags.Cancel),
                ) {
                    Text("Cancel")
                }
            }
        },
    )
}

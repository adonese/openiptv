package dev.mohamed.openiptv.ui

/** Keep asynchronous PIN operations injectable without changing the dialog's production flow. */
internal data class SettingsPinOperations(
    val hasPin: () -> Boolean,
    val verify: (String, (Boolean) -> Unit) -> Unit,
    val save: (String?, String, (Boolean) -> Unit) -> Unit,
    val remove: (String, (Boolean) -> Unit) -> Unit,
)

internal fun AppViewModel.settingsPinOperations() = SettingsPinOperations(
    hasPin = ::hasParentalPin,
    verify = ::verifyCurrentParentalPin,
    save = ::setParentalPin,
    remove = ::clearParentalPin,
)

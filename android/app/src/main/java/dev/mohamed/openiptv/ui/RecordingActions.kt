package dev.mohamed.openiptv.ui

internal fun runRecordingAction(onRecordIntent: () -> Unit, record: () -> Unit) {
    onRecordIntent()
    record()
}

package dev.mohamed.openiptv.subtitle

import java.util.Locale
import org.json.JSONObject

/** Encodes only semantic subtitle fields accepted by the account API contract. */
internal fun SubtitlePreference.toAccountSelectionJson(): JSONObject {
    require(isAccountSyncable()) { "Subtitle preference cannot be synchronized safely" }
    return JSONObject()
        .put("kind", kind.name)
        .apply {
            if (kind == SubtitlePreferenceKind.EMBEDDED) {
                val descriptor = checkNotNull(track).normalized()
                put(
                    "embedded",
                    JSONObject().apply {
                        descriptor.trackId.takeIf(String::isNotBlank)?.let { put("track_id", it) }
                        descriptor.language.takeIf(String::isNotBlank)?.let { put("language", it) }
                        descriptor.label.takeIf(String::isNotBlank)?.let { put("label", it) }
                        descriptor.mimeType.takeIf(String::isNotBlank)?.let { put("mime_type", it) }
                        descriptor.roleFlags.takeIf { it != 0 }?.let { put("role_flags", it) }
                        descriptor.selectionFlags.takeIf { it != 0 }?.let { put("selection_flags", it) }
                        descriptor.accessibilityChannel.takeIf { it in 1..65_535 }
                            ?.let { put("accessibility_channel", it) }
                    },
                )
            }
            if (kind == SubtitlePreferenceKind.OPEN_SUBTITLES) {
                put(
                    "open_subtitles",
                    JSONObject()
                        .put("subtitle_id", resultId)
                        .put("file_id", fileId)
                        .put("language", language)
                        .apply { label.takeIf(String::isNotBlank)?.let { put("label", it) } }
                        .put("format", checkNotNull(format).name.lowercase(Locale.ROOT)),
                )
            }
        }
}

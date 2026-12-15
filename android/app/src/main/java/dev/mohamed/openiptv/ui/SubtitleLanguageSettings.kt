package dev.mohamed.openiptv.ui

import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import dev.mohamed.openiptv.data.AppSettings
import dev.mohamed.openiptv.data.MAX_QUICK_SUBTITLE_LANGUAGES
import dev.mohamed.openiptv.data.SubtitleLanguage
import dev.mohamed.openiptv.data.quickSubtitleLanguages

/** Which further languages the player offers one press away, after the preferred one, and translates into. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun SubtitleExtraLanguagesSetting(
    settings: AppSettings,
    onChange: (List<SubtitleLanguage>) -> Unit,
) {
    val title = "Also offer in the player"
    val offered = settings.quickSubtitleLanguages()
    val choices = SubtitleLanguage.entries.filter { it != SubtitleLanguage.ALL && it != settings.subtitleLanguage }
    val description = "Player controls show Off · " + offered.joinToString(" · ") { it.label } +
        ". Each one is ready before you press it, and Subtitles can translate into any of them."
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(title, fontWeight = FontWeight.SemiBold)
        Text(description, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
        val chips: @Composable () -> Unit = {
            choices.forEach { language ->
                val selected = language in settings.subtitleExtraLanguages
                val full = !selected && offered.size >= MAX_QUICK_SUBTITLE_LANGUAGES
                FilterChip(
                    selected = selected,
                    enabled = !full,
                    onClick = {
                        onChange(
                            if (selected) settings.subtitleExtraLanguages - language
                            else settings.subtitleExtraLanguages + language,
                        )
                    },
                    label = { Text(language.label) },
                    leadingIcon = if (selected) {
                        { Icon(Icons.Rounded.CheckCircle, null, Modifier.size(18.dp)) }
                    } else {
                        null
                    },
                    modifier = Modifier
                        .televisionActionFocusOutline(radius = 8.dp)
                        .testTag(SettingsTestTags.enumOption(title, language.label)),
                )
            }
        }
        if (LocalAppDeviceClass.current.isTelevision) {
            Row(
                Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).focusGroup()
                    .testTag(SettingsTestTags.enumRow(title)),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) { chips() }
        } else {
            FlowRow(
                Modifier.fillMaxWidth().testTag(SettingsTestTags.enumRow(title)),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) { chips() }
        }
    }
}

package dev.mohamed.openiptv.ui

import android.os.Build
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.sp

// Every role the components use is defined in the app's navy/teal family. Undefined roles fall
// back to Material's purple-grey baseline, which made chips, menus and dialogs look off-palette.
// The light scheme is phone-only and still partial; TV always uses this dark one.
private val DarkColors = darkColorScheme(
    primary = Color(0xFF62D8B0),
    onPrimary = Color(0xFF00382A),
    primaryContainer = Color(0xFF155844),
    onPrimaryContainer = Color(0xFFB0F2D8),
    secondary = Color(0xFF9FC9E6),
    onSecondary = Color(0xFF07344A),
    secondaryContainer = Color(0xFF1D3A4D),
    onSecondaryContainer = Color(0xFFCDE6F7),
    tertiary = Color(0xFFE7C27C),
    onTertiary = Color(0xFF402D00),
    tertiaryContainer = Color(0xFF5B4314),
    onTertiaryContainer = Color(0xFFFFDFA8),
    background = Color(0xFF080C12),
    onBackground = Color(0xFFE4E9F0),
    surface = Color(0xFF101720),
    onSurface = Color(0xFFE4E9F0),
    surfaceVariant = Color(0xFF1B2530),
    onSurfaceVariant = Color(0xFFB8C3CF),
    surfaceTint = Color(0xFF62D8B0),
    inverseSurface = Color(0xFFE4E9F0),
    inverseOnSurface = Color(0xFF151C25),
    inversePrimary = Color(0xFF006B52),
    surfaceDim = Color(0xFF080C12),
    surfaceBright = Color(0xFF283340),
    surfaceContainerLowest = Color(0xFF05080D),
    surfaceContainerLow = Color(0xFF0D131B),
    surfaceContainer = Color(0xFF121A24),
    surfaceContainerHigh = Color(0xFF18212C),
    surfaceContainerHighest = Color(0xFF1F2A36),
    outline = Color(0xFF65717D),
    outlineVariant = Color(0xFF2D3945),
    error = Color(0xFFFFB4AB),
)

private val LightColors = lightColorScheme(
    primary = Color(0xFF006B52),
    secondary = Color(0xFF31627B),
    background = Color(0xFFF6F8FA),
    surface = Color.White,
)

/** Shared, compact type roles for artwork-led browse screens. */
internal val Typography.mediaScreenTitle: TextStyle
    get() = headlineSmall

internal val Typography.mediaSectionTitle: TextStyle
    get() = titleMedium

internal val Typography.mediaCardTitle: TextStyle
    get() = titleSmall

internal val Typography.mediaCardMetadata: TextStyle
    get() = labelSmall

internal val Typography.mediaArtworkFallback: TextStyle
    get() = titleMedium

/**
 * TV text is read from across the room. Material's two smallest roles (12sp body, 11sp label) are
 * raised so captions, metadata and badges stay legible from the sofa; every other role is unchanged.
 */
private val TelevisionTypography = Typography().let { base ->
    base.copy(
        bodySmall = base.bodySmall.copy(fontSize = 14.sp, lineHeight = 20.sp),
        labelSmall = base.labelSmall.copy(fontSize = 12.sp, lineHeight = 16.sp),
    )
}

@Composable
fun OpenIptvTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    dynamic: Boolean = false,
    television: Boolean = false,
    content: @Composable () -> Unit,
) {
    // TV is dark-only: its focus rings, video scrims and logo plates are drawn for the dark palette.
    val dark = darkTheme || television
    val colors = if (dynamic && !television && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        if (dark) dynamicDarkColorScheme(LocalContext.current) else dynamicLightColorScheme(LocalContext.current)
    } else if (dark) DarkColors else LightColors
    MaterialTheme(
        colorScheme = colors,
        typography = if (television) TelevisionTypography else MaterialTheme.typography,
        content = content,
    )
}

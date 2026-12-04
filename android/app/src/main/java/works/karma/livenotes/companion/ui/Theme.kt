package works.karma.livenotes.companion.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

/** Recording is the only colour besides the accent, because it means something. */
val RecordRed = Color(0xFFD93025)

// One accent (calm blue), neutral surfaces, no dynamic colour.
private val Light = lightColorScheme(
    primary = Color(0xFF2F5DA8),
    onPrimary = Color.White,
    primaryContainer = Color(0xFFD8E2FF),
    onPrimaryContainer = Color(0xFF001A43),
    secondary = Color(0xFF2F5DA8),
    secondaryContainer = Color(0xFFE3E7EE),
    onSecondaryContainer = Color(0xFF1A1C1F),
    tertiary = Color(0xFF2F5DA8),
    background = Color(0xFFFCFCFD),
    onBackground = Color(0xFF1A1C1F),
    surface = Color(0xFFFCFCFD),
    onSurface = Color(0xFF1A1C1F),
    surfaceVariant = Color(0xFFE2E4E9),
    onSurfaceVariant = Color(0xFF45484E),
    surfaceTint = Color(0xFFFCFCFD),
    surfaceContainerLowest = Color(0xFFFFFFFF),
    surfaceContainerLow = Color(0xFFF5F6F8),
    surfaceContainer = Color(0xFFEFF0F3),
    surfaceContainerHigh = Color(0xFFE9EAEE),
    surfaceContainerHighest = Color(0xFFE3E4E8),
    outline = Color(0xFF75787F),
    outlineVariant = Color(0xFFC5C7CD),
    error = Color(0xFFB3261E),
)

private val Dark = darkColorScheme(
    primary = Color(0xFFADC6FF),
    onPrimary = Color(0xFF002E69),
    primaryContainer = Color(0xFF194494),
    onPrimaryContainer = Color(0xFFD8E2FF),
    secondary = Color(0xFFADC6FF),
    secondaryContainer = Color(0xFF33363B),
    onSecondaryContainer = Color(0xFFE2E2E6),
    tertiary = Color(0xFFADC6FF),
    background = Color(0xFF121316),
    onBackground = Color(0xFFE3E3E6),
    surface = Color(0xFF121316),
    onSurface = Color(0xFFE3E3E6),
    surfaceVariant = Color(0xFF3A3D42),
    onSurfaceVariant = Color(0xFFC3C6CC),
    surfaceTint = Color(0xFF121316),
    surfaceContainerLowest = Color(0xFF0D0E10),
    surfaceContainerLow = Color(0xFF1A1B1E),
    surfaceContainer = Color(0xFF1E2023),
    surfaceContainerHigh = Color(0xFF282A2D),
    surfaceContainerHighest = Color(0xFF333538),
    outline = Color(0xFF8D9097),
    outlineVariant = Color(0xFF44474C),
    error = Color(0xFFF2B8B5),
)

@Composable
fun LiveNotesTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = if (isSystemInDarkTheme()) Dark else Light, content = content)
}

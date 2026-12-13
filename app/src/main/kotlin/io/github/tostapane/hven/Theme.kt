// Hven's look: the colors of the website after Blaeu's engraving, by day and by night, and the letters. IM Fell is only
// for the name, EB Garamond for fixed titles. Anything the user or the model wrote uses the phone's own font.
package io.github.tostapane.hven

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp

private val Ivory = Color(0xFFFAF6ED)
private val Parchment = Color(0xFFEFE4CC)
private val Ink = Color(0xFF2A2119)
private val Umber = Color(0xFF5D4E3F)
private val Midnight = Color(0xFF0B1220)
private val Cream = Color(0xFFF3E9D2)

// primaryContainer: the user's messages. tertiary: brass, only for decoration. outlineVariant: hairlines.
private val Day = lightColorScheme(
    primary = Color(0xFF3B526A), onPrimary = Ivory, primaryContainer = Parchment, onPrimaryContainer = Ink,
    secondaryContainer = Parchment, onSecondaryContainer = Ink, tertiary = Color(0xFFC9973A),
    background = Ivory, onBackground = Ink, surface = Ivory, onSurface = Ink, surfaceVariant = Parchment, onSurfaceVariant = Umber,
    surfaceContainerLow = Ivory, surfaceContainer = Color(0xFFFFFCF5), surfaceContainerHighest = Parchment,
    outline = Color(0xFFA8977B), outlineVariant = Color(0xFFDCCFB5), error = Color(0xFF8F3D2F), onError = Ivory,
)

private val Night = darkColorScheme(
    primary = Color(0xFFB3C8D9), onPrimary = Midnight, primaryContainer = Color(0xFF1C2B42), onPrimaryContainer = Cream,
    secondaryContainer = Color(0xFF1C2B42), onSecondaryContainer = Cream, tertiary = Color(0xFFE0B25A),
    background = Midnight, onBackground = Cream, surface = Midnight, onSurface = Cream,
    surfaceVariant = Color(0xFF1C2B42), onSurfaceVariant = Color(0xFFB4AA95),
    surfaceContainerLow = Color(0xFF111A2B), surfaceContainer = Color(0xFF162136), surfaceContainerHighest = Color(0xFF1C2B42),
    outline = Color(0xFF5C6A80), outlineVariant = Color(0xFF27344A), error = Color(0xFFE39A86), onError = Midnight,
)

private val Fell = FontFamily(Font(R.font.fell))
private val Garamond = FontFamily(Font(R.font.garamond), Font(R.font.garamond_italic, style = FontStyle.Italic))
private const val ALIGNED_DIGITS = "tnum"

private val Letters = Typography(
    displayMedium = TextStyle(fontFamily = Fell, fontSize = 42.sp, lineHeight = 46.sp, letterSpacing = 0.5.sp),
    headlineSmall = TextStyle(fontFamily = Garamond, fontSize = 28.sp, lineHeight = 34.sp),
    titleLarge = TextStyle(fontFamily = Garamond, fontSize = 21.sp, lineHeight = 28.sp),
    titleMedium = TextStyle(fontSize = 16.sp, lineHeight = 22.sp, fontWeight = FontWeight.Medium),
    bodyLarge = TextStyle(fontSize = 17.sp, lineHeight = 25.sp),
    bodyMedium = TextStyle(fontSize = 15.sp, lineHeight = 21.sp),
    labelLarge = TextStyle(fontSize = 16.sp, lineHeight = 22.sp, fontWeight = FontWeight.Medium),
    labelMedium = TextStyle(fontSize = 13.sp, lineHeight = 18.sp, fontFeatureSettings = ALIGNED_DIGITS),
)

// What Hven is doing, in italics, so it never looks like an answer.
internal val Typography.aside get() = titleLarge.copy(fontStyle = FontStyle.Italic, fontSize = 19.sp, lineHeight = 25.sp)

// Follows the phone's day or night setting.
@Composable
fun HvenTheme(night: Boolean = isSystemInDarkTheme(), content: @Composable () -> Unit) =
    MaterialTheme(if (night) Night else Day, typography = Letters, content = content)

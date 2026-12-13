// The benchmark dashboard: only drawing, no measuring. Layout and colors follow documentation/benchmark-ui.html, layout A.
// BenchmarkScreen.kt fills in the numbers. Nothing here moves by itself: it redraws only when a number changes.
package io.github.tostapane.hven

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.addPathNodes
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import java.util.Locale
import kotlin.math.roundToInt

internal const val SPARK_STEPS = 12 // model steps in the small speed charts

// Everything the dashboard shows. Equal states draw nothing new.
internal data class DashboardState(
    val activity: String, // "Generating"
    val model: String, // "LFM2.5 8B-A1B"
    val details: String, // "UD-Q2_K_XL · Thinking on · 16K context"
    val done: Int, // finished cases
    val cases: Int,
    val running: Boolean, // a case is being answered: its tick has another color
    val elapsed: String,
    val place: String, // "All suites · Profile 2/4"
    val round: String,
    val reading: List<Float>, // tokens/s of the last model steps, latest last
    val generating: List<Float>,
    val caseLabel: String, // "Case 43 / calendar/free-afternoon"
    val caseTitle: String,
    val contextUsed: Int, // tokens, the system prompt included
    val systemTokens: Int,
    val contextSize: Int,
    val sampling: String,
    val seed: String,
    val timing: String, // "First token 4.8 s · RSS 2.6 GiB"
    val battery: String,
)

// A titled group of rows in the settings sheet.
internal class SettingsGroup(val title: String, val rows: List<Pair<String, String>>)

private class Palette(
    val background: Color, val text: Color, val muted: Color, val line: Color, val panel: Color,
    val gold: Color, val accent: Color, val alt: Color,
)

private val DAY = Palette(
    background = Color(0xFF0D151F), text = Color(0xFFF4F6F6), muted = Color(0xFF9FAEBD), line = Color(0xFF283441),
    panel = Color(0xFF182330), gold = Color(0xFFEFC17A), accent = Color(0xFF66DFC0), alt = Color(0xFF90BAF4),
)

// Pure black and dim warm colors, for a dark room.
private val NIGHT = Palette(
    background = Color.Black, text = Color(0xFFC9BFB0), muted = Color(0xFF86827A), line = Color(0xFF262623),
    panel = Color(0xFF11110F), gold = Color(0xFFE6D2AE), accent = Color(0xFFB88E55), alt = Color(0xFFB88E55),
)

private val LocalPalette = staticCompositionLocalOf { DAY }

// The whole screen, with the settings sheet over it when settings isn't null.
@Composable
internal fun DashboardScreen(
    state: DashboardState, night: Boolean, settings: List<SettingsGroup>?,
    onSettings: () -> Unit, onChat: () -> Unit, onNight: () -> Unit, onClose: () -> Unit,
) {
    CompositionLocalProvider(
        LocalPalette provides if (night) NIGHT else DAY,
        LocalTextStyle provides TextStyle(fontFeatureSettings = "tnum", lineHeight = 1.4.em),
    ) {
        BoxWithConstraints(Modifier.fillMaxSize().background(LocalPalette.current.background)) {
            Column(Modifier.fillMaxSize().safeDrawingPadding().padding(horizontal = 20.dp)) {
                Header(state.activity)
                // The last lines stay at the bottom. On a short screen everything scrolls.
                Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()), Arrangement.SpaceBetween) {
                    Column {
                        Progress(state)
                        Row(Modifier.padding(top = 24.dp, bottom = 20.dp), Arrangement.spacedBy(25.dp)) {
                            Speed("Reading", state.reading, LocalPalette.current.alt, Modifier.weight(1f))
                            Speed("Generating", state.generating, LocalPalette.current.accent, Modifier.weight(1f))
                        }
                        CaseCard(state, onChat)
                        ContextBar(state)
                    }
                    Column(Modifier.padding(top = 14.dp)) {
                        Fact(state.sampling, state.seed, Modifier.padding(bottom = 11.dp))
                        Fact(state.timing, state.battery, Modifier.padding(bottom = 11.dp))
                    }
                }
                Row(Modifier.padding(top = 8.dp, bottom = 12.dp), Arrangement.spacedBy(9.dp)) {
                    DockButton("Run settings", SLIDERS, Modifier.weight(1f), onSettings)
                    DockButton("Open chat", BUBBLE, Modifier.weight(1f), onChat)
                }
            }
            if (settings != null) SettingsSheet(settings, night, maxHeight * 0.91f, onNight, onClose)
        }
    }
}

@Composable
private fun Header(activity: String) {
    val colors = LocalPalette.current
    Row(Modifier.fillMaxWidth().padding(top = 18.dp, bottom = 21.dp), Arrangement.SpaceBetween, Alignment.CenterVertically) {
        Row(horizontalArrangement = Arrangement.spacedBy(9.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(LOGO, null, Modifier.size(23.dp), colors.gold)
            Label("Benchmark", 15, colors.text, FontWeight.SemiBold, spacing = -0.3f)
        }
        Row(horizontalArrangement = Arrangement.spacedBy(7.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(7.dp).background(colors.accent, CircleShape))
            Label(activity, 12, colors.accent, FontWeight.Medium)
        }
    }
}

// The model, how many cases are done, and one tick per case.
@Composable
private fun Progress(state: DashboardState) {
    val colors = LocalPalette.current
    Label(state.model, 26, colors.text, FontWeight.Medium, spacing = -1.1f)
    Label(state.details, 13, colors.muted, modifier = Modifier.padding(top = 5.dp))
    Row(Modifier.fillMaxWidth().padding(top = 24.dp), Arrangement.SpaceBetween, Alignment.Bottom) {
        Row {
            val percent = if (state.cases > 0) (100f * state.done / state.cases).roundToInt() else 0
            Label("$percent", 51, colors.text, FontWeight.Medium, Modifier.alignByBaseline(), spacing = -2.8f)
            Label("%", 32, colors.accent, FontWeight.Medium, Modifier.alignByBaseline().padding(start = 4.dp))
        }
        Column(Modifier.padding(bottom = 8.dp), horizontalAlignment = Alignment.End) {
            Label(if (state.cases > 0) "${state.done} of ${state.cases} done" else "Waiting for the laptop", 16, colors.text, FontWeight.Medium)
            Label(state.elapsed, 12, colors.muted)
        }
    }
    Canvas(Modifier.padding(vertical = 11.dp).fillMaxWidth().height(19.dp)) {
        val count = maxOf(state.cases, 1)
        val slot = size.width / count
        val gap = minOf(2.dp.toPx(), slot / 3)
        for (i in 0 until count) drawRoundRect(
            when {
                i < state.done -> colors.accent
                i == state.done && state.running -> colors.gold
                else -> colors.line
            },
            Offset(i * slot, 0f), Size(slot - gap, size.height), CornerRadius(1.5.dp.toPx()),
        )
    }
    Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween) {
        Label(state.place, 12, colors.muted)
        Label(state.round, 12, colors.muted)
    }
}

// A speed now and over the last model steps.
@Composable
private fun Speed(name: String, values: List<Float>, color: Color, modifier: Modifier) {
    val colors = LocalPalette.current
    Column(modifier) {
        Label(name, 13, colors.muted, FontWeight.Medium)
        Row {
            Label(values.lastOrNull()?.let { "%.1f".format(Locale.US, it) } ?: "–", 32, colors.text, FontWeight.Medium,
                Modifier.alignByBaseline(), spacing = -1.4f)
            Label("tok/s", 12, colors.muted, modifier = Modifier.alignByBaseline().padding(start = 6.dp))
        }
        Canvas(Modifier.fillMaxWidth().height(35.dp)) {
            if (values.isEmpty()) return@Canvas
            val edge = 4.dp.toPx()
            val low = values.min()
            val range = values.max() - low
            val step = (size.width - 2 * edge) / (SPARK_STEPS - 1)
            val points = values.mapIndexed { i, value ->
                val height = if (range > 0) (value - low) / range else 0.5f
                Offset(size.width - edge - (values.lastIndex - i) * step, size.height - edge - height * (size.height - 2 * edge))
            }
            val line = Path().apply {
                moveTo(points[0].x, points[0].y)
                points.drop(1).forEach { lineTo(it.x, it.y) }
            }
            val area = Path().apply {
                addPath(line)
                lineTo(points.last().x, size.height)
                lineTo(points[0].x, size.height)
                close()
            }
            drawPath(area, Brush.verticalGradient(listOf(color.copy(alpha = 0.22f), color.copy(alpha = 0.02f))))
            drawPath(line, color, style = Stroke(2.dp.toPx(), join = StrokeJoin.Round))
            drawCircle(color, 3.dp.toPx(), points.last())
        }
    }
}

// The case being answered, or the last one. A tap opens its chat.
@Composable
private fun CaseCard(state: DashboardState, onChat: () -> Unit) {
    val colors = LocalPalette.current
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(15.dp)).background(colors.panel).tap(onChat).padding(15.dp, 14.dp),
        Arrangement.spacedBy(6.dp), Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Eyebrow(state.caseLabel)
            Label(state.caseTitle, 15, colors.text, FontWeight.Medium, Modifier.padding(top = 6.dp), spacing = -0.3f)
        }
        Icon(ARROW, null, Modifier.size(18.dp), colors.muted)
    }
}

// How full the model's context is: the system prompt, then the chat.
@Composable
private fun ContextBar(state: DashboardState) {
    val colors = LocalPalette.current
    fun tokens(count: Int) = "%,d".format(Locale.US, count)
    Column(Modifier.padding(top = 20.dp, bottom = 21.dp)) {
        Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween, Alignment.CenterVertically) {
            Label("Context", 14, colors.text, FontWeight.Medium)
            Label("${tokens(state.contextUsed)} / ${tokens(state.contextSize)} tokens", 12, colors.muted)
        }
        Canvas(Modifier.padding(top = 10.dp, bottom = 8.dp).fillMaxWidth().height(7.dp).clip(RoundedCornerShape(8.dp))) {
            val system = size.width * state.systemTokens / state.contextSize
            val used = size.width * state.contextUsed / state.contextSize
            drawRect(colors.line)
            drawRoundRect(colors.alt, size = Size(used, size.height), cornerRadius = CornerRadius(5.dp.toPx()))
            drawRect(colors.muted, size = Size(minOf(system, used), size.height))
            if (used > system) drawRect(colors.background, Offset(system, 0f), Size(2.dp.toPx(), size.height))
        }
        Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween) {
            Label("${tokens(state.systemTokens)} system", 12, colors.muted)
            Label("${tokens(maxOf(state.contextUsed - state.systemTokens, 0))} chat", 12, colors.muted)
            Label("${tokens(maxOf(state.contextSize - state.contextUsed, 0))} free", 12, colors.muted)
        }
    }
    Box(Modifier.fillMaxWidth().height(1.dp).background(colors.line))
}

// The settings of this run. Only the night colors can change: they don't touch the model.
@Composable
private fun SettingsSheet(groups: List<SettingsGroup>, night: Boolean, maxHeight: Dp, onNight: () -> Unit, onClose: () -> Unit) {
    val colors = LocalPalette.current
    Box(Modifier.fillMaxSize()) {
        Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.53f)).tap(onClose))
        Column(
            Modifier.align(Alignment.BottomCenter).fillMaxWidth().heightIn(max = maxHeight)
                .background(colors.line, RoundedCornerShape(22.dp, 22.dp)).padding(top = 1.dp)
                .background(colors.background, RoundedCornerShape(22.dp, 22.dp))
                .verticalScroll(rememberScrollState()).navigationBarsPadding().padding(20.dp),
        ) {
            Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween, Alignment.CenterVertically) {
                Label("Run settings", 21, colors.text, FontWeight.Medium, spacing = -0.7f)
                Box(Modifier.size(40.dp).clip(CircleShape).background(colors.panel).tap(onClose), Alignment.Center) {
                    Icon(CROSS, "Close", Modifier.size(18.dp), colors.text)
                }
            }
            for (group in groups) {
                Eyebrow(group.title, Modifier.padding(top = 18.dp, bottom = 4.dp))
                for ((name, value) in group.rows) SheetRow(name, value)
            }
            Eyebrow("Screen", Modifier.padding(top = 18.dp, bottom = 4.dp))
            SheetRow("Night colors", if (night) "On" else "Off", Modifier.tap(onNight))
            Text("Read-only during a benchmark, except the colors. Changes apply to a new run.",
                Modifier.padding(top = 13.dp), colors.muted, fontSize = 12.sp)
        }
    }
}

@Composable
private fun SheetRow(name: String, value: String, modifier: Modifier = Modifier) {
    Fact(name, value, modifier.padding(vertical = 8.dp))
    Box(Modifier.fillMaxWidth().height(1.dp).background(LocalPalette.current.line))
}

// A quiet text on the left and a strong one on the right.
@Composable
private fun Fact(left: String, right: String, modifier: Modifier = Modifier) {
    Row(modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Label(left, 13, LocalPalette.current.muted, modifier = Modifier.weight(1f))
        Spacer(Modifier.size(9.dp))
        Label(right, 13, LocalPalette.current.text, FontWeight.Medium)
    }
}

@Composable
private fun DockButton(text: String, icon: ImageVector, modifier: Modifier, onClick: () -> Unit) {
    val colors = LocalPalette.current
    val shape = RoundedCornerShape(13.dp)
    Row(
        modifier.height(46.dp).clip(shape).background(colors.panel).border(1.dp, colors.line, shape).tap(onClick),
        Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally), Alignment.CenterVertically,
    ) {
        Icon(icon, null, Modifier.size(17.dp), colors.text)
        Label(text, 13, colors.text, FontWeight.Medium)
    }
}

// Small capitals above a title.
@Composable
private fun Eyebrow(text: String, modifier: Modifier = Modifier) = Text(
    text.uppercase(), modifier, LocalPalette.current.accent, fontSize = 11.sp, fontWeight = FontWeight.Medium,
    fontFamily = FontFamily.Monospace, letterSpacing = 1.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
)

// One line of text.
@Composable
private fun Label(
    text: String, size: Int, color: Color, weight: FontWeight = FontWeight.Normal, modifier: Modifier = Modifier, spacing: Float = 0f,
) = Text(
    text, modifier, color, fontSize = size.sp, fontWeight = weight, letterSpacing = spacing.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
)

// A button without Android's ripple, which is an animation.
private fun Modifier.tap(onClick: () -> Unit) =
    clickable(interactionSource = null, indication = null, role = Role.Button, onClick = onClick)

private const val KNOBS = "M3 7h4m4 0h10M3 17h10m4 0h4"
private val LOGO = icon("M12 1 23 12 12 23 1 12Z" + circle(12f, 12f, 5f), dot = circle(12f, 12f, 1.3f))
private val ARROW = icon("m9 6 6 6-6 6")
private val BUBBLE = icon("M20 14a4 4 0 0 1-4 4H9l-5 3V7a4 4 0 0 1 4-4h8a4 4 0 0 1 4 4zM8 8h8M8 12h5")
private val SLIDERS = icon(KNOBS + circle(9f, 7f, 2.3f) + circle(15f, 17f, 2.3f))
private val CROSS = icon("M5 5l14 14M19 5L5 19")

// An SVG circle as a path.
private fun circle(x: Float, y: Float, r: Float) = "M${x - r} ${y}a$r $r 0 1 0 ${2 * r} 0a$r $r 0 1 0 ${-2 * r} 0z"

// A line icon from SVG paths on a 24 x 24 grid. dot: a filled part.
private fun icon(lines: String, dot: String? = null) = ImageVector.Builder("icon", 24.dp, 24.dp, 24f, 24f).apply {
    addPath(addPathNodes(lines), stroke = SolidColor(Color.Black), strokeLineWidth = 1.65f,
        strokeLineCap = StrokeCap.Round, strokeLineJoin = StrokeJoin.Round)
    if (dot != null) addPath(addPathNodes(dot), fill = SolidColor(Color.Black))
}.build()

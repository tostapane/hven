// The empty chat: Uraniborg, Tycho Brahe's observatory on the island of Hven. While a model loads, a star crosses the
// sky above it, one step per second: nothing here moves by itself, because the processor is busy with the model.
package io.github.tostapane.hven

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.BiasAlignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.min
import kotlinx.coroutines.delay
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

private const val RATIO = 525f / 900 // the drawing's height for its width

@Composable
internal fun Observatory(
    stage: Stage, progress: Float?, problem: String, modelsFolder: String,
    onChoose: () -> Unit, onRetry: () -> Unit, onFindModels: () -> Unit, modifier: Modifier = Modifier,
) = BoxWithConstraints(modifier.fillMaxSize(), BiasAlignment(0f, -0.2f)) {
    val loading = stage == Stage.LOADING || stage == Stage.PREPARING
    var seconds by rememberSaveable { mutableIntStateOf(0) }
    LaunchedEffect(loading) {
        if (!loading) seconds = 0
        while (loading) {
            delay(1000)
            seconds++
        }
    }
    // On a short screen, or above the keyboard, the drawing makes room first.
    val width = min(min(maxWidth - 88.dp, 400.dp), (maxHeight - 190.dp) / RATIO)
    Column(Modifier.verticalScroll(rememberScrollState()), horizontalAlignment = Alignment.CenterHorizontally) {
        if (width >= 140.dp) Elevation(width, if (loading) progress ?: (seconds % 60 / 60f) else null)
        Text("Hven", Modifier.padding(top = 22.dp), style = MaterialTheme.typography.displayMedium)
        Column(
            Modifier.heightIn(min = 76.dp).padding(horizontal = 40.dp, vertical = 10.dp), Arrangement.spacedBy(8.dp), Alignment.CenterHorizontally,
        ) {
            when (stage) {
                Stage.LOADING -> Aside("Loading the model… $seconds s")
                Stage.PREPARING -> {
                    Aside(if (progress == null) "Getting ready… $seconds s" else "Reading the instructions… ${(progress * 100).toInt()}%")
                    if (progress != null) Centered("The first start with a model takes a few minutes. After that it takes seconds.")
                }
                Stage.CHOOSING -> MainButton("Choose a model", onClick = onChoose)
                Stage.MISSING -> {
                    Centered("There is no model on this phone yet. Hven looks for model files here:")
                    Centered(modelsFolder)
                    MainButton("Check again", onClick = onFindModels)
                }
                Stage.FAILED -> {
                    Centered(problem)
                    MainButton("Try again", onClick = onRetry)
                    QuietButton("Choose another model", onClick = onChoose)
                }
                Stage.READY -> {}
            }
        }
    }
}

@Composable
private fun Centered(text: String) = Text(
    text, color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center, style = MaterialTheme.typography.bodyMedium,
)

// The building on the horizon. star: how far it has crossed the sky, from 0 to 1. Null: no sky.
@Composable
private fun Elevation(width: Dp, star: Float?) {
    val colors = MaterialTheme.colorScheme
    Box(Modifier.fillMaxWidth().height(width * RATIO + 34.dp), Alignment.BottomCenter) {
        Image(painterResource(R.drawable.uraniborg), null, Modifier.size(width, width * RATIO))
        Canvas(Modifier.fillMaxSize()) {
            drawLine(
                Brush.horizontalGradient(0f to Color.Transparent, 0.2f to colors.onSurfaceVariant, 0.8f to colors.onSurfaceVariant, 1f to Color.Transparent),
                Offset(0f, size.height), Offset(size.width, size.height), 1.dp.toPx(),
            )
            if (star != null) sky(star, (width / 2 + 26.dp).toPx(), colors.outlineVariant, colors.outline, colors.tertiary)
        }
    }
}

// A quadrant like Tycho's: an arc with a mark every five degrees, longer every fifteen, and the star on it.
private fun DrawScope.sky(star: Float, radius: Float, line: Color, mark: Color, brass: Color) {
    val height = size.height - 8.dp.toPx()
    val center = Offset(size.width / 2, size.height)
    fun at(angle: Double, out: Float) = center + Offset(-cos(angle).toFloat() * (radius + out), -sin(angle).toFloat() * (height + out))
    drawArc(line, 180f, 180f, false, center - Offset(radius, height), Size(2 * radius, 2 * height), style = Stroke(1.dp.toPx()))
    for (degrees in 5..175 step 5) {
        val angle = degrees * PI / 180
        drawLine(mark, at(angle, 0f), at(angle, if (degrees % 15 == 0) 6.dp.toPx() else 3.dp.toPx()), 0.8.dp.toPx())
    }
    val place = at(star * PI, 0f)
    val rays = Path().apply {
        for (i in 0 until 16) {
            val length = when { i % 2 == 1 -> 2.2f; i % 4 == 0 -> 9f; else -> 5f }.dp.toPx()
            val point = place + Offset(sin(i * PI / 8).toFloat(), -cos(i * PI / 8).toFloat()) * length
            if (i == 0) moveTo(point.x, point.y) else lineTo(point.x, point.y)
        }
        close()
    }
    drawPath(rays, brass)
}

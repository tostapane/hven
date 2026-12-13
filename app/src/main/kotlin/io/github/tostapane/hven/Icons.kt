// Every icon of the app, as thin lines on a 24 x 24 grid.
package io.github.tostapane.hven

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.addPathNodes
import androidx.compose.ui.unit.dp

internal object Icons {
    val menu = icon("M4 8.5h16M4 15.5h10")
    val newChat = icon("M5 19l1-4L16.3 4.7a1.6 1.6 0 0 1 2.3 0l.7.7a1.6 1.6 0 0 1 0 2.3L9 18zM13.8 7.2l3 3")
    val back = icon("M19 12H5M11 6l-6 6 6 6")
    val open = icon("m7 10 5 5 5-5")
    val send = icon("M12 19V5.5M6 11.5l6-6 6 6")
    val stop = icon("", dot = "M8.5 7.5h7a1 1 0 0 1 1 1v7a1 1 0 0 1-1 1h-7a1 1 0 0 1-1-1v-7a1 1 0 0 1 1-1z")
    val latest = icon("M12 5v13.5M6 12.5l6 6 6-6")
    val close = icon("M6 6l12 12M18 6L6 18")
    val check = icon("M5 12.5l4.5 4.5L19 7.5")

    val clock = icon(circle(12f, 12f, 8.2f) + "M12 7.5V12l3.2 2")
    val calendar = icon("M5 6h14v14H5zM5 10.5h14M8.5 3.5v4M15.5 3.5v4")
    val person = icon(circle(12f, 8f, 3.6f) + "M5 20c.6-4 3.4-6 7-6s6.4 2 7 6")
    val message = icon("M20 14a4 4 0 0 1-4 4H9l-5 3V7a4 4 0 0 1 4-4h8a4 4 0 0 1 4 4z")
    val bell = icon("M6.5 17v-6a5.5 5.5 0 0 1 11 0v6l1.5 1.5H5zM10.5 21.2h3")
    val note = icon("M6 4h8.5L18 7.5V20H6zM9 11h6M9 15h4")
    val list = icon("M9 7h11M9 12h11M9 17h11M4.5 7h.4M4.5 12h.4M4.5 17h.4")
    val sum = icon("M17.5 7.5V5h-11l6 7-6 7h11v-2.5")
    val compass = icon(circle(12f, 12f, 8.2f) + "M15.5 8.5l-2 5-5 2 2-5z")
    val device = icon("M8 3h8a1.5 1.5 0 0 1 1.5 1.5v15A1.5 1.5 0 0 1 16 21H8a1.5 1.5 0 0 1-1.5-1.5v-15A1.5 1.5 0 0 1 8 3zM11 18h2")
    val music = icon(circle(8f, 17.5f, 2.6f) + circle(16.4f, 15.5f, 2.6f) + "M10.6 17.5V6l8.4-2v11.5")
    val search = icon(circle(10.5f, 10.5f, 6f) + "M15 15l5 5")
    val folder = icon("M3.5 6v12.5h17V8.5h-9L9.5 6z")
    val memory = icon("M7 4h10v16l-5-4-5 4z")
    val share = icon("M12 15V4M8 8l4-4 4 4M5 13v7h14v-7")
}

// An SVG circle as a path.
internal fun circle(x: Float, y: Float, r: Float) = "M${x - r} ${y}a$r $r 0 1 0 ${2 * r} 0a$r $r 0 1 0 ${-2 * r} 0z"

// A line icon from SVG paths. dot: a filled part.
internal fun icon(lines: String, dot: String? = null) = ImageVector.Builder("icon", 24.dp, 24.dp, 24f, 24f).apply {
    addPath(addPathNodes(lines), stroke = SolidColor(Color.Black), strokeLineWidth = 1.65f,
        strokeLineCap = StrokeCap.Round, strokeLineJoin = StrokeJoin.Round)
    if (dot != null) addPath(addPathNodes(dot), fill = SolidColor(Color.Black))
}.build()

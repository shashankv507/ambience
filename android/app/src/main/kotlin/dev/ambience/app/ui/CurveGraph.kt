package dev.ambience.app.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.background
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.log10

data class Series(
    val label: String,
    val freqs: DoubleArray,
    val db: DoubleArray,
    val color: Color,
    val dashed: Boolean = false,
    val width: Float = 2.5f,
)

/** Log-frequency response graph (20 Hz–20 kHz). */
@Composable
fun CurveGraph(
    series: List<Series>,
    modifier: Modifier = Modifier,
    yMin: Double = -15.0,
    yMax: Double = 12.0,
    height: Int = 200,
) {
    val measurer = rememberTextMeasurer()
    val grid = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.12f)
    val labelColor = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f)
    Column(modifier) {
        Canvas(Modifier.fillMaxWidth().height(height.dp)) {
            val lMin = log10(20.0); val lMax = log10(20000.0)
            fun x(f: Double) = ((log10(f.coerceIn(20.0, 20000.0)) - lMin) / (lMax - lMin) * size.width).toFloat()
            fun y(db: Double) = ((yMax - db.coerceIn(yMin, yMax)) / (yMax - yMin) * size.height).toFloat()
            val style = TextStyle(fontSize = 9.sp, color = labelColor)
            for (f in listOf(20.0, 50.0, 100.0, 200.0, 500.0, 1000.0, 2000.0, 5000.0, 10000.0, 20000.0)) {
                drawLine(grid, Offset(x(f), 0f), Offset(x(f), size.height))
                if (f < 20000.0) {
                    val t = if (f >= 1000) "${(f / 1000).toInt()}k" else f.toInt().toString()
                    val layout = measurer.measure(t, style)
                    drawText(layout, topLeft = Offset(x(f) + 3f, size.height - layout.size.height - 2f))
                }
            }
            var db = (yMin / 6).toInt() * 6.0
            while (db <= yMax) {
                drawLine(if (db == 0.0) grid.copy(alpha = 0.35f) else grid, Offset(0f, y(db)), Offset(size.width, y(db)))
                drawText(measurer, "${db.toInt()}", Offset(3f, y(db) + 1f), style)
                db += 6.0
            }
            for (s in series) {
                if (s.freqs.isEmpty()) continue
                val path = Path()
                s.freqs.indices.forEach { i ->
                    if (i == 0) path.moveTo(x(s.freqs[i]), y(s.db[i])) else path.lineTo(x(s.freqs[i]), y(s.db[i]))
                }
                drawPath(
                    path, s.color,
                    style = Stroke(s.width, pathEffect = if (s.dashed) PathEffect.dashPathEffect(floatArrayOf(12f, 8f)) else null),
                )
            }
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            series.forEach { s ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.size(8.dp).clip(CircleShape).background(s.color))
                    Box(Modifier.width(4.dp))
                    Text(s.label, style = MaterialTheme.typography.labelSmall)
                }
            }
        }
    }
}

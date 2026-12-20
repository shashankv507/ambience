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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp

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
            val axes = LogAxes(size.width, size.height, yMin, yMax)
            drawAxes(axes, measurer, grid, labelColor)
            for (s in series) drawCurve(axes, s.freqs, s.db, s.color, s.width, s.dashed)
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

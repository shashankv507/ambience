package dev.ambience.app.ui

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.unit.sp
import kotlin.math.log10
import kotlin.math.pow

/** Log-frequency (20 Hz–20 kHz) × dB mapping for a graph of [width] × [height] pixels. */
class LogAxes(val width: Float, val height: Float, val yMin: Double, val yMax: Double) {
    private val lMin = log10(F_MIN)
    private val lMax = log10(F_MAX)

    fun x(f: Double) = ((log10(f.coerceIn(F_MIN, F_MAX)) - lMin) / (lMax - lMin) * width).toFloat()
    fun y(db: Double) = ((yMax - db.coerceIn(yMin, yMax)) / (yMax - yMin) * height).toFloat()
    fun freqAt(x: Float): Double = 10.0.pow(lMin + (x / width).coerceIn(0f, 1f) * (lMax - lMin))
    fun dbAt(y: Float): Double = yMax - (y / height).coerceIn(0f, 1f) * (yMax - yMin)

    companion object {
        const val F_MIN = 20.0
        const val F_MAX = 20000.0
    }
}

/** Frequency and dB grid lines with labels. */
fun DrawScope.drawAxes(axes: LogAxes, measurer: TextMeasurer, grid: Color, label: Color, dbStep: Double = 6.0) {
    val style = TextStyle(fontSize = 9.sp, color = label)
    for (f in listOf(20.0, 50.0, 100.0, 200.0, 500.0, 1000.0, 2000.0, 5000.0, 10000.0, 20000.0)) {
        drawLine(grid, Offset(axes.x(f), 0f), Offset(axes.x(f), size.height))
        if (f < 20000.0) {
            val t = if (f >= 1000) "${(f / 1000).toInt()}k" else f.toInt().toString()
            val layout = measurer.measure(t, style)
            drawText(layout, topLeft = Offset(axes.x(f) + 3f, size.height - layout.size.height - 2f))
        }
    }
    var db = (axes.yMin / dbStep).toInt() * dbStep
    while (db <= axes.yMax) {
        drawLine(if (db == 0.0) grid.copy(alpha = 0.35f) else grid, Offset(0f, axes.y(db)), Offset(size.width, axes.y(db)))
        drawText(measurer, "${db.toInt()}", Offset(3f, axes.y(db) + 1f), style)
        db += dbStep
    }
}

/** One response curve. */
fun DrawScope.drawCurve(axes: LogAxes, freqs: DoubleArray, db: DoubleArray, color: Color, width: Float, dashed: Boolean = false) {
    if (freqs.isEmpty()) return
    val path = Path()
    freqs.indices.forEach { i ->
        if (i == 0) path.moveTo(axes.x(freqs[i]), axes.y(db[i])) else path.lineTo(axes.x(freqs[i]), axes.y(db[i]))
    }
    drawPath(path, color, style = Stroke(width, pathEffect = if (dashed) PathEffect.dashPathEffect(floatArrayOf(12f, 8f)) else null))
}

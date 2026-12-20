package dev.ambience.app.ui.eq

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import dev.ambience.app.ui.Palette
import kotlin.math.abs

/** Callbacks shared by every fader. */
interface FaderActions {
    fun select(index: Int)
    fun change(index: Int, db: Double)
    fun release()
}

private const val RANGE = EqDraft.MAX_GAIN_DB

/**
 * One vertical fader per band. Up to 10 bands fill the width; more scroll sideways.
 * Drag up/down to set; double-tap to return a band to 0 dB.
 */
@Composable
fun Faders(centers: DoubleArray, gains: List<Double>, selected: Int?, actions: FaderActions, modifier: Modifier = Modifier) {
    val fill = centers.size <= 10
    val row = if (fill) modifier.fillMaxWidth() else modifier.fillMaxWidth().horizontalScroll(rememberScrollState())
    Row(row.padding(horizontal = 8.dp)) {
        centers.indices.forEach { i ->
            val m = if (fill) Modifier.weight(1f) else Modifier.width(40.dp)
            Fader(i, centers[i], gains[i], i == selected, actions, m)
        }
    }
}

@Composable
private fun Fader(index: Int, fc: Double, db: Double, selected: Boolean, actions: FaderActions, modifier: Modifier) {
    val current by rememberUpdatedState(actions)
    val lastTap = remember { longArrayOf(0L) }
    val scheme = MaterialTheme.colorScheme
    Column(modifier, horizontalAlignment = Alignment.CenterHorizontally) {
        Text(
            if (db == 0.0) "0" else String.format("%+.1f", db), style = MaterialTheme.typography.labelSmall,
            color = if (selected) Palette.style else scheme.onSurfaceVariant, textAlign = TextAlign.Center,
        )
        Canvas(
            Modifier.fillMaxWidth().height(150.dp).padding(vertical = 8.dp).pointerInput(index) {
                fun dbAt(y: Float) = RANGE - (y / size.height).coerceIn(0f, 1f) * 2 * RANGE
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    current.select(index)
                    var dragging = false
                    while (true) {
                        val change = awaitPointerEvent().changes.firstOrNull { it.id == down.id } ?: break
                        if (!change.pressed) break
                        val d = change.position - down.position
                        if (!dragging) {
                            if (abs(d.x) > viewConfiguration.touchSlop && abs(d.x) > abs(d.y)) break // sideways: let the row scroll
                            if (abs(d.y) > viewConfiguration.touchSlop) dragging = true
                        }
                        if (dragging) {
                            change.consume()
                            current.change(index, dbAt(change.position.y))
                        }
                    }
                    if (dragging) {
                        current.release()
                    } else {
                        val now = System.currentTimeMillis()
                        if (now - lastTap[0] < viewConfiguration.doubleTapTimeoutMillis) {
                            current.change(index, 0.0); current.release(); lastTap[0] = 0L
                        } else lastTap[0] = now
                    }
                }
            },
        ) {
            val cx = size.width / 2
            fun y(v: Double) = ((RANGE - v) / (2 * RANGE) * size.height).toFloat()
            drawLine(scheme.onSurface.copy(alpha = 0.15f), Offset(cx, 0f), Offset(cx, size.height), 4.dp.toPx(), StrokeCap.Round)
            drawLine(scheme.onSurface.copy(alpha = 0.35f), Offset(cx - 8.dp.toPx(), y(0.0)), Offset(cx + 8.dp.toPx(), y(0.0)), 1.dp.toPx())
            drawLine(Palette.style, Offset(cx, y(0.0)), Offset(cx, y(db)), 4.dp.toPx(), StrokeCap.Round)
            val w = 22.dp.toPx(); val h = 10.dp.toPx()
            drawRoundRect(
                if (selected) Palette.style else scheme.onSurfaceVariant,
                Offset(cx - w / 2, y(db) - h / 2), Size(w, h), CornerRadius(h / 2),
            )
        }
        Text(shortHz(fc), style = MaterialTheme.typography.labelSmall, color = scheme.onSurfaceVariant, textAlign = TextAlign.Center)
    }
}

/** Compact band label: 63, 250, 1k, 1.6k, 12.5k. */
fun shortHz(f: Double): String = when {
    f >= 1000 -> (f / 1000).let { if (it == it.toInt().toDouble()) "${it.toInt()}k" else String.format("%.1fk", it) }
    f == f.toInt().toDouble() -> f.toInt().toString()
    else -> String.format("%.1f", f)
}

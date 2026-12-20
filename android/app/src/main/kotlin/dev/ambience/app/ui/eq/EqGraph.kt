package dev.ambience.app.ui.eq

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.ambience.app.ui.LogAxes
import dev.ambience.app.ui.Palette
import dev.ambience.app.ui.drawAxes
import dev.ambience.app.ui.drawCurve
import kotlin.math.abs
import kotlin.math.hypot

/** A draggable point: a fader top (Simple) or a band (Advanced). */
data class EqHandle(val fc: Double, val db: Double, val enabled: Boolean = true)

/** What a touch on the graph does; implemented by the editor screen. */
interface EqGraphActions {
    fun select(index: Int?)
    /** Live move while the finger is down. In Simple mode [fc] is ignored. */
    fun move(index: Int, fc: Double, db: Double)
    /** Finger lifted after a move: the edit is complete. */
    fun release()
    /** Double-tap on empty graph (Advanced mode only). */
    fun add(fc: Double, db: Double)
}

const val GRAPH_DB = 15.0

/**
 * Interactive EQ curve. Simple mode: touch anywhere and the nearest fader follows the
 * finger (sweep sideways to paint a curve). Advanced mode: drag a numbered point to move
 * its band; double-tap empty space to add one. Empty-space drags in Advanced mode are left
 * to the page so it still scrolls.
 */
@Composable
fun EqGraph(
    freqs: DoubleArray,
    curve: DoubleArray,
    backdrop: DoubleArray?,
    handles: List<EqHandle>,
    selected: Int?,
    simple: Boolean,
    actions: EqGraphActions,
    modifier: Modifier = Modifier,
) {
    val measurer = rememberTextMeasurer()
    val scheme = MaterialTheme.colorScheme
    val grid = scheme.onSurface.copy(alpha = 0.12f)
    val label = scheme.onSurface.copy(alpha = 0.6f)
    val currentHandles by rememberUpdatedState(handles)
    val currentSimple by rememberUpdatedState(simple)
    val currentActions by rememberUpdatedState(actions)
    val lastTap = remember { longArrayOf(0L) }

    Canvas(
        modifier.fillMaxWidth().height(260.dp).pointerInput(Unit) {
            val hitRadius = 28.dp.toPx()
            awaitEachGesture {
                val down = awaitFirstDown()
                val axes = LogAxes(size.width.toFloat(), size.height.toFloat(), -GRAPH_DB, GRAPH_DB)
                val hs = currentHandles
                val isSimple = currentSimple
                fun nearestByX(x: Float) = hs.indices.minByOrNull { abs(axes.x(hs[it].fc) - x) }
                fun hit(p: Offset) = hs.indices
                    .map { it to hypot(axes.x(hs[it].fc) - p.x, axes.y(hs[it].db) - p.y) }
                    .filter { it.second <= hitRadius }.minByOrNull { it.second }?.first
                var target = if (isSimple) nearestByX(down.position.x) else hit(down.position)
                if (target != null) {
                    down.consume()
                    currentActions.select(target)
                    if (isSimple) currentActions.move(target, hs[target].fc, axes.dbAt(down.position.y))
                }
                var moved = false
                while (true) {
                    val event = awaitPointerEvent()
                    val change = event.changes.firstOrNull { it.id == down.id } ?: break
                    if (!change.pressed) break
                    if (target == null) continue
                    change.consume()
                    moved = true
                    val p = change.position
                    if (isSimple) {
                        target = nearestByX(p.x) ?: target
                        currentActions.select(target)
                        currentActions.move(target, hs[target].fc, axes.dbAt(p.y))
                    } else {
                        currentActions.move(target, axes.freqAt(p.x), axes.dbAt(p.y))
                    }
                }
                if (target != null) {
                    currentActions.release()
                } else if (!moved && !isSimple) {
                    val now = System.currentTimeMillis()
                    if (now - lastTap[0] < viewConfiguration.doubleTapTimeoutMillis) {
                        currentActions.add(axes.freqAt(down.position.x), axes.dbAt(down.position.y))
                        lastTap[0] = 0L
                    } else {
                        currentActions.select(null)
                        lastTap[0] = now
                    }
                }
            }
        },
    ) {
        val axes = LogAxes(size.width, size.height, -GRAPH_DB, GRAPH_DB)
        drawAxes(axes, measurer, grid, label)
        backdrop?.let { drawCurve(axes, freqs, it, Palette.correction.copy(alpha = 0.7f), 2f, dashed = true) }
        if (freqs.isNotEmpty()) {
            val fill = Path().apply {
                moveTo(axes.x(freqs.first()), axes.y(0.0))
                freqs.indices.forEach { lineTo(axes.x(freqs[it]), axes.y(curve[it])) }
                lineTo(axes.x(freqs.last()), axes.y(0.0))
                close()
            }
            drawPath(fill, Palette.style.copy(alpha = 0.18f))
        }
        drawCurve(axes, freqs, curve, Palette.style, 3.5f)
        val small = simple && handles.size > 15
        handles.forEachIndexed { i, h ->
            val c = Offset(axes.x(h.fc), axes.y(h.db))
            val isSel = i == selected
            val r = (if (simple) (if (small) 5.dp else 7.dp) else 11.dp).toPx() * (if (isSel) 1.35f else 1f)
            if (isSel) drawLine(Palette.style.copy(alpha = 0.4f), Offset(c.x, 0f), Offset(c.x, size.height), 1.5f)
            drawCircle(if (h.enabled) Palette.style else scheme.surface, r, c)
            drawCircle(if (isSel) scheme.onSurface else Palette.style, r, c, style = Stroke(2.dp.toPx()))
            if (!simple) {
                val t = measurer.measure("${i + 1}", TextStyle(fontSize = 11.sp, color = if (h.enabled) Color.White else Palette.style))
                drawText(t, topLeft = Offset(c.x - t.size.width / 2f, c.y - t.size.height / 2f))
            }
        }
    }
}

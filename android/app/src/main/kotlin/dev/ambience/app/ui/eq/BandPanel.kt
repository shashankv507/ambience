package dev.ambience.app.ui.eq

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.ambience.app.ui.fmtDb
import dev.ambience.app.ui.fmtHz
import dev.ambience.dsp.Biquad
import dev.ambience.dsp.FilterSpec
import kotlin.math.exp
import kotlin.math.ln

/** Edits to one band: [live] while a slider moves, false when the edit is complete. */
interface BandActions {
    fun change(spec: FilterSpec, live: Boolean)
    fun select(index: Int)
    fun delete()
}

/** The selected band of an Advanced-mode EQ, in plain words. */
@Composable
fun BandPanel(index: Int, count: Int, spec: FilterSpec, actions: BandActions, modifier: Modifier = Modifier) {
    val kind = BandKind.of(spec)
    Column(modifier.padding(horizontal = 16.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconButton({ actions.select((index - 1 + count) % count) }, enabled = count > 1) {
                Icon(Icons.AutoMirrored.Filled.KeyboardArrowLeft, "Previous band")
            }
            Text("Band ${index + 1} of $count", style = MaterialTheme.typography.titleMedium)
            IconButton({ actions.select((index + 1) % count) }, enabled = count > 1) {
                Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, "Next band")
            }
            Spacer(Modifier.weight(1f))
            Text("On", style = MaterialTheme.typography.bodySmall)
            Spacer(Modifier.width(6.dp))
            Switch(spec.enabled, { actions.change(spec.copy(enabled = it), false) })
            IconButton(actions::delete) { Icon(Icons.Filled.Delete, "Delete band") }
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            BandKind.entries.forEach { k ->
                FilterChip(k == kind, { if (k != kind) actions.change(k.applyTo(spec), false) }, label = { Text(k.label) })
            }
        }
        LabeledSlider("Frequency", fmtHz(spec.fc), ln(spec.fc).toFloat(), ln(EqDraft.MIN_HZ).toFloat()..ln(EqDraft.MAX_HZ).toFloat(),
            onChange = { actions.change(spec.copy(fc = EqDraft.snapFreq(exp(it.toDouble()))), true) }, onDone = { actions.change(spec, false) })
        if (kind.hasGain) {
            LabeledSlider("Boost / cut", fmtDb(spec.gainDb), spec.gainDb.toFloat(), -EqDraft.MAX_GAIN_DB.toFloat()..EqDraft.MAX_GAIN_DB.toFloat(),
                onChange = { actions.change(spec.copy(gainDb = EqDraft.snapGain(it.toDouble())), true) }, onDone = { actions.change(spec, false) })
        }
        when {
            kind.isCut -> Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("Steepness", Modifier.width(96.dp), style = MaterialTheme.typography.bodySmall)
                listOf(2 to "Gentle · 12 dB/oct", 4 to "Steep · 24 dB/oct").forEach { (order, text) ->
                    FilterChip(spec.order == order, { actions.change(spec.copy(order = order), false) }, label = { Text(text) })
                }
            }
            kind == BandKind.BASS_SHELF || kind == BandKind.TREBLE_SHELF ->
                LabeledSlider("Slope", String.format("Q %.2f", spec.q), ln(spec.q).toFloat(), ln(0.4f)..ln(2f), hint = "gentle → steep",
                    onChange = { actions.change(spec.copy(q = round2(exp(it.toDouble()))), true) }, onDone = { actions.change(spec, false) })
            else -> {
                // Slider runs narrow → wide, so it is -ln(Q).
                val oct = Biquad.qToOctaveBandwidth(spec.q)
                LabeledSlider("Width", String.format("%.2f oct · Q %.2f", oct, spec.q), -ln(spec.q).toFloat(), -ln(12f)..-ln(0.3f),
                    hint = "narrow → wide",
                    onChange = { actions.change(spec.copy(q = round2(exp(-it.toDouble()))), true) }, onDone = { actions.change(spec, false) })
            }
        }
    }
}

private fun round2(v: Double) = Math.round(v * 100) / 100.0

@Composable
private fun LabeledSlider(
    label: String,
    value: String,
    position: Float,
    range: ClosedFloatingPointRange<Float>,
    onChange: (Float) -> Unit,
    onDone: () -> Unit,
    hint: String? = null,
) {
    Column(Modifier.padding(top = 6.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(label, style = MaterialTheme.typography.bodyMedium)
            hint?.let { Text("  ($it)", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
            Spacer(Modifier.weight(1f))
            Text(value, style = MaterialTheme.typography.bodyMedium)
        }
        Slider(position.coerceIn(range), onChange, valueRange = range, onValueChangeFinished = onDone)
    }
}

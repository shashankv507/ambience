package dev.ambience.app.ui

import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.ambience.app.measure.ToneCheck
import dev.ambience.app.measure.ToneResult

/** The broad tone layer (ADR_006): speaker coloration and overall balance above the boom region. */
@Composable
internal fun ToneSection(t: ToneResult?) {
    Section(if (t == null) "Tone correction" else "Tone correction (${fmtHz(t.fMinHz)} – ${fmtHz(t.fMaxHz)})") {
        if (t == null) {
            Text("This speaker's usable range starts too high to judge its tonal balance, so no tone correction was made.",
                style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 8.dp))
            return@Section
        }
        val m = t.metrics
        Text(
            "Deviation from target: ${"%.1f".format(m["rms_before_db"] ?: 0.0)} → ${"%.1f".format(m["rms_after_db"] ?: 0.0)} dB RMS. " +
                "Only wide, gentle filters: boosts at most +2 dB, judged on 1/3-octave smoothing so it fixes the speaker's " +
                "character, not details that change when you move.",
            style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(top = 8.dp),
        )
        CurveGraph(
            listOf(Series("Measured", t.measured.freqs, t.measured.db, Palette.measured, width = 1.8f),
                Series("Target", t.target.freqs, t.target.db, Palette.target, dashed = true, width = 1.5f),
                Series("Corrected", t.predicted.freqs, t.predicted.db, Palette.predicted, width = 2.2f)),
            Modifier.padding(top = 8.dp), yMin = autoMin(listOf(t.measured.db, t.target.db)), yMax = autoMax(listOf(t.measured.db)),
        )
        if (t.fMaxHz <= 5000.0 + 1e-6) {
            Text("Treble above ${fmtHz(t.fMaxHz)} is left alone: the phone's own mic isn't accurate enough up there " +
                "to correct it without a calibration file.", style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.padding(top = 4.dp))
        }
        if (t.filters.filters.isEmpty()) {
            Text("Already close to the target: nothing to change.", style = MaterialTheme.typography.bodySmall)
        } else {
            Text("Filters (${t.filters.filters.size}):", style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(top = 8.dp))
            t.filters.filters.forEach { f ->
                Text("${fmtHz(f.fc)}  ${fmtDb(f.gainDb)}  Q ${"%.1f".format(f.q)}", style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}

@Composable
internal fun ToneCheckSection(v: ToneCheck) {
    Section(if (v.improved) "Check: tone closer to target" else "Check: tone not measurably closer") {
        Text("Deviation from target: ${"%.1f".format(v.rmsBeforeDb)} → ${"%.1f".format(v.rmsAfterDb)} dB RMS · " +
            "matches prediction within ${"%.1f".format(v.predictionErrorDb)} dB", style = MaterialTheme.typography.bodyMedium)
        CurveGraph(listOf(Series("Before", v.before.freqs, v.before.db, Palette.measured, width = 1.6f),
            Series("Predicted", v.predicted.freqs, v.predicted.db, Palette.target, dashed = true, width = 1.5f),
            Series("Measured with correction", v.after.freqs, v.after.db, Palette.predicted, width = 2.2f)),
            Modifier.padding(top = 8.dp), yMin = autoMin(listOf(v.before.db, v.after.db)), yMax = autoMax(listOf(v.before.db, v.after.db)))
    }
}

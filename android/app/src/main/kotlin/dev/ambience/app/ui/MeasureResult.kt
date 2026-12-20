package dev.ambience.app.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.ambience.acoustics.analysis.Severity
import dev.ambience.app.measure.MeasureUi
import dev.ambience.app.measure.MeasureViewModel

@Composable
internal fun ResultStep(vm: MeasureViewModel, ui: MeasureUi, onClose: () -> Unit) {
    val r = ui.result ?: return
    val m = r.metrics
    val modalEmpty = r.lowLimitHz != null && r.lowLimitHz >= r.upperHz
    Section("Room boom correction (up to ${fmtHz(r.upperHz)})") {
        if (modalEmpty) {
            Text("This speaker barely plays below ${fmtHz(r.lowLimitHz!!)}, so there is no boom range to correct. " +
                "The tone correction below does the work.", style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 8.dp))
            return@Section
        }
        Text(
            "Peaks above target: ${"%.1f".format(m["peak_rms_before_db"] ?: 0.0)} → ${"%.1f".format(m["peak_rms_after_db"] ?: 0.0)} dB RMS " +
                "(worst ${"%.1f".format(m["max_peak_before_db"] ?: 0.0)} → ${"%.1f".format(m["max_peak_after_db"] ?: 0.0)} dB)",
            style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(top = 8.dp),
        )
        CurveGraph(
            listOf(Series("Measured", r.measured.freqs, r.measured.db, Palette.measured, width = 1.8f),
                Series("Target", r.target.freqs, r.target.db, Palette.target, dashed = true, width = 1.5f),
                Series("Corrected", r.predicted.freqs, r.predicted.db, Palette.predicted, width = 2.2f)),
            Modifier.padding(top = 8.dp), yMin = autoMin(listOf(r.target.db)) + 6, yMax = autoMax(listOf(r.measured.db)),
        )
        if (r.averageUncertainty.isNotEmpty()) Text(
            "How sure: " + r.averageUncertainty.joinToString(" · ") { (n, u) -> "${regionLabel(n)} ±${"%.1f".format(u)} dB" } +
                ". Only features larger than twice this were corrected; more positions narrow it.",
            style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 4.dp))
        Text("Filters (${r.filters.filters.size}):", style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(top = 8.dp))
        r.filters.filters.forEach { f ->
            Text("${fmtHz(f.fc)}  ${fmtDb(f.gainDb)}  Q ${"%.1f".format(f.q)}", style = MaterialTheme.typography.bodySmall)
        }
        r.lowLimitHz?.let {
            Text("Nothing is boosted below ${fmtHz(it)} (the speaker/microphone limit).", style = MaterialTheme.typography.bodySmall)
        }
    }
    ToneSection(r.tone)
    Section("What we found") {
        r.findings.forEach { fd ->
            val mark = when (fd.severity) { Severity.WARNING -> "‼"; Severity.NOTICE -> "!"; Severity.INFO -> "•" }
            Text("$mark ${fd.title}", style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(top = 8.dp))
            Text(fd.detail, style = MaterialTheme.typography.bodySmall)
            fd.suggestion?.let { Text("→ $it", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.secondary) }
        }
    }
    Section("Save") {
        var name by remember(r.name) { mutableStateOf(r.name) }
        OutlinedTextField(name, { name = it }, label = { Text("Profile name") }, singleLine = true,
            modifier = Modifier.fillMaxWidth().padding(top = 8.dp), enabled = ui.savedProfileId == null)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(top = 12.dp)) {
            if (ui.savedProfileId == null) {
                OutlinedButton({ vm.analyze(name) }, enabled = ui.busy == null && name != r.name) { Text("Rename") }
                Button(vm::saveProfile, enabled = ui.busy == null) { Text("Save and use for ${ui.outputName}") }
            } else {
                Button(vm::verify, enabled = ui.busy == null) { Text(if (ui.verify == null) "Check result" else "Check again") }
                OutlinedButton(onClose, enabled = ui.busy == null) { Text("Done") }
            }
        }
        if (ui.savedProfileId != null && ui.verify == null) {
            Text("Saved and switched on. \"Check result\" plays one more sweep from your main position with the room and tone corrections active.",
                style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 6.dp))
        }
    }
    ui.verify?.let { v ->
        Section(if (v.improved) "Check: correction works" else "Check: no improvement measured") {
            Text("Peaks above target: ${"%.1f".format(v.peakRmsBeforeDb)} → ${"%.1f".format(v.peakRmsAfterDb)} dB RMS · " +
                "matches prediction within ${"%.1f".format(v.predictionErrorDb)} dB", style = MaterialTheme.typography.bodyMedium)
            CurveGraph(listOf(Series("Before", v.before.freqs, v.before.db, Palette.measured, width = 1.6f),
                Series("Predicted", v.predicted.freqs, v.predicted.db, Palette.target, dashed = true, width = 1.5f),
                Series("Measured with correction", v.after.freqs, v.after.db, Palette.predicted, width = 2.2f)),
                Modifier.padding(top = 8.dp), yMin = autoMin(listOf(v.before.db)), yMax = autoMax(listOf(v.before.db)))
            v.regions.forEach { Text(regionCheckLine(it), style = MaterialTheme.typography.bodySmall) }
            if (!v.improved) Text("Single-position checks vary; if it sounds better, trust your ears, or measure again with more positions.",
                style = MaterialTheme.typography.bodySmall)
        }
        v.tone?.let { ToneCheckSection(it) }
    }
}

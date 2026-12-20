package dev.ambience.app.ui

import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import dev.ambience.app.measure.EngineCheckViewModel

/** Diagnostics: measure how the phone's EQ engine really applies the bands (ADR_008). */
@Composable
internal fun EngineCheckSection(outputName: String) {
    val vm: EngineCheckViewModel = viewModel()
    val ui by vm.ui.collectAsStateWithLifecycle()
    var confirm by remember { mutableStateOf(false) }
    val small = MaterialTheme.typography.bodySmall
    Section("Engine check") {
        Text(
            "Checks that the phone applies the EQ the way Ambience assumes. Plays three 5-second test sweeps " +
                "on $outputName while the mic listens. Keep the phone still and the room quiet.",
            style = small, modifier = Modifier.padding(top = 8.dp),
        )
        ui.busy?.let { busy ->
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 8.dp)) {
                CircularProgressIndicator(Modifier.padding(end = 12.dp))
                Text(busy)
            }
        } ?: Button({ confirm = true }, Modifier.padding(top = 8.dp)) { Text("Run engine check") }
        ui.error?.let { Text("Failed: $it", color = MaterialTheme.colorScheme.error, style = small) }
        ui.result?.let { r ->
            val verdict = when (r.verdict) {
                "step" -> "Bands are applied as steps: matches what Ambience assumes."
                "linear" -> "Bands blend smoothly between centres: Ambience's renderer should account for this."
                "inconclusive" -> "Inconclusive: the measurement was too noisy to tell. Try a quieter room or a bit more volume."
                else -> "The engine's output doesn't match either model. The recordings were saved for analysis."
            }
            Text(verdict, style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(top = 8.dp))
            CurveGraph(
                listOf(
                    Series("Measured", r.freqs, r.measuredDb, Palette.measured, width = 2.2f),
                    Series("Steps", r.freqs, r.modelDb.getValue("step"), Palette.target, dashed = true, width = 1.5f),
                    Series("Blended", r.freqs, r.modelDb.getValue("linear"), Palette.predicted, dashed = true, width = 1.5f),
                ),
                Modifier.padding(top = 8.dp), yMin = -12.0, yMax = 6.0,
            )
            Text(
                "Error where the models differ: steps ${"%.2f".format(r.rmsDb["step"])} dB, blended ${"%.2f".format(r.rmsDb["linear"])} dB. " +
                    "Measurement noise (two EQ-off runs): ${"%.2f".format(ui.repeatabilityDb ?: 0.0)} dB.",
                style = small,
            )
            if (ui.repeatabilityByRegion.isNotEmpty()) Text(
                "EQ-off runs differ by: " + ui.repeatabilityByRegion.joinToString(" · ") { (r, v) -> "${regionLabel(r)} ${"%.1f".format(v)} dB" },
                style = small)
            ui.savedTo?.let { Text("Saved: $it", style = MaterialTheme.typography.labelSmall) }
        }
    }
    if (confirm) {
        AlertDialog(
            onDismissRequest = { confirm = false },
            title = { Text("Play test sweeps?") },
            text = { Text("About a minute of rising tones on $outputName (three groups of three sweeps). Set a moderate volume first.") },
            confirmButton = { TextButton({ confirm = false; vm.run() }) { Text("Play") } },
            dismissButton = { TextButton({ confirm = false }) { Text("Cancel") } },
        )
    }
}

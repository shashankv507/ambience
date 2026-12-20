package dev.ambience.app.ui

import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import dev.ambience.app.measure.StabilityCheckViewModel

/** Diagnostics: does the measurement chain hold steady across one unbroken playback? */
@Composable
internal fun StabilitySection(outputName: String) {
    val vm: StabilityCheckViewModel = viewModel()
    val ui by vm.ui.collectAsStateWithLifecycle()
    val small = MaterialTheme.typography.bodySmall
    Section("Stability test") {
        Text("Plays ${StabilityCheckViewModel.REPEATS} sweeps without a break on $outputName (about a minute, EQ off) " +
            "and shows how far each drifts from the first. Keep the phone still and the room quiet.", style = small)
        if (ui.busy) {
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 8.dp)) {
                CircularProgressIndicator(Modifier.padding(end = 12.dp)); Text("Playing sweeps…")
            }
        } else {
            Button(vm::run, Modifier.padding(top = 8.dp)) { Text("Run stability test") }
        }
        ui.error?.let { Text("Failed: $it", color = MaterialTheme.colorScheme.error, style = small) }
        ui.points.forEach { p ->
            Text("Sweep ${p.index} (${"%.0f".format(p.startS)} s): ${"%.2f".format(p.deviationDb)} dB from first, " +
                "arrives after ${"%.0f".format(p.delayMs)} ms", style = small)
        }
    }
}

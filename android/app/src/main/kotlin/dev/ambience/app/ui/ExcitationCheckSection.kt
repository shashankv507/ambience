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
import dev.ambience.acoustics.session.Difference
import dev.ambience.acoustics.session.ExcitationCheckResult
import dev.ambience.app.measure.ExcitationCheckViewModel

/** Diagnostics: does the chain treat a sweep like a dense, music-like signal? (PLAN_002 P5) */
@Composable
internal fun ExcitationCheckSection(outputName: String) {
    val vm: ExcitationCheckViewModel = viewModel()
    val ui by vm.ui.collectAsStateWithLifecycle()
    val small = MaterialTheme.typography.bodySmall
    Section("Test-sound check") {
        Text("Plays sweeps, then pink noise, then a set of steady tones on $outputName (about ${"%.0f".format(vm.durationS)} s, " +
            "EQ off) and compares what each measures. If they agree, sweeps are a fair stand-in for music on this " +
            "speaker; if not, Bluetooth or the speaker treats them differently. Keep the phone still.", style = small)
        val busy = ui.busy
        if (busy != null) {
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 8.dp)) {
                CircularProgressIndicator(Modifier.padding(end = 12.dp)); Text(busy)
            }
        } else {
            Button(vm::run, Modifier.padding(top = 8.dp)) { Text("Run test-sound check") }
        }
        ui.error?.let { Text("Failed: $it", color = MaterialTheme.colorScheme.error, style = small) }
        ui.result?.let { r -> excitationLines(r).forEach { Text(it, style = small, modifier = Modifier.padding(top = 2.dp)) } }
    }
}

internal fun excitationLines(r: ExcitationCheckResult): List<String> = buildList {
    add(if (r.verdict == "agree") "Sweeps, noise and tones agree: the measurement is not fooled by the test sound."
        else "They differ in " + r.regions.filter { it.differs }.joinToString(" and ") { regionLabel(it.name).lowercase() } +
            ": this chain treats test sounds differently. A music-like measurement would be more faithful there.")
    r.regions.forEach { g ->
        add("${regionLabel(g.name)}: noise ${diff(g.pink)}, tones ${diff(g.multitone)} vs sweep (limit ±${"%.1f".format(g.pink?.limitDb ?: 0.5)} dB)")
        g.gap?.let {
            val nl = (if (it.nonlinearLimited) "≤ " else "") + "${"%.0f".format(it.nonlinearDb)} dB"
            add("   between tones: distortion/codec $nl, noise ${"%.0f".format(it.noiseDb)} dB")
        }
    }
    add("Level: noise ${signed(r.offsetDb["pink"])} dB, tones ${signed(r.offsetDb["multitone"])} dB vs sweep · clock drift " +
        r.driftPpm.entries.joinToString(" / ") { "${it.key} ${"%.0f".format(it.value)}" } + " ppm")
}

private fun diff(d: Difference?) = d?.let { signed(it.medianDb) + " dB" + if (it.differs) " ✗" else "" } ?: "–"

private fun signed(v: Double?) = v?.let { (if (it >= 0) "+" else "") + "%.1f".format(it) } ?: "–"

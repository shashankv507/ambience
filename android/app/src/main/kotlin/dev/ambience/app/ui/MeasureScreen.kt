package dev.ambience.app.ui

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.ambience.app.measure.LevelVerdict
import dev.ambience.app.measure.MeasureUi
import dev.ambience.app.measure.MeasureViewModel
import dev.ambience.app.measure.Step
import dev.ambience.app.measure.Sweeps

@Composable
fun MeasureScreen(vm: MeasureViewModel, onClose: () -> Unit, modifier: Modifier = Modifier) {
    val ui by vm.ui.collectAsStateWithLifecycle()
    Column(modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(8.dp)) {
            IconButton({ if (ui.step == Step.PREPARE) onClose() else vm.back() }, enabled = ui.busy == null) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back")
            }
            Column(Modifier.weight(1f)) {
                Text("Measure room", style = MaterialTheme.typography.titleLarge)
                Text("Step ${ui.step.ordinal + 1} of 4 · ${ui.outputName}", style = MaterialTheme.typography.bodySmall)
            }
            TextButton(onClose, enabled = ui.busy == null) { Text("Close") }
        }
        ui.busy?.let { BusyCard(it, ui) }
        when (ui.step) {
            Step.PREPARE -> PrepareStep(vm, ui)
            Step.LEVEL -> LevelStep(vm, ui)
            Step.POSITIONS -> PositionsStep(vm, ui)
            Step.RESULT -> ResultStep(vm, ui, onClose)
        }
        Spacer(Modifier.padding(12.dp))
    }
    ui.error?.let { msg ->
        AlertDialog(onDismissRequest = vm::dismissError, confirmButton = { TextButton(vm::dismissError) { Text("OK") } },
            title = { Text("Measurement problem") }, text = { Text(msg) })
    }
}

@Composable
private fun BusyCard(text: String, ui: MeasureUi) = Section(text) {
    val lvl = ui.input
    if (lvl != null) {
        LinearProgressIndicator({ lvl.progress }, Modifier.fillMaxWidth().padding(top = 8.dp))
        // meter: -60..0 dBFS
        LinearProgressIndicator({ ((lvl.peakDbfs + 60) / 60).toFloat().coerceIn(0f, 1f) }, Modifier.fillMaxWidth().padding(top = 8.dp),
            color = if (lvl.peakDbfs > -3) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.secondary)
        Text("Mic level ${"%.0f".format(lvl.peakDbfs)} dBFS · keep quiet while the sweep plays", style = MaterialTheme.typography.bodySmall)
    } else {
        LinearProgressIndicator(Modifier.fillMaxWidth().padding(top = 8.dp))
    }
}

@Composable
private fun PrepareStep(vm: MeasureViewModel, ui: MeasureUi) {
    val context = LocalContext.current
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) vm.checkLevel()
    }
    Section("Before you start") {
        Text(
            "• Play through the speaker you want to correct (now: ${ui.outputName}).\n" +
                "• Set the speaker's own settings (EQ/mode switches, level knob) the way you normally use them, and keep them there.\n" +
                "• Turn off Samsung sound effects (Settings → Sounds and vibration → Sound quality and effects: Dolby Atmos, Equaliser).\n" +
                "• Quiet room: no fans, no talking. Ambience pauses its own EQ during each sweep.\n" +
                "• Start with the volume low: the test is a rising whistle from deep bass to treble.\n" +
                "• Each spot plays a short warm-up and two full sweeps (about 20 s); keep the phone still until they finish.",
            style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(top = 8.dp),
        )
        Text("Microphone: ${ui.micDescription}", style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 8.dp))
        Button({
            if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) vm.checkLevel()
            else permission.launch(Manifest.permission.RECORD_AUDIO)
        }, enabled = ui.busy == null, modifier = Modifier.padding(top = 12.dp)) { Text("Test level") }
    }
}

@Composable
private fun LevelStep(vm: MeasureViewModel, ui: MeasureUi) {
    val lvl = ui.level ?: return
    Section(when (lvl.verdict) {
        LevelVerdict.GOOD -> "Level: good"; LevelVerdict.TOO_LOUD -> "Level: too loud"
        LevelVerdict.TOO_QUIET -> "Level: too quiet"; LevelVerdict.NO_SIGNAL -> "No test sound detected"
        LevelVerdict.LIMITED -> "Level: best possible here"
    }) {
        Text(lvl.detail, modifier = Modifier.padding(top = 8.dp))
        lvl.rangeNote?.let { Text(it, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(top = 8.dp)) }
        val low = lvl.lowSnrDb?.let { s -> " · above noise from ${"%.0f".format(lvl.lowestBandHz)} Hz: ${"%.0f".format(s)} dB" } ?: ""
        Text("Peak ${"%.0f".format(lvl.peakDbfs)} dBFS$low", style = MaterialTheme.typography.bodySmall)
        ui.noise?.let { n -> noiseLines(n).forEach { Text(it, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 4.dp)) } }
        ui.sweepPlan?.let { Text(it, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 4.dp)) }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(top = 12.dp)) {
            OutlinedButton(vm::checkLevel, enabled = ui.busy == null) { Text("Test again") }
            Button({ vm.goTo(Step.POSITIONS) }, enabled = ui.busy == null && lvl.verdict != LevelVerdict.NO_SIGNAL && lvl.verdict != LevelVerdict.TOO_LOUD) {
                Text("Continue")
            }
        }
    }
}

@Composable
private fun PositionsStep(vm: MeasureViewModel, ui: MeasureUi) {
    Section("Where to hold the phone") {
        Text(
            "Hold the phone at ear height where you listen or play (e.g. on the drum throne), microphone end up, " +
                "away from your body. Measure ${Sweeps.RECOMMENDED_POSITIONS} spots about 30–50 cm apart around that place. " +
                "Bass booms change from spot to spot; averaging finds what is really the room.",
            style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(top = 8.dp),
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(top = 12.dp)) {
            Button(vm::measurePosition, enabled = ui.busy == null) { Text("Measure position ${ui.positions.size + 1}") }
            OutlinedButton({ vm.analyze(defaultName(ui.outputName)) }, enabled = ui.busy == null && ui.positions.isNotEmpty()) { Text("Analyse") }
        }
        if (ui.positions.size in 1 until 3) Text("Tip: 3 or more positions give a much more reliable correction.",
            style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 6.dp))
    }
    if (ui.positions.isNotEmpty()) {
        Section("Measured") {
            val colors = listOf(Palette.total, Palette.correction, Palette.style, Palette.measured, Palette.protection)
            CurveGraph(ui.positions.mapIndexed { i, p -> Series(p.label, p.curve.freqs, p.curve.db, colors[i % colors.size], width = 1.6f) },
                Modifier.padding(top = 8.dp), yMin = autoMin(ui.positions.map { it.curve.db }), yMax = autoMax(ui.positions.map { it.curve.db }))
            ui.positions.forEach { p ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("${p.label}: " + if (p.ok) "good" else "check", style = MaterialTheme.typography.bodyMedium)
                        val delay = p.quality.delayS?.let { " · delay ${"%.0f".format(it * 1000)} ms" } ?: ""
                        val repeat = p.quality.repeatRmsDb?.let { " · ${p.quality.sweeps} sweeps agree within ${"%.1f".format(it)} dB" } ?: ""
                        Text("SNR ${"%.0f".format(p.quality.irSnrDb)} dB$delay$repeat", style = MaterialTheme.typography.bodySmall)
                        uncertaintyLine(p.quality.regions)?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                        distortionLine(p.quality.regions)?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                        driftLine(p.quality)?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                        p.quality.issues.forEach { Text(it, color = MaterialTheme.colorScheme.secondary, style = MaterialTheme.typography.bodySmall) }
                        if (p.playbacks > 1) Text("${p.playbacks} playbacks merged", style = MaterialTheme.typography.bodySmall)
                        p.topUp?.let { t ->
                            Text(topUpLine(t), style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 4.dp))
                            OutlinedButton({ vm.topUp(p.label) }, enabled = ui.busy == null) { Text(topUpButton(t)) }
                        }
                    }
                    TextButton({ vm.removePosition(p.label) }, enabled = ui.busy == null) { Text("Remove") }
                }
            }
        }
    }
}

internal fun defaultName(output: String) = "$output room " + java.time.LocalDate.now()

internal fun autoMin(curves: List<DoubleArray>): Double = (curves.flatMap { it.filterIndexed { i, _ -> i % 4 == 0 }.toList() }.sorted()
    .let { if (it.isEmpty()) 0.0 else it[it.size / 2] } - 30).let { kotlin.math.floor(it / 6) * 6 }

internal fun autoMax(curves: List<DoubleArray>): Double = (curves.flatMap { it.toList() }.maxOrNull() ?: 0.0).let { kotlin.math.ceil((it + 3) / 6) * 6 }

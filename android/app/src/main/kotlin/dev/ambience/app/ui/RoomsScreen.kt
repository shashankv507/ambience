package dev.ambience.app.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import dev.ambience.app.AppViewModel
import dev.ambience.app.measure.MeasureViewModel
import dev.ambience.data.StoredProfile

@Composable
fun RoomsScreen(vm: AppViewModel, toast: (String) -> Unit, modifier: Modifier = Modifier) {
    val profiles by vm.repository.profiles.collectAsStateWithLifecycle()
    val active by vm.active.collectAsStateWithLifecycle()
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) vm.importProfile(uri, toast)
    }
    var measureRun by rememberSaveable { mutableStateOf<Int?>(null) }
    var runs by rememberSaveable { mutableStateOf(0) }
    measureRun?.let { run ->
        val mvm: MeasureViewModel = viewModel(key = "measure-$run")
        MeasureScreen(mvm, onClose = { measureRun = null }, modifier)
        return
    }
    Column(modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
        Text("Room profiles", style = MaterialTheme.typography.headlineSmall, modifier = Modifier.padding(16.dp))
        Text(
            "Measure how ${active.device.name} sounds in this room with the phone's microphone. Ambience finds the " +
                "booming frequencies and builds a correction you can blend in on Home.",
            style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(horizontal = 16.dp),
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(16.dp)) {
            Button({ runs += 1; measureRun = runs }) { Text("Measure this room") }
            OutlinedButton({ picker.launch(arrayOf("application/json", "text/plain", "*/*")) }) { Text("Import profile") }
        }
        profiles.forEach { p ->
            ProfileCard(p, inUse = active.state.setupFor(active.device.key).profileId == p.id,
                onUse = { vm.updateSetup { it.copy(profileId = p.id, correctionEnabled = true) }; toast("Using \"${p.doc.name}\" for ${active.device.name}") },
                onDelete = { vm.repository.deleteProfile(p.id) })
        }
        Spacer(Modifier.padding(8.dp))
    }
}

@Composable
private fun ProfileCard(p: StoredProfile, inUse: Boolean, onUse: () -> Unit, onDelete: () -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    val d = p.doc
    Section(d.name + if (inUse) "  (in use)" else "") {
        Text("${d.positions} positions · ${d.createdUtc.take(10)} · ${d.correction.filters.size} filters",
            style = MaterialTheme.typography.bodySmall)
        val m = d.fitMetrics
        if ("peak_rms_before_db" in m) {
            Text("Peaks above target: ${"%.1f".format(m["peak_rms_before_db"])} → ${"%.1f".format(m["peak_rms_after_db"] ?: 0.0)} dB RMS",
                style = MaterialTheme.typography.bodyMedium)
        }
        val f = d.measured.freqs.toDoubleArray()
        CurveGraph(
            listOf(
                Series("Measured", f, d.measured.magnitudeDb.toDoubleArray(), Palette.measured, width = 1.8f),
                Series("Target", f, d.targetDb.toDoubleArray(), Palette.target, dashed = true, width = 1.5f),
                Series("Corrected", d.predicted.freqs.toDoubleArray(), d.predicted.magnitudeDb.toDoubleArray(), Palette.predicted, width = 1.8f),
            ),
            Modifier.padding(top = 8.dp),
            yMin = (d.targetDb.median() - 24), yMax = (d.targetDb.median() + 15),
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(top = 8.dp)) {
            Button(onUse, enabled = !inUse) { Text("Use for this output") }
            OutlinedButton({ expanded = !expanded }) { Text(if (expanded) "Hide findings" else "Findings (${d.report.findings.size})") }
            TextButton(onDelete) { Text("Delete") }
        }
        if (expanded) {
            d.report.findings.forEach { fd ->
                val mark = when (fd.severity) { "warning" -> "‼"; "notice" -> "!"; else -> "•" }
                Text("$mark ${fd.title}", style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(top = 8.dp))
                Text(fd.detail, style = MaterialTheme.typography.bodySmall)
                fd.suggestion?.let { Text("→ $it", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.secondary) }
            }
        }
    }
}

private fun List<Double>.median(): Double = if (isEmpty()) 0.0 else sorted()[size / 2]

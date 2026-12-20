package dev.ambience.app.ui.eq

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Undo
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import dev.ambience.app.ActiveOutput
import dev.ambience.app.AppViewModel
import dev.ambience.app.ui.Palette
import dev.ambience.app.ui.fmtDb
import dev.ambience.app.ui.fmtHz
import dev.ambience.dsp.GraphicEq
import dev.ambience.dsp.Roles

/** The custom EQ editor: graph first, faders (Simple) or a band panel (Advanced) below, heard live. */
@Composable
fun EqEditor(
    app: AppViewModel,
    styleId: String,
    onStyleId: (String) -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val vm: EqEditorViewModel = viewModel(key = "eq-editor")
    remember(styleId) { vm.open(styleId) }
    DisposableEffect(Unit) { onDispose { vm.close() } }
    BackHandler(onBack = onBack)
    val ui by vm.ui.collectAsStateWithLifecycle()
    val active by app.active.collectAsStateWithLifecycle()
    val state = ui ?: return
    // A built-in becomes a copy on first edit: keep the caller pointing at the style being edited.
    LaunchedEffect(state.styleId) { if (state.styleId != styleId) onStyleId(state.styleId) }
    val d = state.draft
    var renaming by remember { mutableStateOf(false) }

    Column(modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
        EditorTopBar(state, vm, onBack, onRename = { renaming = true })
        PreviewStatus(state, active, onTurnOn = { app.setEnabled(true) })
        SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp)) {
            listOf(true to "Simple", false to "Advanced").forEachIndexed { i, (simple, label) ->
                SegmentedButton(d.isSimple == simple, { if (d.isSimple != simple) vm.setSimple(simple) },
                    SegmentedButtonDefaults.itemShape(i, 2)) { Text(label) }
            }
        }
        if (d.isSimple) {
            Row(Modifier.padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("Bands", style = MaterialTheme.typography.bodyMedium)
                GraphicEq.BAND_COUNTS.forEach { n ->
                    FilterChip(d.gains?.size == n, { vm.apply { it.withBandCount(n) }; vm.select(null) }, label = { Text("$n") })
                }
            }
        }
        val freqs = active.curve.freqs
        val curve = remember(d, freqs) { d.filterSet().responseDb(freqs, includePreamp = false) }
        val handles = if (d.isSimple) d.centers.mapIndexed { i, fc -> EqHandle(fc, d.gains!![i]) }
        else d.bands.map { EqHandle(it.fc, if (it.type.hasGain) it.gainDb else 0.0, it.enabled) }
        EqGraph(freqs, curve, roomCorrection(active), handles, state.selected, d.isSimple, graphActions(vm),
            Modifier.padding(horizontal = 12.dp, vertical = 8.dp))
        GraphCaption(state, active)
        if (d.isSimple) {
            Faders(d.centers, d.gains!!, state.selected, faderActions(vm), Modifier.padding(top = 4.dp))
        } else {
            AdvancedControls(state, vm)
        }
        UseButton(state, active, vm)
        Spacer(Modifier.height(24.dp))
    }
    if (renaming) RenameDialog(d.name, onDone = { renaming = false; it?.let(vm::rename) })
}

@Composable
private fun PreviewStatus(state: EqEditorUi, active: ActiveOutput, onTurnOn: () -> Unit) {
    val small = MaterialTheme.typography.bodySmall
    Column(Modifier.padding(horizontal = 16.dp)) {
        if (!active.state.enabled) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("EQ is off, so changes are silent.", style = small, modifier = Modifier.weight(1f))
                TextButton(onTurnOn) { Text("Turn on") }
            }
        } else {
            val lowered = if (active.curve.preampDb < 0) " · volume lowered ${fmtDb(active.curve.preampDb)} so boosts can't clip" else ""
            Text("Playing live on ${active.device.name}$lowered", style = small, color = Palette.style)
        }
        if (state.builtIn) Text("Built-in style: your first change saves it as your own copy.", style = small)
    }
}

@Composable
private fun GraphCaption(state: EqEditorUi, active: ActiveOutput) {
    val d = state.draft
    val sel = state.selected
    val text = when {
        d.isSimple && sel != null && sel < d.centers.size -> "${fmtHz(d.centers[sel])}  ${fmtDb(d.gains!![sel])}"
        !d.isSimple && sel != null && sel < d.bands.size -> d.bands[sel].let { "${BandKind.of(it).label} · ${fmtHz(it.fc)}" +
            if (it.type.hasGain) "  ${fmtDb(it.gainDb)}" else "" }
        d.isSimple -> "Drag on the graph or a fader. Sweep sideways to draw a curve. Double-tap a fader to reset it."
        else -> "Drag a point to move it. Double-tap the graph to add a band."
    }
    Column(Modifier.padding(horizontal = 16.dp)) {
        Text(text, style = MaterialTheme.typography.bodySmall)
        if (roomCorrection(active) != null) {
            Text("Dashed: room correction, applied underneath your EQ.", style = MaterialTheme.typography.labelSmall,
                color = Palette.correction)
        }
    }
}

@Composable
private fun AdvancedControls(state: EqEditorUi, vm: EqEditorViewModel) {
    val d = state.draft
    val sel = state.selected?.takeIf { it < d.bands.size }
    if (sel != null) {
        BandPanel(sel, d.bands.size, d.bands[sel], bandActions(vm, sel))
    } else if (d.bands.isEmpty()) {
        Text("No bands yet. Add one, or switch to Simple for faders.", style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.padding(16.dp))
    }
    if (d.bands.size < EqDraft.MAX_BANDS) {
        OutlinedButton({ vm.addBand(nextBandHz(d), 0.0) }, Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
            Icon(Icons.Filled.Add, null); Text(" Add band")
        }
    }
}

@Composable
private fun UseButton(state: EqEditorUi, active: ActiveOutput, vm: EqEditorViewModel) {
    val selectedId = active.state.setupFor(active.device.key).styleId
    Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
        if (selectedId == state.styleId) {
            Icon(Icons.Filled.CheckCircle, null, tint = Palette.style)
            Text("  This is the style for ${active.device.name}", style = MaterialTheme.typography.bodyMedium)
        } else {
            Button(vm::useOnThisOutput) { Text("Use on ${active.device.name}") }
            Text("  Otherwise it stops playing when you leave.", style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.weight(1f))
        }
    }
}

/** Sum of the correction layers in the chain, drawn faintly behind the EQ; null when there are none. */
internal fun roomCorrection(active: ActiveOutput): DoubleArray? {
    val curves = active.chain.layers.filter { it.role == Roles.CORRECTION }.mapNotNull { active.curve.layerCurves[it.name] }
    if (curves.isEmpty()) return null
    return DoubleArray(active.curve.freqs.size) { i -> curves.sumOf { it[i] } }
}

/** A frequency for a new band: the middle of the widest empty stretch (log scale). */
internal fun nextBandHz(d: EqDraft): Double {
    val points = (listOf(EqDraft.MIN_HZ, EqDraft.MAX_HZ) + d.bands.map { it.fc }).sorted()
    val (a, b) = points.zipWithNext().maxBy { (x, y) -> y / x }
    return EqDraft.snapFreq(kotlin.math.sqrt(a * b))
}

@Composable
private fun EditorTopBar(state: EqEditorUi, vm: EqEditorViewModel, onBack: () -> Unit, onRename: () -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(4.dp)) {
        IconButton(onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") }
        Text(state.draft.name, style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f, fill = false))
        IconButton(onRename) { Icon(Icons.Filled.Edit, "Rename") }
        Spacer(Modifier.weight(1f))
        IconButton(vm::undo, enabled = state.canUndo) { Icon(Icons.AutoMirrored.Filled.Undo, "Undo") }
        EditorMenu(state, vm, onBack)
    }
}

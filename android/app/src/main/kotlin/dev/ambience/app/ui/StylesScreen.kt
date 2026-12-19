package dev.ambience.app.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.ambience.app.AppViewModel
import dev.ambience.data.SoundStyle
import dev.ambience.dsp.FilterKinds
import dev.ambience.dsp.FilterSpec
import dev.ambience.dsp.FilterTypes
import dev.ambience.dsp.GraphicEq
import dev.ambience.dsp.Grid
import kotlin.math.ln
import kotlin.math.exp
import kotlin.math.roundToInt

@Composable
fun StylesScreen(vm: AppViewModel, modifier: Modifier = Modifier) {
    val userStyles by vm.repository.userStyles.collectAsStateWithLifecycle()
    var editingId by rememberSaveable { mutableStateOf<String?>(null) }
    val editing = editingId?.let { id -> (vm.repository.allStyles()).firstOrNull { it.id == id } }
    if (editing != null) {
        StyleEditor(vm, editing, onBack = { editingId = null }, modifier)
        return
    }
    Column(modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
        Text("Sound styles", style = MaterialTheme.typography.headlineSmall, modifier = Modifier.padding(16.dp))
        Row(Modifier.padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button({ editingId = vm.newGraphicStyle("My graphic EQ").id }) { Text("New graphic") }
            OutlinedButton({ editingId = vm.newParametricStyle("My parametric EQ").id }) { Text("New parametric") }
        }
        (vm.repository.allStyles()).forEach { st ->
            ListItem(
                headlineContent = { Text(st.name) },
                supportingContent = {
                    Text((if (st.builtIn) "Built-in · " else "") + (if (st.isGraphic) "Graphic 10-band" else "Parametric, ${st.filters.filters.size} filters"))
                },
                modifier = Modifier.clickable { editingId = st.id },
            )
            HorizontalDivider()
        }
        if (userStyles.isEmpty()) {
            Text("Tip: open a built-in style and choose \"Duplicate\" to customise it.", style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.padding(16.dp))
        }
    }
}

@Composable
private fun StyleEditor(vm: AppViewModel, style: SoundStyle, onBack: () -> Unit, modifier: Modifier) {
    val freqs = remember { Grid.DEFAULT.freqs() }
    Column(modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(8.dp)) {
            IconButton(onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") }
            Text(style.name, style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f))
            if (!style.builtIn) {
                IconButton({ vm.repository.deleteStyle(style.id); onBack() }) { Icon(Icons.Filled.Delete, "Delete") }
            }
        }
        CurveGraph(listOf(Series("Style", freqs, style.filters.responseDb(freqs), Palette.style, width = 3f)),
            Modifier.padding(horizontal = 16.dp))
        if (style.builtIn) {
            Text("Built-in styles are read-only.", modifier = Modifier.padding(16.dp))
            Button({ vm.repository.duplicateStyle(style, "${style.name} (copy)") }, Modifier.padding(horizontal = 16.dp)) {
                Text("Duplicate to edit")
            }
            return@Column
        }
        var name by remember(style.id) { mutableStateOf(style.name) }
        OutlinedTextField(
            name, { name = it }, label = { Text("Name") }, singleLine = true,
            modifier = Modifier.fillMaxWidth().padding(16.dp),
        )
        if (name != style.name && name.isNotBlank()) {
            OutlinedButton({ vm.repository.saveStyle(style.copy(name = name, filters = style.filters.copy(name = name))) },
                Modifier.padding(horizontal = 16.dp)) { Text("Rename") }
        }
        if (style.isGraphic) GraphicEditor(vm, style) else ParametricEditor(vm, style)
    }
}

@Composable
private fun GraphicEditor(vm: AppViewModel, style: SoundStyle) {
    val gains = style.graphicGains ?: return
    GraphicEq.ISO_10_BAND.forEachIndexed { i, fc ->
        var v by remember(style.id, i) { mutableStateOf(gains[i].toFloat()) }
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(horizontal = 16.dp)) {
            Text(fmtHz(fc), Modifier.width(64.dp), style = MaterialTheme.typography.bodySmall)
            Slider(v, { v = (it * 2).roundToInt() / 2f }, valueRange = -12f..12f, modifier = Modifier.weight(1f),
                onValueChangeFinished = { vm.repository.saveStyle(style.withGraphicGains(gains.toMutableList().also { it[i] = v.toDouble() })) })
            Text(fmtDb(v.toDouble()), Modifier.width(64.dp), style = MaterialTheme.typography.bodySmall)
        }
    }
}

private val PARAM_KINDS = listOf(FilterKinds.PEAKING, FilterKinds.LOW_SHELF, FilterKinds.HIGH_SHELF, FilterKinds.HIGH_PASS,
    FilterKinds.LOW_PASS, FilterKinds.NOTCH)

@Composable
private fun ParametricEditor(vm: AppViewModel, style: SoundStyle) {
    fun save(filters: List<FilterSpec>) = vm.repository.saveStyle(style.copy(filters = style.filters.copy(filters = filters)))
    style.filters.filters.forEachIndexed { idx, spec ->
        Section("Filter ${idx + 1}") {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Picker("Type", PARAM_KINDS, spec.kind, { it.replace('_', ' ') }, { k ->
                    val t = FilterTypes.get(k)
                    save(style.filters.filters.toMutableList().also { it[idx] = spec.copy(kind = k, gainDb = if (t.hasGain) spec.gainDb else 0.0) })
                }, Modifier.weight(1f))
                IconButton({ save(style.filters.filters.filterIndexed { i, _ -> i != idx }) }) { Icon(Icons.Filled.Delete, "Remove") }
            }
            ParamSlider("Frequency", fmtHz(spec.fc), ln(spec.fc).toFloat(), ln(20f)..ln(20000f)) { v ->
                save(style.filters.filters.toMutableList().also { it[idx] = spec.copy(fc = exp(v.toDouble()).roundToInt().toDouble()) })
            }
            if (spec.type.hasGain) {
                ParamSlider("Gain", fmtDb(spec.gainDb), spec.gainDb.toFloat(), -15f..12f) { v ->
                    save(style.filters.filters.toMutableList().also { it[idx] = spec.copy(gainDb = (v * 2).roundToInt() / 2.0) })
                }
            }
            ParamSlider("Q", String.format("%.2f", spec.q), ln(spec.q).toFloat(), ln(0.3f)..ln(12f)) { v ->
                save(style.filters.filters.toMutableList().also { it[idx] = spec.copy(q = (exp(v.toDouble()) * 100).roundToInt() / 100.0) })
            }
        }
    }
    Button({ save(style.filters.filters + FilterSpec(FilterKinds.PEAKING, 1000.0, 0.0, 1.0)) }, Modifier.padding(16.dp)) {
        Text("Add filter")
    }
    Spacer(Modifier.padding(8.dp))
}

@Composable
private fun ParamSlider(label: String, value: String, initial: Float, range: ClosedFloatingPointRange<Float>, commit: (Float) -> Unit) {
    var v by remember(initial) { mutableStateOf(initial) }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.width(80.dp), style = MaterialTheme.typography.bodySmall)
        Slider(v, { v = it }, valueRange = range, onValueChangeFinished = { commit(v) }, modifier = Modifier.weight(1f))
        Text(value, Modifier.width(72.dp), style = MaterialTheme.typography.bodySmall)
    }
}

package dev.ambience.app.ui.eq

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.ambience.app.AppViewModel
import dev.ambience.app.ui.LogAxes
import dev.ambience.app.ui.Palette
import dev.ambience.app.ui.drawCurve
import dev.ambience.data.SoundStyle
import dev.ambience.dsp.Grid

/** Every style with a curve thumbnail: tap to use it on this output, the pencil to edit it. */
@Composable
fun StyleList(app: AppViewModel, onEdit: (String) -> Unit, modifier: Modifier = Modifier) {
    app.repository.userStyles.collectAsStateWithLifecycle()
    val active by app.active.collectAsStateWithLifecycle()
    val selectedId = active.state.setupFor(active.device.key).styleId
    Column(modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
        Text("Sound styles", style = MaterialTheme.typography.headlineSmall, modifier = Modifier.padding(start = 16.dp, top = 16.dp))
        Text("Tap a style to use it on ${active.device.name}. Tap the pencil to edit and hear it live.",
            style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp))
        Button({ onEdit(app.newCustomStyle().id) }, Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
            Icon(Icons.Filled.Add, null); Text(" New custom EQ")
        }
        app.repository.allStyles().forEach { st ->
            StyleRow(st, st.id == selectedId,
                onUse = { app.updateSetup { it.copy(styleId = st.id) } }, onEdit = { onEdit(st.id) })
        }
    }
}

@Composable
private fun StyleRow(style: SoundStyle, selected: Boolean, onUse: () -> Unit, onEdit: () -> Unit) {
    val colors = if (selected) CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer)
    else CardDefaults.cardColors()
    Card(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp).clickable(onClick = onUse), colors = colors) {
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(start = 4.dp, end = 4.dp)) {
            RadioButton(selected, onUse)
            Column(Modifier.weight(1f)) {
                Text(style.name, style = MaterialTheme.typography.titleMedium)
                Text(describe(style), style = MaterialTheme.typography.bodySmall)
            }
            MiniCurve(style, Modifier.size(width = 80.dp, height = 36.dp))
            IconButton(onEdit) { Icon(Icons.Filled.Edit, "Edit ${style.name}") }
        }
    }
}

private fun describe(s: SoundStyle): String {
    val kind = s.graphicGains?.let { "Simple · ${it.size} bands" } ?: "Advanced · ${s.filters.filters.size} bands"
    return if (s.builtIn) "Built-in · $kind" else kind
}

@Composable
private fun MiniCurve(style: SoundStyle, modifier: Modifier) {
    val freqs = remember { Grid.FrequencyGrid(20.0, 20000.0, 6).freqs() }
    val db = remember(style) { style.filters.responseDb(freqs, includePreamp = false) }
    val zero = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.2f)
    Canvas(modifier) {
        val axes = LogAxes(size.width, size.height, -GRAPH_DB, GRAPH_DB)
        drawLine(zero, Offset(0f, axes.y(0.0)), Offset(size.width, axes.y(0.0)))
        drawCurve(axes, freqs, db, Palette.style, 2.5f)
    }
}

package dev.ambience.app.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.FilterChip
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.ambience.app.AppViewModel
import dev.ambience.audio.MicSource
import dev.ambience.engine.DynamicsProcessingEngine
import dev.ambience.engine.SessionState

@Composable
fun DiagnosticsScreen(vm: AppViewModel, modifier: Modifier = Modifier) {
    val status by vm.engineStatus.collectAsStateWithLifecycle()
    val active by vm.active.collectAsStateWithLifecycle()
    val supported = remember { DynamicsProcessingEngine.isSupported() }
    Column(modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
        Text("Diagnostics", style = MaterialTheme.typography.headlineSmall, modifier = Modifier.padding(16.dp))
        Section("Engine") {
            Line("Effect", "${status.engine} — ${if (supported) "supported" else "NOT supported on this phone"}")
            Line("Global mix (session 0)", status.global?.let(::describe) ?: "not attached")
            Line("App sessions", if (status.sessions.isEmpty()) "none announced yet" else "${status.sessions.size}")
            status.sessions.forEach { Line("  ${it.packageName ?: "session ${it.sessionId}"}", describe(it)) }
            Button(vm::reattach, Modifier.padding(top = 8.dp)) { Text("Re-attach effects") }
        }
        Section("Current output config") {
            val b = active.bands
            Line("Output", active.device.name)
            Line("Bands", "${b.cutoffsHz.size} (render error ${"%.2f".format(b.rmsErrorDb)} dB RMS, max ${"%.1f".format(b.maxErrorDb)} dB)")
            Line("Input gain (headroom)", fmtDb(b.inputGainDb))
            Line("Engine frame", "${"%.1f".format(status.frameMs)} ms")
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                listOf(10.0, 20.0, 40.0, 80.0).forEach { ms ->
                    FilterChip(active.state.engineFrameMs == ms, { vm.setEngineFrameMs(ms) }, label = { Text("${ms.toInt()} ms") })
                }
            }
            Text("Longer frames place bass corrections more precisely but add delay (80 ms: about +85 ms, fine for music; " +
                "video lip-sync may shift slightly). 10 ms is Android's default.", style = MaterialTheme.typography.bodySmall)
            Line("Limiter", "${fmtDb(b.limiter.thresholdDbfs)}FS, ${b.limiter.attackMs} / ${b.limiter.releaseMs} ms (always on)")
            Line("Layers", active.chain.layers.joinToString { "${it.name} ${(it.strength * 100).toInt()}%" + if (!it.enabled) " (off)" else "" })
        }
        Section("Measurement microphone path") {
            val current = MicSource.of(active.state.micSource)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                MicSource.entries.forEach { s -> FilterChip(current == s, { vm.setMicSource(s) }, label = { Text(s.label) }) }
            }
            Text("Android capture path used for sweeps. Phones without an unprocessed path apply their own processing; " +
                "pick the one whose engine-check repeatability is lowest.", style = MaterialTheme.typography.bodySmall)
        }
        EngineCheckSection(active.device.name)
        StabilitySection(active.device.name)
        ExcitationCheckSection(active.device.name)
        Section("If EQ seems to have no effect") {
            Text(
                "• Some phones ignore effects on the global mix. Then EQ only applies to apps that announce their " +
                    "audio sessions (listed above).\n" +
                    "• Spotify: Settings → Playback → enable \"Device broadcast status\" or the equalizer option, so it " +
                    "announces its session.\n" +
                    "• Another EQ app (or the phone's built-in Dolby/sound effects) may take control. Turn those off and tap Re-attach.",
                style = MaterialTheme.typography.bodySmall,
            )
        }
        Spacer(Modifier.padding(8.dp))
    }
}

@Composable
private fun Line(label: String, value: String) {
    Text("$label: $value", style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(top = 4.dp))
}

private fun describe(s: SessionState): String = when {
    s.error != null -> "error: ${s.error}"
    !s.attached -> "not attached"
    !s.hasControl -> "attached, but another app has control"
    else -> "active"
}

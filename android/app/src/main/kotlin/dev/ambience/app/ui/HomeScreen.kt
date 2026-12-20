package dev.ambience.app.ui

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
import androidx.compose.material.icons.filled.Bluetooth
import androidx.compose.material.icons.filled.Headphones
import androidx.compose.material.icons.filled.Speaker
import androidx.compose.material.icons.filled.Usb
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.ambience.app.AppViewModel
import dev.ambience.data.StoredProfile
import dev.ambience.dsp.Roles

private val PROTECTION_OPTIONS = listOf<Double?>(null, 30.0, 40.0, 50.0, 60.0, 80.0)

@Composable
fun HomeScreen(vm: AppViewModel, modifier: Modifier = Modifier) {
    val active by vm.active.collectAsStateWithLifecycle()
    val profiles by vm.repository.profiles.collectAsStateWithLifecycle()
    vm.repository.userStyles.collectAsStateWithLifecycle()
    val setup = active.state.setupFor(active.device.key)
    val curve = active.curve

    Column(modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
        Row(Modifier.fillMaxWidth().padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Ambience", style = MaterialTheme.typography.headlineSmall)
                Text(if (active.state.enabled) "EQ is on" else "EQ is off (audio untouched)", style = MaterialTheme.typography.bodySmall)
            }
            Switch(active.state.enabled, vm::setEnabled)
        }

        Section("Output") {
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 8.dp)) {
                Icon(
                    when (active.device.kind) {
                        "bluetooth" -> Icons.Filled.Bluetooth; "usb" -> Icons.Filled.Usb
                        "wired" -> Icons.Filled.Headphones; else -> Icons.Filled.Speaker
                    },
                    contentDescription = null,
                )
                Spacer(Modifier.width(12.dp))
                Column {
                    Text(active.device.name, style = MaterialTheme.typography.titleMedium)
                    Text("Settings below are remembered for this output", style = MaterialTheme.typography.bodySmall)
                }
            }
        }

        Section("Response") {
            val series = buildList {
                curve.layerCurves.forEach { (name, db) ->
                    val layer = active.chain.layers.first { it.name == name }
                    val color = when (layer.role) {
                        Roles.CORRECTION -> Palette.correction; Roles.STYLE -> Palette.style; else -> Palette.protection
                    }
                    add(Series(name, curve.freqs, db, color, dashed = true, width = 1.5f))
                }
                add(Series("Total", curve.freqs, curve.totalDb, Palette.total, width = 3f))
            }
            CurveGraph(series, Modifier.padding(top = 8.dp))
            if (curve.preampDb < 0) {
                Text("Volume lowered ${fmtDb(curve.preampDb)} so boosts can't clip.", style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.padding(top = 6.dp))
            }
            curve.warnings.forEach { Text(it, color = MaterialTheme.colorScheme.secondary, style = MaterialTheme.typography.bodySmall) }
        }

        Section("Room correction") {
            val none: StoredProfile? = null
            Picker(
                "Room profile", listOf(none) + profiles, profiles.firstOrNull { it.id == setup.profileId },
                { it?.doc?.name ?: "None" }, { p -> vm.updateSetup { s -> s.copy(profileId = p?.id) } },
                Modifier.padding(top = 8.dp),
            )
            if (setup.profileId != null) {
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 8.dp)) {
                    Text("Room boom correction", Modifier.weight(1f))
                    Switch(setup.correctionEnabled, { on -> vm.updateSetup { it.copy(correctionEnabled = on) } })
                }
                var strength by remember(active.device.key, setup.profileId) { mutableFloatStateOf(setup.correctionStrength.toFloat()) }
                LaunchedEffect(setup.correctionStrength) { strength = setup.correctionStrength.toFloat() }
                Text("Strength ${(strength * 100).toInt()}%", style = MaterialTheme.typography.bodyMedium)
                Slider(
                    strength, { strength = it }, enabled = setup.correctionEnabled,
                    onValueChangeFinished = { vm.updateSetup { it.copy(correctionStrength = strength.toDouble()) } },
                )
                val tone = profiles.firstOrNull { it.id == setup.profileId }?.doc?.tone
                if (tone != null && tone.filters.filters.isNotEmpty()) {
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 12.dp)) {
                        Column(Modifier.weight(1f)) {
                            Text("Tone correction")
                            Text("Speaker character and overall balance above the boom range",
                                style = MaterialTheme.typography.bodySmall)
                        }
                        Switch(setup.toneEnabled, { on -> vm.updateSetup { it.copy(toneEnabled = on) } })
                    }
                    var tStrength by remember(active.device.key, setup.profileId) { mutableFloatStateOf(setup.toneStrength.toFloat()) }
                    LaunchedEffect(setup.toneStrength) { tStrength = setup.toneStrength.toFloat() }
                    Text("Strength ${(tStrength * 100).toInt()}%", style = MaterialTheme.typography.bodyMedium)
                    Slider(
                        tStrength, { tStrength = it }, enabled = setup.toneEnabled,
                        onValueChangeFinished = { vm.updateSetup { it.copy(toneStrength = tStrength.toDouble()) } },
                    )
                }
            } else {
                Text("Measure this room in Rooms to correct booms and the speaker's tone.", style = MaterialTheme.typography.bodySmall)
            }
        }

        Section("Sound style") {
            val styles = vm.repository.allStyles()
            Picker(
                "Style", styles, vm.repository.style(setup.styleId), { it.name },
                { st -> vm.updateSetup { it.copy(styleId = st.id) } }, Modifier.padding(top = 8.dp),
            )
        }

        Section("Speaker protection") {
            Text("Removes deep bass the speaker can't play, saving power and avoiding distortion.",
                style = MaterialTheme.typography.bodySmall)
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.padding(top = 6.dp)) {
                PROTECTION_OPTIONS.forEach { hz ->
                    FilterChip(
                        selected = setup.protectionHz == hz, onClick = { vm.updateSetup { it.copy(protectionHz = hz) } },
                        label = { Text(hz?.let { "${it.toInt()}" } ?: "Off") },
                    )
                }
            }
        }
        Spacer(Modifier.padding(8.dp))
    }
}

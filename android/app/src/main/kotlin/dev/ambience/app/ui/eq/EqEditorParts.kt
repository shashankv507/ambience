package dev.ambience.app.ui.eq

import androidx.compose.foundation.layout.Box
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import dev.ambience.data.BuiltInStyles
import dev.ambience.dsp.FilterSpec

internal fun graphActions(vm: EqEditorViewModel) = object : EqGraphActions {
    override fun select(index: Int?) = vm.select(index)
    override fun move(index: Int, fc: Double, db: Double) = vm.moveHandle(index, fc, db)
    override fun release() = vm.commit()
    override fun add(fc: Double, db: Double) = vm.addBand(fc, db)
}

internal fun faderActions(vm: EqEditorViewModel) = object : FaderActions {
    override fun select(index: Int) = vm.select(index)
    override fun change(index: Int, db: Double) = vm.update { it.withGain(index, db) }
    override fun release() = vm.commit()
}

internal fun bandActions(vm: EqEditorViewModel, index: Int) = object : BandActions {
    override fun change(spec: FilterSpec, live: Boolean) = vm.setBand(index, spec, live)
    override fun select(index: Int) = vm.select(index)
    override fun delete() = vm.removeBand(index)
}

/** Reset, start from a preset, delete. */
@Composable
internal fun EditorMenu(state: EqEditorUi, vm: EqEditorViewModel, onBack: () -> Unit) {
    var open by remember { mutableStateOf(false) }
    var confirmDelete by remember { mutableStateOf(false) }
    Box {
        IconButton({ open = true }) { Icon(Icons.Filled.MoreVert, "More") }
        DropdownMenu(open, { open = false }) {
            DropdownMenuItem({ Text("Reset to flat") }, { open = false; vm.apply { it.reset() } })
            HorizontalDivider()
            Text("  Start from", style = androidx.compose.material3.MaterialTheme.typography.labelMedium)
            BuiltInStyles.all.forEach { preset ->
                DropdownMenuItem({ Text(preset.name) }, { open = false; vm.startFrom(preset) })
            }
            if (!state.builtIn) {
                HorizontalDivider()
                DropdownMenuItem({ Text("Delete style") }, { open = false; confirmDelete = true })
            }
        }
    }
    if (confirmDelete) {
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
            title = { Text("Delete \"${state.draft.name}\"?") },
            text = { Text("Outputs using it go back to Flat.") },
            confirmButton = { TextButton({ confirmDelete = false; vm.close(); vm.delete(); onBack() }) { Text("Delete") } },
            dismissButton = { TextButton({ confirmDelete = false }) { Text("Cancel") } },
        )
    }
}

/** Calls [onDone] with the new name, or null when cancelled. */
@Composable
internal fun RenameDialog(current: String, onDone: (String?) -> Unit) {
    var name by remember { mutableStateOf(current) }
    AlertDialog(
        onDismissRequest = { onDone(null) },
        title = { Text("Name") },
        text = { OutlinedTextField(name, { name = it }, singleLine = true) },
        confirmButton = { TextButton({ onDone(name) }, enabled = name.isNotBlank()) { Text("Save") } },
        dismissButton = { TextButton({ onDone(null) }) { Text("Cancel") } },
    )
}

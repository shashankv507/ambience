package dev.ambience.app.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import dev.ambience.app.AppViewModel
import dev.ambience.app.ui.eq.EqEditor
import dev.ambience.app.ui.eq.StyleList

/** Styles tab: the list, or the custom EQ editor for one style. */
@Composable
fun StylesScreen(vm: AppViewModel, modifier: Modifier = Modifier) {
    var editingId by rememberSaveable { mutableStateOf<String?>(null) }
    val id = editingId
    if (id != null) {
        EqEditor(vm, id, onStyleId = { editingId = it }, onBack = { editingId = null }, modifier = modifier)
    } else {
        StyleList(vm, onEdit = { editingId = it }, modifier = modifier)
    }
}

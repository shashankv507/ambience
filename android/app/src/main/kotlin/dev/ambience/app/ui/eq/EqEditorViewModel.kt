package dev.ambience.app.ui.eq

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import dev.ambience.app.graph
import dev.ambience.data.SoundStyle
import dev.ambience.dsp.FilterSpec
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.sample
import kotlinx.coroutines.launch
import java.util.UUID

data class EqEditorUi(
    val styleId: String,
    /** Still the untouched built-in: the first edit saves a copy instead. */
    val builtIn: Boolean,
    val draft: EqDraft,
    val selected: Int? = null,
    val canUndo: Boolean = false,
)

/**
 * One custom-EQ editing session. Edits arrive as live updates while a finger or slider
 * moves ([update]) and are saved when it lifts ([commit]); one undo step per gesture.
 * While open, the draft plays on the current output through [dev.ambience.app.AppGraph.setPreviewStyle].
 */
@OptIn(FlowPreview::class)
class EqEditorViewModel(app: Application) : AndroidViewModel(app) {
    private val graph = app.graph
    private val repo = graph.repository
    private val _ui = MutableStateFlow<EqEditorUi?>(null)
    val ui: StateFlow<EqEditorUi?> = _ui.asStateFlow()

    private val undo = ArrayDeque<EqDraft>()
    private var gestureOpen = false
    private var previewing = false

    init {
        viewModelScope.launch {
            _ui.filterNotNull().map { it.styleId to it.draft }.distinctUntilChanged().sample(PREVIEW_MS).collect { (id, d) ->
                if (previewing) graph.setPreviewStyle(d.toStyle(id))
            }
        }
    }

    fun open(styleId: String) {
        val current = _ui.value
        if (current?.styleId != styleId) {
            val style = repo.style(styleId)
            undo.clear()
            _ui.value = EqEditorUi(style.id, style.builtIn, EqDraft.from(style))
        }
        val ui = _ui.value ?: return
        previewing = true
        graph.setPreviewStyle(ui.draft.toStyle(ui.styleId))
    }

    /** Stop previewing: the output returns to its selected style. */
    fun close() {
        if (gestureOpen) commit()
        previewing = false
        graph.setPreviewStyle(null)
    }

    override fun onCleared() = close()

    fun select(index: Int?) = edit { it.copy(selected = index) }

    /** A live edit; the first one of a gesture records an undo step. */
    fun update(transform: (EqDraft) -> EqDraft) = edit { ui ->
        val next = transform(ui.draft)
        if (next == ui.draft) return@edit ui
        if (!gestureOpen) {
            undo.addLast(ui.draft)
            if (undo.size > UNDO_LIMIT) undo.removeFirst()
            gestureOpen = true
        }
        ui.copy(draft = next, canUndo = true)
    }

    /** End of a gesture: save the draft (a built-in becomes "… (my copy)" first). */
    fun commit() {
        val wasOpen = gestureOpen
        gestureOpen = false
        val ui = _ui.value ?: return
        if (!wasOpen) return
        save(ui)
    }

    /** A one-shot edit (chip, button): update and commit together. */
    fun apply(transform: (EqDraft) -> EqDraft) {
        update(transform)
        commit()
    }

    fun undo() {
        val previous = undo.removeLastOrNull() ?: return
        gestureOpen = false
        val ui = _ui.value ?: return
        val next = ui.copy(draft = previous, canUndo = undo.isNotEmpty(), selected = null)
        _ui.value = next
        if (!ui.builtIn) save(next)
    }

    fun moveHandle(index: Int, fc: Double, db: Double) = update { d ->
        if (d.isSimple) d.withGain(index, db) else {
            val spec = d.bands[index]
            d.withBand(index, spec.copy(fc = EqDraft.snapFreq(fc), gainDb = if (spec.type.hasGain) EqDraft.snapGain(db) else 0.0))
        }
    }

    fun setBand(index: Int, spec: FilterSpec, live: Boolean) {
        update { it.withBand(index, spec) }
        if (!live) commit()
    }

    fun addBand(fc: Double, db: Double) {
        val d = _ui.value?.draft ?: return
        if (d.isSimple || d.bands.size >= EqDraft.MAX_BANDS) return
        apply { it.addBand(fc, db) }
        select(d.bands.size)
    }

    fun removeBand(index: Int) {
        apply { it.removeBand(index) }
        select(null)
    }

    fun setSimple(simple: Boolean) {
        apply { if (simple) it.toSimple() else it.toAdvanced() }
        select(null)
    }

    fun startFrom(preset: SoundStyle) {
        apply { EqDraft.from(preset).copy(name = it.name) }
        select(null)
    }

    fun rename(name: String) {
        if (name.isBlank()) return
        apply { it.copy(name = name.trim()) }
    }

    /** Make the edited style the one this output plays (after leaving the editor too). */
    fun useOnThisOutput() {
        val ui = _ui.value ?: return
        val id = if (ui.builtIn) ui.styleId else save(ui).styleId
        repo.updateSetup(graph.active.value.device.key) { it.copy(styleId = id) }
    }

    fun delete() {
        val ui = _ui.value ?: return
        if (!ui.builtIn) repo.deleteStyle(ui.styleId)
    }

    private fun save(ui: EqEditorUi): EqEditorUi {
        val saved = if (ui.builtIn) {
            val renamed = ui.draft.name != repo.style(ui.styleId).name
            val name = if (renamed) ui.draft.name else "${ui.draft.name} (my copy)"
            ui.copy(styleId = UUID.randomUUID().toString(), builtIn = false, draft = ui.draft.copy(name = name))
        } else ui
        repo.saveStyle(saved.draft.toStyle(saved.styleId))
        if (saved !== ui) _ui.value = _ui.value?.copy(styleId = saved.styleId, builtIn = false, draft = saved.draft)
        return saved
    }

    private inline fun edit(f: (EqEditorUi) -> EqEditorUi) {
        _ui.value = _ui.value?.let(f)
    }

    companion object {
        const val PREVIEW_MS = 80L
        const val UNDO_LIMIT = 50
    }
}

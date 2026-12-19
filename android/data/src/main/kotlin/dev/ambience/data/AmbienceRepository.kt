package dev.ambience.data

import dev.ambience.dsp.Documents
import dev.ambience.dsp.RoomProfileDoc
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.builtins.ListSerializer
import java.io.File
import java.util.UUID

/**
 * File-backed store (JSON in app storage). Small, human-readable, and in the
 * same format as the Python tools, which keeps device experiments easy to inspect
 * (`adb pull`) and to export.
 */
class AmbienceRepository(private val dir: File) {
    private val json = Documents.json
    private val stateFile = File(dir, "state.json")
    private val stylesFile = File(dir, "styles.json")
    private val profilesFile = File(dir, "profiles.json")

    private val _state = MutableStateFlow(read(stateFile, AppState.serializer()) ?: AppState())
    private val _userStyles = MutableStateFlow(read(stylesFile, ListSerializer(SoundStyle.serializer())) ?: emptyList())
    private val _profiles = MutableStateFlow(read(profilesFile, ListSerializer(StoredProfile.serializer())) ?: emptyList())

    val state: StateFlow<AppState> = _state.asStateFlow()
    val userStyles: StateFlow<List<SoundStyle>> = _userStyles.asStateFlow()
    val profiles: StateFlow<List<StoredProfile>> = _profiles.asStateFlow()

    fun allStyles(): List<SoundStyle> = BuiltInStyles.all + _userStyles.value
    fun style(id: String): SoundStyle = allStyles().firstOrNull { it.id == id } ?: BuiltInStyles.FLAT
    fun profile(id: String?): StoredProfile? = _profiles.value.firstOrNull { it.id == id }

    @Synchronized
    fun updateState(transform: (AppState) -> AppState) {
        _state.value = transform(_state.value)
        write(stateFile, AppState.serializer(), _state.value)
    }

    fun updateSetup(deviceKey: String, transform: (DeviceSetup) -> DeviceSetup) = updateState { s ->
        s.copy(setups = s.setups + (deviceKey to transform(s.setupFor(deviceKey))))
    }

    @Synchronized
    fun saveStyle(style: SoundStyle): SoundStyle {
        require(!style.builtIn) { "built-in styles are read-only" }
        _userStyles.value = _userStyles.value.filterNot { it.id == style.id } + style
        write(stylesFile, ListSerializer(SoundStyle.serializer()), _userStyles.value)
        return style
    }

    /** Copy any style (incl. built-in) into an editable user style. */
    fun duplicateStyle(source: SoundStyle, name: String): SoundStyle =
        saveStyle(source.copy(id = UUID.randomUUID().toString(), name = name, builtIn = false))

    @Synchronized
    fun deleteStyle(id: String) {
        _userStyles.value = _userStyles.value.filterNot { it.id == id }
        write(stylesFile, ListSerializer(SoundStyle.serializer()), _userStyles.value)
        updateState { s -> s.copy(setups = s.setups.mapValues { (_, v) -> if (v.styleId == id) v.copy(styleId = BuiltInStyles.FLAT.id) else v }) }
    }

    /** Import a `room_profile` document produced by scripts/analyze.py (or exported by the app). */
    @Synchronized
    fun importProfile(text: String): StoredProfile {
        val doc: RoomProfileDoc = Documents.roomProfile(text)
        val stored = StoredProfile(UUID.randomUUID().toString(), doc)
        _profiles.value = _profiles.value + stored
        write(profilesFile, ListSerializer(StoredProfile.serializer()), _profiles.value)
        return stored
    }

    @Synchronized
    fun deleteProfile(id: String) {
        _profiles.value = _profiles.value.filterNot { it.id == id }
        write(profilesFile, ListSerializer(StoredProfile.serializer()), _profiles.value)
        updateState { s -> s.copy(setups = s.setups.mapValues { (_, v) -> if (v.profileId == id) v.copy(profileId = null) else v }) }
    }

    private fun <T> read(file: File, serializer: kotlinx.serialization.KSerializer<T>): T? =
        runCatching { if (file.exists()) json.decodeFromString(serializer, file.readText()) else null }.getOrNull()

    private fun <T> write(file: File, serializer: kotlinx.serialization.KSerializer<T>, value: T) {
        dir.mkdirs()
        val tmp = File(dir, "${file.name}.tmp")
        tmp.writeText(json.encodeToString(serializer, value))
        if (!tmp.renameTo(file)) {
            file.delete(); tmp.renameTo(file)
        }
    }
}

package app.callfolio.core

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.Serializable
import java.io.File

/** Where finished notes go. */
@Serializable enum class Destination { FOLDER, DRIVE }

/** How a note is written down. */
enum class NoteStyle {
    /** Properties at the top and callouts, which Obsidian understands. */
    OBSIDIAN,
    /** Markdown any app can read. */
    PLAIN,
    /** Markdown that turns into a clean document: no diagram source, no checkbox brackets. */
    DOCUMENT,
}

@Serializable
data class Settings(
    val userName: String = "",
    /** One term per line. */
    val vocabulary: String = "",
    val letModelSkip: Boolean = true,
    /** Who writes the notes. */
    val provider: Provider = Provider.CLAUDE,
    /** Model per provider, by the provider's id. */
    val models: Map<String, String> = emptyMap(),
    /** Address per provider, for the ones without a fixed one. */
    val addresses: Map<String, String> = emptyMap(),
    val effort: String = "high",
    val useWhisper: Boolean = true,
    val speechModel: SpeechModel = SpeechModel.SMALL,
    /** Two-letter code; null: the transcriber works it out. */
    val spokenLanguage: String? = null,
    /** False: notes are in the call's own language. */
    val notesInEnglish: Boolean = false,
    val destination: Destination = Destination.FOLDER,
    /** The picked folder; null: Documents/Callfolio. */
    val folderUri: String? = null,
    val folderName: String? = null,
    val obsidianStyle: Boolean = false,
    val openInObsidian: Boolean = false,
    /** Lines added to the properties of every Obsidian note. */
    val extraProperties: String = "",
    val driveConnected: Boolean = false,
    /** A Google Doc, or a Markdown file. */
    val driveAsDoc: Boolean = true,
    val driveFolderId: String? = null,
    val callsFolder: String = "Calls",
    val sortByRecipe: Boolean = false,
    /** The folder where the phone keeps its own call recordings; new ones are imported. */
    val watchUri: String? = null,
    val watchName: String? = null,
    val watchSince: Long = 0,
    val keepAudioDays: Int = 30,
    /** "dark", "light" or "system". */
    val appearance: String = "dark",
) {
    val terms: List<String> get() = vocabulary.lines().map { it.trim() }.filter { it.isNotEmpty() }

    val notesFolder: String
        get() = callsFolder.split('/').map { it.trim() }.filter { it.isNotEmpty() && it != "." && it != ".." }.joinToString("/").ifEmpty { "Calls" }

    /** Lines like "status: unread". Anything that could end the note's header early is dropped. */
    val extraLines: List<String> get() = extraProperties.lines().filter { it.isNotBlank() && !it.startsWith("---") }

    val noteStyle: NoteStyle
        get() = when (destination) {
            Destination.FOLDER -> if (obsidianStyle) NoteStyle.OBSIDIAN else NoteStyle.PLAIN
            Destination.DRIVE -> if (driveAsDoc) NoteStyle.DOCUMENT else NoteStyle.PLAIN
        }

    /** What to call the notes folder on screen. */
    val place: String get() = if (destination == Destination.DRIVE) "Google Drive › Callfolio" else folderName ?: "Documents › Callfolio"
}

class SettingsStore(private val file: File, defaults: Settings = Settings()) {
    private val state = MutableStateFlow(file.readJson<Settings>() ?: defaults)
    val flow: StateFlow<Settings> = state
    val value: Settings get() = state.value

    @Synchronized
    fun update(change: (Settings) -> Settings) {
        state.value = change(state.value)
        file.writeJson(state.value)
    }
}

/** API keys, encrypted on the phone. One entry per service: a provider's id, or "soniox". */
interface Keys {
    fun get(name: String): String?

    /** Stores a key, or removes it when null or blank. False when Android refused to store it. */
    fun set(name: String, value: String?): Boolean

    companion object { const val SONIOX = "soniox" }
}

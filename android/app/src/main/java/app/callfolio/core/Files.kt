package app.callfolio.core

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/** Null when the file is missing or damaged. */
internal inline fun <reified T> File.readJson(): T? = runCatching { AppJson.decodeFromString<T>(readText()) }.getOrNull()

/** Written next to the old file and then swapped in, so a crash never leaves half a file. */
internal inline fun <reified T> File.writeJson(value: T) {
    parentFile?.mkdirs()
    val tmp = File(parentFile, "$name.tmp")
    tmp.writeText(AppJson.encodeToString(value))
    Files.move(tmp.toPath(), toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
}

/** The calls, one JSON file each, with the transcript in a second file that is read only when needed. */
class CallStore(private val dir: File) {
    private val state = MutableStateFlow(load())

    /** Newest first. */
    val calls: StateFlow<List<Call>> = state

    private fun load(): List<Call> = dir.listFiles { f -> f.name.endsWith(".call.json") }.orEmpty()
        .mapNotNull { it.readJson<Call>() }.sortedByDescending { it.recordedAt }

    private fun file(id: String) = File(dir, "$id.call.json")
    private fun transcriptFile(id: String) = File(dir, "$id.transcript.json")

    operator fun get(id: String?): Call? = state.value.firstOrNull { it.id == id }

    @Synchronized
    fun add(call: Call) {
        file(call.id).writeJson(call)
        state.value = (state.value + call).sortedByDescending { it.recordedAt }
    }

    /** Changes a call, if it still exists. */
    @Synchronized
    fun update(id: String, change: (Call) -> Call): Call? {
        val new = change(this[id] ?: return null)
        file(id).writeJson(new)
        state.value = state.value.map { if (it.id == id) new else it }
        return new
    }

    /** Like [update], for bad news: shown even when it cannot be written, as when the storage is full. */
    @Synchronized
    fun note(id: String, change: (Call) -> Call): Call? {
        val new = change(this[id] ?: return null)
        state.value = state.value.map { if (it.id == id) new else it }
        runCatching { file(id).writeJson(new) }
        return new
    }

    /** Also true for a call whose file is there but could not be read. */
    fun knows(id: String): Boolean = this[id] != null || file(id).exists()

    /** The progress line. It changes many times a second, so it is not written to disk. */
    @Synchronized
    fun progress(id: String, text: String) {
        state.value = state.value.map { if (it.id == id) it.copy(stepDetail = text) else it }
    }

    fun transcript(id: String): Transcript? = transcriptFile(id).readJson()

    @Synchronized
    fun setTranscript(id: String, transcript: Transcript) {
        if (this[id] == null) return
        transcriptFile(id).writeJson(transcript)
        update(id) { it.copy(hasTranscript = true) }
    }

    @Synchronized
    fun delete(id: String) {
        file(id).delete()
        transcriptFile(id).delete()
        state.value = state.value.filter { it.id != id }
    }
}

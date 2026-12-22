package app.callfolio.recorder

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID

/**
 * What Callfolio knows about each recording on a recorder. Kept as JSON in the app's own files,
 * so a recording is downloaded once even if its call is deleted in Callfolio. Times are epoch milliseconds.
 */
@Serializable
data class RecorderLedger(val entries: Map<String, Entry> = emptyMap()) {
    @Serializable
    enum class State {
        /** On the recorder, not downloaded yet. */
        @SerialName("new") NEW,
        /** Was on the recorder before pairing and the user chose "only new ones". */
        @SerialName("skipped") SKIPPED,
        /** Downloaded, turned into a playable file and saved by the app as a call. */
        @SerialName("imported") IMPORTED,
        /** Downloaded, but Callfolio can't decode the audio format. The raw file is kept. */
        @SerialName("undecodable") UNDECODABLE,
        /** Callfolio deleted it from the recorder after the keep period. */
        @SerialName("deleted") DELETED,
    }

    @Serializable
    data class Entry(
        val key: String,
        val title: String,
        val size: Int? = null,
        val firstSeen: Long,
        val recordedAt: Long? = null,
        val state: State,
        /** Length of the saved audio. Set only when the phone really decoded it: deleting depends on this. */
        val decodedSeconds: Double? = null,
        val format: String? = null,
        val note: String? = null,
        val downloadedAt: Long? = null,
        val deletedAt: Long? = null,
        val failures: Int = 0,
    )

    operator fun get(key: String): Entry? = entries[key]

    fun update(key: String, change: (Entry) -> Entry): RecorderLedger {
        val e = entries[key] ?: return this
        return copy(entries = entries + (key to change(e)))
    }

    /** Adds files seen for the first time. */
    fun see(files: List<RecorderFile>, now: Long, state: State = State.NEW): RecorderLedger {
        val added = files.filter { it.key !in entries }.associate { f ->
            f.key to Entry(f.key, f.title, f.size, firstSeen = now, recordedAt = f.recordedAt, state = state)
        }
        return if (added.isEmpty()) this else copy(entries = entries + added)
    }

    /** Files to download now, newest first. */
    fun toDownload(files: List<RecorderFile>): List<RecorderFile> =
        files.filter { entries[it.key]?.state == State.NEW }.sortedByDescending { it.recordedAt ?: Long.MIN_VALUE }

    /**
     * Recordings to delete from the recorder: only ones Callfolio downloaded, decoded and saved,
     * recorded (or first seen) more than [keepDays] ago. Never anything else.
     */
    fun toDelete(files: List<RecorderFile>, keepDays: Int, now: Long): List<RecorderFile> {
        if (keepDays <= 0) return emptyList()
        val cutoff = now - keepDays * 86_400_000L
        return files.filter { f ->
            val e = entries[f.key]
            e != null && e.state == State.IMPORTED && (e.decodedSeconds ?: 0.0) > 0 &&
                (e.recordedAt ?: e.firstSeen) < cutoff && e.firstSeen < cutoff
        }
    }
}

/** The recorder part's own folder: ledgers, downloads in progress and the Bluetooth log. */
class RecorderFiles(private val dir: File) {
    private val json = Json { ignoreUnknownKeys = true }

    val log: File get() = File(dir.apply { mkdirs() }, "bluetooth-log.txt")

    private fun ledger(recorder: String) = File(dir, "ledger-${safe(recorder)}.json")

    fun loadLedger(recorder: String): RecorderLedger = try {
        json.decodeFromString(ledger(recorder).readText())
    } catch (_: IOException) {
        RecorderLedger()
    } catch (_: IllegalArgumentException) {
        // Damaged JSON: a SerializationException is one of these, but not the only one that comes out.
        RecorderLedger()
    }

    /** Written next to the old one and swapped in, so a crash halfway leaves the old one. */
    fun saveLedger(recorder: String, ledger: RecorderLedger) {
        dir.mkdirs()
        val to = ledger(recorder)
        val tmp = File(dir, to.name + ".tmp")
        tmp.writeText(json.encodeToString(ledger))
        Files.move(tmp.toPath(), to.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
    }

    /** Where a download in progress (or an undecodable original) is kept. */
    fun raw(recorder: String, key: String): File = File(folder(recorder), "${safe(key)}.raw")

    /** Where the playable file is made. The same place at every try, so tries that fail do not pile up. */
    fun converted(recorder: String, key: String): File = File(folder(recorder), "${safe(key)}.converted")

    /** A new file for the app to take over. */
    fun handOver(extension: String): File =
        File(File(dir, "audio").apply { mkdirs() }, "${UUID.randomUUID()}.$extension")

    private fun folder(recorder: String) = File(dir, safe(recorder)).apply { mkdirs() }

    private fun safe(s: String) = s.replace(Regex("[^A-Za-z0-9._-]"), "_")
}

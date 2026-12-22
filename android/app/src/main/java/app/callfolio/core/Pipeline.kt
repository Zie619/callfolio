package app.callfolio.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Where a note ended up. */
data class SavedNote(val path: String, val uri: String? = null, val driveId: String? = null, val driveLink: String? = null, val hash: String? = null)

/** What the pipeline needs from the phone. */
interface Phone {
    /** Speech to text for one call. May store Soniox's ids on the call, to resume after an interruption. */
    suspend fun transcribe(call: Call, onStatus: (String) -> Unit): Transcript
    fun writer(): NoteWriter
    suspend fun save(call: Call, markdown: String, folder: String, name: String): SavedNote

    /** The call is done, one way or the other. */
    fun finished(call: Call, title: String, text: String)
}

/** Takes calls through transcribe → translate → summarize → save, one at a time. Every step is stored, so a call goes on where it stopped. */
class Pipeline(
    private val store: CallStore, private val recipes: RecipeStore, private val settings: () -> Settings,
    private val phone: Phone, private val scope: CoroutineScope,
) {
    private val queue = Channel<String>(Channel.UNLIMITED)
    private val waiting = mutableSetOf<String>()
    private val count = MutableStateFlow(0)

    /** How many calls are being worked on or waiting. */
    val working: StateFlow<Int> = count

    init {
        scope.launch { for (id in queue) work(id) }
    }

    suspend fun waitUntilIdle() { count.first { it == 0 } }

    // MARK: What the user can do

    fun add(call: Call) {
        store.add(call)
        enqueue(call.id)
    }

    fun retry(id: String) {
        store.update(id) { it.copy(errorMessage = null, status = CallStatus.IMPORTED, attempts = 0) }
        enqueue(id)
    }

    /** Null: the model picks the recipe. */
    fun resummarize(id: String, recipeId: String?) {
        store.update(id) { it.copy(recipeId = recipeId, recipeForced = recipeId != null, summary = null, skipReason = null) }
        retry(id)
    }

    fun saveAnyway(id: String) {
        store.update(id) { it.copy(forceSave = true, skipReason = null) }
        retry(id)
    }

    /** At app start. A call that stopped the app twice is not tried a third time by itself, or the app could never open. */
    fun resumeUnfinished() {
        for (call in store.calls.value.filter { it.status.isWorking }.sortedBy { it.importedAt }) {
            if (call.attempts < 2) enqueue(call.id) else store.note(call.id) {
                it.copy(status = CallStatus.FAILED, stepDetail = "", errorMessage = "Android stopped Callfolio twice while it was transcribing this. Close other apps and tap Retry, or pick a smaller speech model.")
            }
        }
    }

    private fun enqueue(id: String) {
        synchronized(waiting) { if (!waiting.add(id)) return else count.value = waiting.size }
        store.progress(id, "Waiting")
        queue.trySend(id)
    }

    private suspend fun work(id: String) {
        try {
            process(id)
        } finally {
            synchronized(waiting) { waiting.remove(id); count.value = waiting.size }
        }
    }

    // MARK: Steps

    private fun step(id: String, status: CallStatus, detail: String = "") = store.update(id) { it.copy(status = status, stepDetail = detail) }

    /** A note saved for this call before is the user's by now: it is not deleted, but the reason says that it is there. */
    private fun skip(id: String, reason: String): Call? = store.update(id) {
        val earlier = it.notePath?.let { path -> " The note saved earlier is still there: $path" }.orEmpty()
        it.copy(status = CallStatus.SKIPPED, skipReason = reason + earlier, stepDetail = "")
    }

    private suspend fun process(id: String) {
        val call = store[id] ?: return
        try {
            var t = store.transcript(id)
            if (t == null) {
                store.update(id) { it.copy(status = CallStatus.TRANSCRIBING, stepDetail = "", attempts = it.attempts + 1) }
                t = phone.transcribe(call) { store.progress(id, it) }
                store.setTranscript(id, t)
                store.update(id) { it.copy(attempts = 0) }
            }
            if (t.segments.isEmpty() && !call.forceSave) {
                skip(id, "No speech in the recording.")
                return
            }
            val s = settings()
            if (s.notesInEnglish && !t.isTranslated) {
                step(id, CallStatus.TRANSLATING) ?: return
                t = translate(id, t, s)
            }
            val summary = store[id]?.summary ?: summarize(id, t, s)
            val recipe = recipes.recipe(summary.recipe_id)
            val now = store[id] ?: return

            if (!now.forceSave) {
                if (!summary.save.should_save && s.letModelSkip) {
                    skip(id, summary.save.reason)?.let { phone.finished(it, "Not saved: ${summary.title}", summary.save.reason) }
                    return
                }
                if (recipe?.saveNote == false) {
                    skip(id, "${recipe.name}: the summary stays in Callfolio.")?.let { phone.finished(it, "Summary ready: ${summary.title}", "Kept in Callfolio only.") }
                    return
                }
            }

            step(id, CallStatus.WRITING, if (s.destination == Destination.DRIVE) "Saving to Google Drive" else "Saving the note")
            val sub = recipe?.folder?.trim('/', ' ').orEmpty()
            val saved = phone.save(
                now, NoteBuilder.markdown(now, summary, t, recipe, s.noteStyle, s),
                if (s.sortByRecipe && sub.isNotEmpty()) "${s.notesFolder}/$sub" else s.notesFolder,
                NoteBuilder.baseName(now, summary.title),
            )
            store.update(id) {
                it.copy(status = CallStatus.SAVED, stepDetail = "", notePath = saved.path, noteUri = saved.uri, noteHash = saved.hash, driveFileId = saved.driveId, driveLink = saved.driveLink)
            }?.let { phone.finished(it, "Saved: ${summary.title}", saved.path) }
        } catch (_: CancellationException) {
            // The call was deleted meanwhile, or the app is going away: only the second ends the queue.
            currentCoroutineContext().ensureActive()
        } catch (e: Throwable) {
            // Also OutOfMemoryError: a long call can ask for more than the phone has, and the app should say so.
            val why = if (e is OutOfMemoryError) "The phone ran out of memory. Close other apps and tap Retry, or pick a smaller speech model." else e.message ?: e.toString()
            store.note(id) { it.copy(status = CallStatus.FAILED, errorMessage = why, stepDetail = "") }
                ?.let { phone.finished(it, "Failed: ${it.title ?: it.originalFilename}", why) }
        }
    }

    /**
     * Fills in the English text of every line. English lines are copied; the rest go to the model in parts of about
     * 12,000 characters, all at once. Progress is kept if a part fails.
     */
    private suspend fun translate(id: String, original: Transcript, s: Settings): Transcript {
        var t = original.copy(
            segments = original.segments.map { if (it.english == null && !original.lineNeedsTranslation(it.text)) it.copy(english = it.text) else it },
        )
        store.setTranscript(id, t)
        val writer = phone.writer()
        val lock = Mutex()
        // A second round catches any line the model left out the first time.
        repeat(2) {
            val parts = Transcript.chunks(t.segments.filter { it.english == null }, 12_000)
            if (parts.isEmpty()) return@repeat
            store.progress(id, "Translating to English" + if (parts.size > 1) " · ${parts.size} parts" else "")
            var done = 0
            coroutineScope {
                parts.map { part ->
                    async {
                        val english = writer.translate(part, s.userName.trim(), s.terms)
                        lock.withLock {
                            t = t.copy(segments = t.segments.map { it.copy(english = it.english ?: english[it.id]) })
                            store.setTranscript(id, t)
                            done += 1
                            if (parts.size > 1) store.progress(id, "Translating to English · $done of ${parts.size} parts done")
                        }
                    }
                }.forEach { it.await() }
            }
        }
        if (!t.isTranslated) throw ApiError.Failed("${writer.service} left part of the transcript untranslated. Tap Retry.")
        return t
    }

    private suspend fun summarize(id: String, t: Transcript, s: Settings): CallSummary {
        val writer = phone.writer()
        val call = step(id, CallStatus.SUMMARIZING, "Sending to ${writer.service}") ?: throw CancellationException()
        val summary = writer.summarize(
            NoteWriter.Input(
                transcript = t,
                recordedAt = call.recordedAt,
                durationSec = call.durationSec,
                sourceLabel = when (call.source) {
                    "record" -> "recorded in the app"
                    "recorder" -> "a phone call from the call recorder"
                    "phone" -> "a phone call recorded by the phone"
                    else -> "imported file \"${call.originalFilename}\""
                },
                recipes = recipes.recipes.value,
                forcedRecipe = if (call.recipeForced) recipes.recipe(call.recipeId) else null,
                userName = s.userName.trim(),
                vocabulary = s.terms,
                effort = s.effort,
                inEnglish = s.notesInEnglish,
            ),
        ) { store.progress(id, it) }
        store.update(id) { it.copy(summary = summary, title = summary.title, recipeId = summary.recipe_id) }
        return summary
    }
}

package app.callfolio.core

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.math.sqrt

class CoreTests {
    private val dir = Files.createTempDirectory("callfolio").toFile()
    private val scope = CoroutineScope(Dispatchers.Default + Job())
    @After fun cleanUp() { scope.cancel(); dir.deleteRecursively() }

    private val call = Call("id-1", 1_700_000_000_000, 1_700_000_000_000, "record", "x.m4a", "x.m4a", 90.0)
    private val summary = CallSummary(
        "Title", "en", "meeting", "Short.", listOf(CallSummary.Section("Decisions", "- Yes")), listOf(CallSummary.TaskItem("Do it", "Me", "2026-01-31")),
        listOf(CallSummary.Speaker("1", "Dana")), "```mermaid\nflowchart TD\n A-->B\n```", listOf("x"), CallSummary.SaveDecision(true, ""),
    )
    private fun transcript(vararg lines: String, language: String = "en") =
        Transcript("whisper", lines.mapIndexed { i, l -> TranscriptSegment(i, "1", i * 1000, i * 1000 + 900, l) }, true, language)

    // MARK: Notes

    private fun note(style: NoteStyle, s: CallSummary = summary) = NoteBuilder.markdown(call, s, transcript("Hello"), null, style, Settings())

    @Test fun obsidianStyle() {
        val n = note(NoteStyle.OBSIDIAN)
        assertTrue(n.startsWith("---\nsummary: \"Short.\""))
        for (part in listOf("> [!summary] TL;DR", "## Decisions", "- [ ] Do it — Me 📅 2026-01-31", "```mermaid\nflowchart", "> [!quote]- Full transcript", "> `00:00` **Dana:** Hello")) {
            assertTrue(part, n.contains(part))
        }
        assertEquals(1, Regex("```mermaid").findAll(n).count())
    }

    @Test fun plainStylesHaveNothingOnlyObsidianReads() {
        val plain = note(NoteStyle.PLAIN)
        val document = note(NoteStyle.DOCUMENT)
        for (n in listOf(plain, document)) {
            assertTrue(n.startsWith("# Title\n"))
            assertFalse(n.contains("[!"))
            assertFalse(n.contains("callfolio_id"))
            assertTrue(n.contains("## Full transcript"))
            assertTrue(n.contains("**Dana:** Hello"))
        }
        assertTrue(plain.contains("- [ ] Do it — Me (2026-01-31)"))
        assertTrue(plain.contains("```mermaid"))
        assertTrue(document.contains("- Do it — Me (2026-01-31)"))
        assertFalse(document.contains("mermaid"))
    }

    @Test fun namesAreSafeInAFolder() {
        val name = NoteBuilder.baseName(call, "../a/b: \"c\" [d]\n#e.")
        assertTrue(name, Regex("""\d{4}-\d{2}-\d{2} \d{4} a b c d e""").matches(name.replace(" .. ", " ").replace("  ", " ")) || !name.contains('/'))
        assertFalse(name.any { it in "/\\:*?\"<>|#^[]\n" })
        assertEquals("Calls", Settings(callsFolder = "../..").notesFolder)
        assertEquals("a/b", Settings(callsFolder = "/a/ ../b/").notesFolder)
    }

    @Test fun extraPropertiesCannotCloseTheHeader() =
        assertEquals(listOf("status: unread", "type: source"), Settings(extraProperties = "status: unread\n---\n\ntype: source").extraLines)

    // MARK: Transcripts

    @Test fun translationByLanguageNotOnlyByScript() {
        val he = transcript("שלום, מה שלומך היום?", "Send me the invoice", language = "he")
        assertTrue(he.lineNeedsTranslation(he.segments[0].text))
        assertFalse(he.lineNeedsTranslation(he.segments[1].text))
        assertTrue(transcript("Hola", "Claro, dime", language = "es").lineNeedsTranslation("Claro, dime"))
        assertFalse(transcript("Hello").lineNeedsTranslation("Hello"))
    }

    @Test fun rightToLeftGoesByTheFirstLetter() {
        assertTrue(isRtl("12:30 שלום"))
        assertFalse(isRtl("Dana שלום"))
    }

    // MARK: Cutting audio for Whisper

    private fun tone(seconds: Double, rate: Int = SpeechPlan.RATE, hz: Double = 440.0) =
        FloatArray((seconds * rate).toInt()) { (0.5 * sin(2 * PI * hz * it / rate)).toFloat() }

    @Test fun turnsOfOneSpeakerJoinAndInterjectionsDoNotCut() {
        val p = SpeechPlan.pieces(
            listOf(Turn(4, 0.0, 5.0), Turn(4, 5.4, 9.0), Turn(1, 6.0, 6.4), Turn(1, 9.2, 12.0), Turn(4, 11.5, 15.0), Turn(4, 15.0, 15.1)), tone(16.0),
        )
        assertEquals(listOf(4, 1, 4), p.map { it.speaker })
        assertEquals(0.0 to 9.0, p[0].start to p[0].end)
        assertEquals(12.0, p[2].start, 1e-9)
        val t = SpeechPlan.transcript(p.zip(listOf("Hi.", "Hello.", "Right.")), "en")
        assertEquals(listOf("1", "2", "1"), t.segments.map { it.speaker })
    }

    @Test fun longTalkIsCutWhereItIsQuiet() {
        val s = tone(60.0)
        for (i in 20 * SpeechPlan.RATE until 21 * SpeechPlan.RATE) s[i] = 0f
        val p = SpeechPlan.whole(s)
        assertTrue(p.all { it.length <= 28.0 })
        assertTrue("${p[0].end}", p[0].end in 20.0..21.0)
        assertEquals(60.0, p.last().end, 1e-9)
        assertTrue(p.zipWithNext().all { (a, b) -> a.end == b.start })
    }

    @Test fun stuckAndEmptyAnswersAreCleaned() {
        assertEquals("", SpeechPlan.clean("[BLANK_AUDIO]"))
        assertEquals("", SpeechPlan.clean(" ... "))
        assertEquals("I think so", SpeechPlan.clean("I think so I think so I think so I think so I think so"))
        assertEquals("No, no, that is fine.", SpeechPlan.clean(" No, no, that is fine."))
    }

    /** A tone below 8 kHz comes through at full strength; one above it must vanish, not fold back as noise. */
    @Test fun resamplingKeepsSpeechAndDropsWhatDoesNotFit() {
        fun loudness(rate: Int, hz: Double): Pair<Double, Int> {
            val r = Resampler(rate, 0)
            tone(2.0, rate, hz).forEach(r::add)
            val out = r.finish()
            val middle = out.copyOfRange(out.size / 4, out.size * 3 / 4)
            return sqrt(middle.sumOf { (it * it).toDouble() } / middle.size) to out.size
        }
        for (rate in listOf(8_000, 11_025, 16_000, 22_050, 44_100, 48_000)) {
            val (level, size) = loudness(rate, 1_000.0)
            assertEquals("$rate", 0.3535, level, 0.01)
            assertTrue("$rate: $size", abs(size - 32_000) < 40)
        }
        assertTrue(loudness(48_000, 12_000.0).first < 0.01)
        val r = Resampler(48_000, 10, limit = 100)
        tone(1.0, 48_000).forEach(r::add)
        assertTrue(r.isFull)
        assertEquals(100, r.finish().size)
    }

    // MARK: Storage

    @Test fun callsAndSettingsSurviveARestart() {
        val store = CallStore(dir)
        store.add(call)
        store.setTranscript("id-1", transcript("Hello"))
        store.update("id-1") { it.copy(summary = summary, status = CallStatus.SAVED) }
        store.progress("id-1", "not stored")
        java.io.File(dir, "broken.call.json").writeText("{")
        val again = CallStore(dir)
        assertEquals(summary, again["id-1"]!!.summary)
        assertEquals("", again["id-1"]!!.stepDetail)
        assertEquals("Hello", again.transcript("id-1")!!.plainText)
        again.delete("id-1")
        assertTrue(CallStore(dir).calls.value.isEmpty())
        assertEquals(listOf("broken.call.json"), dir.list()!!.toList())

        val file = java.io.File(dir, "settings.json")
        SettingsStore(file).update { it.copy(provider = Provider.GROQ, models = mapOf("groq" to "m")) }
        assertEquals("m", Provider.GROQ.model(SettingsStore(file).value))
    }

    // MARK: The queue

    private inner class FakePhone(val language: String = "en", val lines: List<String> = listOf("Hello")) : Phone {
        var saved = mutableListOf<Pair<String, String>>()
        var transcribed = 0
        var failSaving = false
        var during: () -> Unit = {}
        var answer = summary
        val prompts = mutableListOf<String>()
        override suspend fun transcribe(call: Call, onStatus: (String) -> Unit): Transcript { transcribed++; during(); return transcript(*lines.toTypedArray(), language = language) }
        override fun writer() = NoteWriter(object : LanguageModel {
            override suspend fun answer(system: String, user: String, effort: String, schema: JsonObject, onProgress: (AnswerProgress) -> Unit): List<String> {
                prompts += user
                if ("<segments>" in user) {
                    val ids = Regex("""^\[(\d+)]""", RegexOption.MULTILINE).findAll(user).map { it.groupValues[1] }
                    return listOf(ids.joinToString(",", "{\"segments\":[", "]}") { """{"id":$it,"english":"Speaker 1: line $it"}""" })
                }
                return listOf("not json", AppJson.encodeToString(CallSummary.serializer(), answer))
            }
        }, "Test")
        override suspend fun save(call: Call, markdown: String, folder: String, name: String): SavedNote {
            if (failSaving) throw ApiError.Failed("no room")
            saved += folder to markdown
            return SavedNote("$folder/$name.md")
        }
        override fun finished(call: Call, title: String, text: String) {}
    }

    private fun run(phone: FakePhone, settings: Settings = Settings(), more: (Pipeline) -> Unit = {}): Call {
        val store = CallStore(dir)
        val p = Pipeline(store, RecipeStore(java.io.File(dir, "recipes.json")), { settings }, phone, scope)
        fun wait() = runBlocking { withTimeout(10_000) { p.waitUntilIdle() } }
        p.add(call); wait(); more(p); wait()
        return store["id-1"]!!
    }

    @Test fun aCallBecomesASavedNote() {
        val phone = FakePhone()
        val done = run(phone, Settings(sortByRecipe = true))
        assertEquals(CallStatus.SAVED, done.status)
        assertEquals("Calls/Meetings", phone.saved.single().first)
        assertEquals("Title", done.title)
    }

    @Test fun retryAfterAFailureDoesNotTranscribeOrSummarizeAgain() {
        val phone = FakePhone().apply { failSaving = true }
        val done = run(phone) { phone.failSaving = false; it.retry("id-1") }
        assertEquals(CallStatus.SAVED, done.status)
        assertEquals(1, phone.transcribed)
        assertEquals(1, phone.prompts.size)
        assertNull(done.errorMessage)
    }

    @Test fun aCallThatKeepsStoppingTheAppIsNotTriedForever() {
        val store = CallStore(dir)
        store.add(call.copy(status = CallStatus.TRANSCRIBING, attempts = 2))
        val phone = FakePhone()
        val p = Pipeline(store, RecipeStore(java.io.File(dir, "recipes.json")), { Settings() }, phone, scope)
        p.resumeUnfinished()
        assertEquals(CallStatus.FAILED, store["id-1"]!!.status)
        p.retry("id-1")
        runBlocking { withTimeout(10_000) { p.waitUntilIdle() } }
        assertEquals(CallStatus.SAVED, store["id-1"]!!.status)
    }

    @Test fun personalCallsStayInTheAppUnlessAsked() {
        val phone = FakePhone().apply { answer = summary.copy(recipe_id = "personal") }
        var before: List<Pair<String, String>>? = null
        val done = run(phone) { before = phone.saved.toList(); it.saveAnyway("id-1") }
        assertEquals(emptyList<Any>(), before)
        assertEquals(1, phone.saved.size)
        assertEquals(CallStatus.SAVED, done.status)
    }

    @Test fun sensitiveCallsAreNotSaved() {
        val phone = FakePhone().apply { answer = summary.copy(save = CallSummary.SaveDecision(false, "Sensitive data: a card number.")) }
        assertEquals(CallStatus.SKIPPED, run(phone).status)
        assertTrue(phone.saved.isEmpty())
    }

    @Test fun aCallDeletedWhileItIsTranscribedIsNotSentToAModel() {
        for (settings in listOf(Settings(), Settings(notesInEnglish = true))) {
            val store = CallStore(dir)
            val phone = FakePhone("he", listOf("שלום")).apply { during = { store.delete("id-1") } }
            val p = Pipeline(store, RecipeStore(java.io.File(dir, "recipes.json")), { settings }, phone, scope)
            p.add(call)
            runBlocking { withTimeout(10_000) { p.waitUntilIdle() } }
            assertEquals(emptyList<String>(), phone.prompts)
            assertTrue(phone.saved.isEmpty())
        }
    }

    @Test fun whenALaterNoteIsKeptPrivateTheEarlierOneIsMentioned() {
        val phone = FakePhone()
        val done = run(phone) { phone.answer = summary.copy(recipe_id = "personal"); it.resummarize("id-1", "personal") }
        assertEquals(CallStatus.SKIPPED, done.status)
        assertTrue(done.skipReason, done.skipReason!!.endsWith("The note saved earlier is still there: ${done.notePath}"))
        assertEquals(1, phone.saved.size)
    }

    /** With no room left, the app must say so, not close each time it is opened. */
    @Test fun aFullPhoneIsReportedNotFatal() {
        val calls = java.io.File(dir, "calls")
        val store = CallStore(calls)
        val phone = FakePhone().apply { during = { calls.setWritable(false) } }
        val p = Pipeline(store, RecipeStore(java.io.File(dir, "recipes.json")), { Settings() }, phone, scope)
        try {
            p.add(call)
            runBlocking { withTimeout(10_000) { p.waitUntilIdle() } }
            assertEquals(CallStatus.FAILED, store["id-1"]!!.status)
            assertNotNull(store["id-1"]!!.errorMessage)
        } finally {
            calls.setWritable(true)
        }
        phone.during = {}
        p.retry("id-1")
        runBlocking { withTimeout(10_000) { p.waitUntilIdle() } }
        assertEquals("the queue still runs", CallStatus.SAVED, store["id-1"]!!.status)
    }

    @Test fun aNoteKeepsItsPlaceAlsoWithANumber() {
        assertTrue(NoteFiles.samePlace("Calls/2026 Title.md", "Calls", "2026 Title"))
        assertTrue(NoteFiles.samePlace("calls/2026 Title 3.md", "Calls", "2026 Title"))
        assertTrue(NoteFiles.samePlace("Calls/2026 Title (1).md", "Calls", "2026 Title"))
        assertFalse(NoteFiles.samePlace("Calls/2026 Title two.md", "Calls", "2026 Title"))
        assertFalse(NoteFiles.samePlace("Other/2026 Title.md", "Calls", "2026 Title"))
        assertFalse(NoteFiles.samePlace(null, "Calls", "2026 Title"))
        assertEquals("Work/1_1 talks", NoteFiles.clean("/Work/ 1:1 talks/../"))
        assertEquals("Calls", NoteFiles.clean("///"))
    }

    @Test fun silenceIsNotSentToAModel() {
        val phone = FakePhone(lines = emptyList())
        assertEquals("No speech in the recording.", run(phone).skipReason)
        assertTrue(phone.prompts.isEmpty())
    }

    @Test fun hebrewCallIsTranslatedAndTheOriginalIsKept() {
        val phone = FakePhone("he", listOf("שלום", "Send it", "מה קורה"))
        run(phone, Settings(notesInEnglish = true))
        val t = CallStore(dir).transcript("id-1")!!
        assertEquals(listOf("line 0", "Send it", "line 2"), t.segments.map { it.english })
        assertEquals("שלום", t.segments[0].text)
        assertTrue(phone.prompts.last().contains("line 0"))
        assertTrue(phone.saved.single().second.contains("translated to English"))
    }

    @Test fun theModelSeesTheRecipesAndTheRules() {
        val input = NoteWriter.Input(transcript("Hello"), 0, 60.0, "x", Recipe.builtIn, Recipe.builtIn[1], "Dana", listOf("Omer"), "high", false)
        val p = NoteWriter.systemPrompt(input)
        for (part in listOf("You write notes from recorded conversations for Dana. Dana recorded this", "- id: personal\n  name: Personal call", "The user chose the recipe \"meeting\"", "# How to write it\n- Use only", "Sensitive data:")) assertTrue(part, p.contains(part))
        assertFalse(p.contains("$"))
        assertTrue(NoteWriter.userMessage(input).contains("[00:00] Speaker 1: Hello"))
    }
}

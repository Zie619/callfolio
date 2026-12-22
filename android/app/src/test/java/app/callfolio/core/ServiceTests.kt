package app.callfolio.core

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.put
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files

class FakeKeys(vararg keys: Pair<String, String>) : Keys {
    private val map = mutableMapOf(*keys)
    override fun get(name: String) = map[name]
    override fun set(name: String, value: String?): Boolean { if (value == null) map.remove(name) else map[name] = value; return true }
}

/** What Callfolio sends to each kind of service, and how it reads the answers. A local server answers in their place. */
class ServiceTests {
    private val server = MockWebServer()
    private val schema = NoteWriter.schema(listOf("meeting"))
    private val seen = mutableListOf<Seen>()

    private class Seen(r: RecordedRequest) {
        val method = r.method
        val url = r.url.toString()
        val path = r.url.encodedPath
        val headers = r.headers
        val text = r.body?.utf8().orEmpty()
        val body: JsonObject get() = Http.json(text)!!
    }

    @Before fun start() = server.start()
    @After fun stop() = server.close()

    private fun answer(code: Int, body: String, type: String = "application/json") =
        server.enqueue(MockResponse.Builder().code(code).setHeader("Content-Type", type).body(body).build())

    private fun <T> asking(block: suspend () -> T): T = try {
        runBlocking { block() }
    } finally {
        while (true) seen += Seen(server.takeRequest(50, java.util.concurrent.TimeUnit.MILLISECONDS) ?: break)
    }

    private fun failure(block: suspend () -> Unit): String {
        try { asking(block) } catch (e: ApiError) { return e.message!! }
        fail("accepted")
        return ""
    }

    // MARK: Claude

    private fun claudeStream(stop: String, fallback: Boolean = false) = buildString {
        fun event(type: String, rest: String) = append("event: $type\ndata: {\"type\":\"$type\",$rest}\n\n")
        event("message_start", """"message":{"id":"m","type":"message","role":"assistant","model":"m","content":[],"stop_reason":null,"stop_sequence":null,"usage":{"input_tokens":1,"output_tokens":1}}""")
        event("content_block_start", """"index":0,"content_block":{"type":"thinking","thinking":"","signature":""}""")
        if (fallback) {
            event("content_block_start", """"index":1,"content_block":{"type":"text","text":""}""")
            event("content_block_delta", """"index":1,"delta":{"type":"text_delta","text":"half an ans"}""")
            event("content_block_start", """"index":2,"content_block":{"type":"fallback","from":{"model":"a"},"to":{"model":"b"}}""")
        }
        event("content_block_start", """"index":3,"content_block":{"type":"text","text":""}""")
        event("content_block_delta", """"index":3,"delta":{"type":"text_delta","text":"{\"a\""}""")
        event("content_block_delta", """"index":3,"delta":{"type":"text_delta","text":":1}"}""")
        event("message_delta", """"delta":{"stop_reason":"$stop","stop_sequence":null},"usage":{"output_tokens":5}""")
        append("event: message_stop\ndata: {\"type\":\"message_stop\"}\n\n")
    }

    private suspend fun claude(model: String = ClaudeClient.DEFAULT_MODEL, steps: MutableList<AnswerProgress> = mutableListOf()) =
        ClaudeClient("test-key", model, server.url("/").toString().trimEnd('/')).answer("S", "U", "high", schema) { steps += it }

    @Test fun claudeRequestAndAnswer() {
        answer(200, claudeStream("end_turn"), "text/event-stream")
        val steps = mutableListOf<AnswerProgress>()
        assertEquals("{\"a\":1}", asking { claude(steps = steps) }.first())
        assertTrue(steps.containsAll(listOf(AnswerProgress.Reading, AnswerProgress.Thinking)))
        val r = seen.single()
        assertEquals("/v1/messages", r.path)
        assertEquals("Bearer test-key", r.headers["Authorization"])
        assertEquals("server-side-fallback-2026-07-01", r.headers["anthropic-beta"])
        assertEquals("claude-opus-5-5", r.body.str("model"))
        assertEquals("default", r.body.str("fallbacks"))
        assertEquals(JsonPrimitive(true), r.body["stream"])
        assertEquals("high", r.body.obj("output_config")!!.str("effort"))
        val format = r.body.obj("output_config").obj("format")!!
        assertEquals("json_schema", format.str("type"))
        assertEquals(schema, format["schema"])
        val system = r.body.list("system").single()
        assertEquals("S", system.str("text"))
        assertEquals("ephemeral", system.obj("cache_control")!!.str("type"))
        assertNull("thinking is left to the model", r.body["thinking"])
    }

    @Test fun haikuIsAskedWithoutFallback() {
        answer(200, claudeStream("end_turn"), "text/event-stream")
        asking { claude("claude-haiku-5-5") }
        assertNull(seen[0].body["fallbacks"])
        assertNull(seen[0].headers["anthropic-beta"])
    }

    @Test fun textAfterAModelSwitchWins() {
        answer(200, claudeStream("end_turn", fallback = true), "text/event-stream")
        assertEquals("{\"a\":1}", asking { claude() }.first())
    }

    @Test fun claudeStopReasonsAreErrors() {
        for ((stop, words) in listOf("refusal" to "declined", "max_tokens" to "cut off", "schema_enforcement_failed" to "could not read")) {
            answer(200, claudeStream(stop), "text/event-stream")
            assertTrue(stop, failure { claude() }.contains(words))
        }
    }

    @Test fun badKeySaysSo() {
        answer(401, """{"type":"error","error":{"type":"authentication_error","message":"invalid x-api-key"}}""")
        assertTrue(failure { claude() }.contains("rejected the API key"))
    }

    @Test fun claudeModelsAreListed() {
        answer(200, """{"data":[{"type":"model","id":"claude-x","display_name":"X","created_at":"2026-01-01T00:00:00Z"}],"has_more":false,"first_id":"claude-x","last_id":"claude-x"}""")
        assertEquals(listOf("claude-x"), asking { ClaudeClient("k", "", server.url("/").toString().trimEnd('/')).models() })
    }

    // MARK: Everyone else

    private suspend fun other() = OpenAIStyleClient("Test", server.url("/v1"), "test-key", "m").answer("S", "U", "high", schema) {}
    private fun chat(finish: String) = """
        data: {"choices":[{"delta":{"role":"assistant","content":""}}]}

        data: {"choices":[{"delta":{"content":"```json\n{\"a\""}}]}

        data: {"choices":[{"delta":{"content":":1}\n```"},"finish_reason":"$finish"}]}

        data: [DONE]

    """.trimIndent()

    @Test fun chatCompletionsRequestAndAnswer() {
        answer(200, chat("stop"), "text/event-stream")
        assertEquals("{\"a\":1}", asking { other() }.first())
        assertEquals("/v1/chat/completions", seen[0].path)
        assertEquals("Bearer test-key", seen[0].headers["Authorization"])
        assertEquals("json_schema", seen[0].body.obj("response_format")!!.str("type"))
    }

    @Test fun modelWithoutSchemaSupportIsAskedInWords() {
        answer(400, """{"error":{"message":"response_format is not supported"}}""")
        answer(200, chat("stop"), "text/event-stream")
        assertEquals("{\"a\":1}", asking { other() }.first())
        assertEquals(2, seen.size)
        assertNull(seen[1].body["response_format"])
        assertTrue(seen[1].body.list("messages")[0].str("content")!!.contains("JSON Schema"))
    }

    @Test fun cutOffAnswerIsAnError() {
        answer(200, chat("length"), "text/event-stream")
        assertTrue(failure { other() }.contains("cut off"))
    }

    @Test fun jsonIsFoundInsideAnswer() {
        assertEquals("{\"a\":1}", OpenAIStyleClient.jsonObject("{\"a\":1}"))
        assertEquals("{\"a\":{\"b\":2}}", OpenAIStyleClient.jsonObject("Here it is:\n```json\n{\"a\":{\"b\":2}}\n```"))
        assertEquals("{\"a\":1}", OpenAIStyleClient.jsonObject("<think>maybe {x}</think>{\"a\":1}"))
        assertEquals("", OpenAIStyleClient.jsonObject("sorry"))
    }

    // MARK: Calls never travel over plain http, except at home

    @Test fun plainHttpOnlyOnTheLocalNetwork() {
        for (h in listOf("localhost", "my-mac.local", "my-mac", "192.168.1.20", "10.0.0.5", "172.20.1.1", "100.101.102.103", "127.0.0.1")) assertTrue(h, Provider.isLocal(h))
        for (h in listOf("example.com", "8.8.8.8", "172.32.0.1", "192.169.1.1", "100.128.0.1", "local.example.com", "192.168.1.1.example.com", "2001:db8::1")) assertFalse(h, Provider.isLocal(h))
    }

    @Test fun customAddressMustBeHttpsOutsideTheNetwork() {
        fun at(a: String) = Provider.CUSTOM.checkedAddress(Settings(addresses = mapOf("custom" to a))).toString()
        assertThrows(ApiError.Failed::class.java) { at("http://api.example.com/v1") }
        assertThrows(ApiError.Failed::class.java) { at("nonsense") }
        assertEquals("https://api.example.com/v1", at("https://api.example.com/v1/"))
        assertEquals("http://my-mac.local:11434/v1", at("http://my-mac.local:11434/v1"))
    }

    @Test fun whatIsMissingIsSaid() {
        assertEquals("your Claude API key", Provider.CLAUDE.missing(Settings(), FakeKeys()))
        assertNull(Provider.CLAUDE.missing(Settings(), FakeKeys("claude" to "k")))
        assertEquals("a Groq model", Provider.GROQ.missing(Settings(), FakeKeys("groq" to "k")))
        assertEquals("the address of your model", Provider.LOCAL.missing(Settings(), FakeKeys()))
    }

    // MARK: Soniox

    @Test fun sonioxJobFromUploadToCleanUp() {
        val file = File.createTempFile("call", ".amr").apply { writeText("audio"); deleteOnExit() }
        for (a in listOf("""{"id":"f1"}""", """{"id":"j1"}""", """{"status":"completed"}""",
            """{"tokens":[{"text":"Hi","start_ms":0,"end_ms":300,"speaker":"1","language":"en"},{"text":" Dana.","start_ms":300,"end_ms":700,"speaker":"1","language":"en"},{"text":"שלום","start_ms":900,"end_ms":1200,"speaker":2,"language":"he"}]}""",
            "{}", "{}")) answer(200, a)
        val s = SonioxClient("k", server.url("/v1").toString())
        val t = asking {
            val f = s.upload(file)
            val j = s.createTranscription(f, listOf("Dana"), "he")
            s.waitUntilDone(j) {}
            s.transcript(j).also { s.cleanUp(j, f) }
        }
        assertEquals(listOf("Hi Dana.", "שלום"), t.segments.map { it.text })
        assertEquals(listOf("1", "2"), t.speakerLabels)
        assertEquals("en", t.language)
        assertTrue(seen[0].text.contains("filename=\"call.amr\""))
        assertEquals(listOf("he", "en"), seen[1].body["language_hints"]!!.jsonArray.map { (it as JsonPrimitive).content })
        assertEquals(listOf("DELETE", "DELETE"), seen.takeLast(2).map { it.method })
    }

    // MARK: Google Drive

    private var top: String? = null
    private suspend fun save(previous: String? = null, asDoc: Boolean = true) =
        DriveApi("t", server.url("/").toString().trimEnd('/')).save("# Hi", "Note", "Calls", asDoc, previous, top) { top = it }

    @Test fun driveMakesFoldersThenADoc() {
        for (a in listOf("""{"files":[]}""", """{"id":"top"}""", """{"files":[{"id":"calls"}]}""", """{"id":"note","webViewLink":"https://docs.google.com/x"}""")) answer(200, a)
        assertEquals(DriveApi.Saved("note", "https://docs.google.com/x"), asking { save() })
        assertEquals(listOf("GET", "POST", "GET", "POST"), seen.map { it.method })
        assertEquals("Callfolio", seen[1].body.str("name"))
        assertTrue(seen[2].url.contains("top"))
        assertTrue(seen[3].url.contains("/upload/drive/v3/files?uploadType=multipart"))
        assertTrue(seen[3].headers["Content-Type"]!!.startsWith("multipart/related; boundary="))
        assertTrue(seen[3].text.contains("application/vnd.google-apps.document"))
        assertTrue(seen[3].text.contains(Regex("Content-Type: text/markdown; charset=utf-8\r\n(Content-Length: 4\r\n)?\r\n# Hi\r\n--")))
        assertTrue(seen.all { it.headers["Authorization"] == "Bearer t" })
        assertEquals("top", top)
    }

    @Test fun driveReplacesTheSameNote() {
        answer(200, """{"id":"note","trashed":false}""")
        assertEquals("note", asking { save("note", asDoc = false) }.id)
        assertEquals("PATCH", seen.single().method)
        assertTrue(seen[0].text.contains("Note.md"))
    }

    @Test fun driveNoteDeletedByTheUserIsWrittenAgain() {
        top = "top"
        answer(404, "{}")
        for (a in listOf("""{"trashed":false}""", """{"files":[{"id":"calls"}]}""", """{"id":"new"}""")) answer(200, a)
        assertEquals("new", asking { save("old") }.id)
    }

    @Test fun driveRefusalIsNotCalledAKeyProblem() {
        answer(403, """{"error":{"message":"The API is not enabled"}}""")
        val m = failure { save("x") }
        assertTrue(m.contains("not enabled"))
        assertFalse(m.contains("API key"))
    }

    // MARK: Speech model downloads

    @Test fun aStoppedDownloadGoesOnAndAWrongFileIsThrownAway() {
        val dir = Files.createTempDirectory("models").toFile()
        val content = "0123456789".repeat(100)
        val whole = File(dir, "whole").apply { writeText(content) }
        val file = ModelFile("m.onnx", server.url("/m").toString(), 1000, SpeechStore.sha256(whole))
        File(dir, "m.onnx.part").writeText(content.take(400))
        val store = SpeechStore(dir, kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Unconfined))
        answer(206, content.drop(400))
        var last = 0f
        asking { store.fetch(listOf(file to dir)) { last = it } }
        assertEquals("bytes=400-", seen[0].headers["Range"])
        assertEquals(content, File(dir, "m.onnx").readText())
        assertEquals(1f, last)

        File(dir, "m.onnx").delete()
        answer(200, "x".repeat(1000))
        assertTrue(failure { store.fetch(listOf(file to dir)) {} }.contains("checksum"))
        assertTrue(dir.list()!!.none { it.startsWith("m.onnx") })
        dir.deleteRecursively()
    }

    @Test fun errorsWithoutAnswerAreReadable() {
        val url = server.url("/v1")
        server.close()
        val m = failure { OpenAIStyleClient("Test", url, null, "m").answer("", "", "low", buildJsonObject { put("a", 1) }) {} }
        assertTrue(m, m.startsWith("Could not reach Test."))
    }
}

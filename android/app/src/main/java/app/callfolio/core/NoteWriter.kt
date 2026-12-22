package app.callfolio.core

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * Turns a transcript into a note, with whichever model the user picked: one request translates the transcript (only
 * when notes are in English and the call was not), one writes the whole note. The prompts are the iPhone app's.
 */
class NoteWriter(private val model: LanguageModel, /** The provider's name, for progress and errors. */ val service: String) {

    data class Input(
        val transcript: Transcript,
        val recordedAt: Long,
        val durationSec: Double,
        val sourceLabel: String,
        val recipes: List<Recipe>,
        val forcedRecipe: Recipe?,
        val userName: String,
        val vocabulary: List<String>,
        val effort: String,
        /** The note is in English and the model reads the English transcript. False: it is in the call's own language. */
        val inEnglish: Boolean,
    )

    suspend fun summarize(input: Input, onProgress: (String) -> Unit): CallSummary {
        val texts = model.answer(systemPrompt(input), userMessage(input), input.effort, schema(input.recipes.map { it.id })) { step ->
            onProgress(
                when (step) {
                    AnswerProgress.Reading -> "$service is reading the transcript"
                    AnswerProgress.Thinking -> "$service is thinking"
                    is AnswerProgress.Writing -> "$service is writing the note · ${step.characters / 1000 + 1}k chars"
                },
            )
        }
        val summary = texts.firstNotNullOfOrNull { runCatching { AppJson.decodeFromString<CallSummary>(it) }.getOrNull() }
            ?: throw ApiError.BadResponse(service)
        // Smaller models leave headings with nothing under them.
        return summary.copy(sections = summary.sections.filter { it.body_markdown.isNotBlank() })
    }

    @Serializable private data class Line(val id: Int, val english: String)
    @Serializable private data class Translation(val segments: List<Line>)

    /** Translates transcript lines into English. Returns the English text by segment id. */
    suspend fun translate(segments: List<TranscriptSegment>, userName: String, vocabulary: List<String>): Map<Int, String> {
        val lines = buildList {
            if (vocabulary.isNotEmpty()) add("Terms that may come up: ${vocabulary.joinToString(", ")}")
            add("")
            add("<segments>")
            for (s in segments) add("[${s.id}]" + (s.speaker?.let { " Speaker $it:" } ?: "") + " " + s.text.replace("\n", " "))
            add("</segments>")
        }
        val texts = model.answer(translationPrompt(userName), lines.joinToString("\n"), "low", translationSchema) {}
        val out = texts.firstNotNullOfOrNull { runCatching { AppJson.decodeFromString<Translation>(it) }.getOrNull() }
            ?: throw ApiError.BadResponse(service)
        // Smaller models copy the "Speaker 1:" label into the text.
        return out.segments.reversed().associate { it.id to it.english.replace(Regex("^Speaker \\w+:\\s*"), "") }
    }

    companion object {
        fun systemPrompt(input: Input): String {
            val name = input.userName.ifEmpty { "the user" }
            val recipeList = input.recipes.joinToString("\n") { r ->
                """
                - id: ${r.id}
                  name: ${r.name}
                  use for: ${r.purpose}
                  sections: ${r.sections.joinToString(" | ")}
                  diagram allowed: ${if (r.allowDiagram) "yes" else "no"}
                  instructions: ${r.instructions.replace("\n", " ")}
                """.trimIndent()
            }
            val recipeRule = if (input.forcedRecipe != null) {
                "The user chose the recipe \"${input.forcedRecipe.id}\" for this recording. Use it and put that id in `recipe_id`."
            } else {
                "Pick the recipe that fits the recording best and put its id in `recipe_id`. If none fits well, use \"meeting\" for conversations and \"voice-note\" for one person talking."
            }
            val language = if (input.inEnglish) {
                "Write the whole note in English: title, TL;DR, headings, bullets, tasks, speaker names, diagram labels and tags. When the call was in another language, the transcript you get is already translated into English. Quote people from this English transcript. Write people's names and places in English letters. `language` is always \"en\"."
            } else {
                "Write the whole note in the main language of the recording: title, TL;DR, headings (translate the recipe's section names), bullets, tasks and diagram labels. Keep words that were said in another language as they were said. Tags stay in English. `language` is the two-letter code of the language you wrote in, for example \"en\", \"he\" or \"es\"."
            }
            return """
You write notes from recorded conversations for $name. $name recorded this (a phone call, a meeting, or a voice note) and reads the note later, often on a phone.

# Language
$language

# Recipe
$recipeRule
Use the recipe's sections as `sections`, in that order. Leave a section out only when the recording has nothing for it. Follow the recipe's instructions.

Recipes:
$recipeList

# How to write it
- Use only what is in the transcript. Do not add facts. If something important is unclear, say briefly that it is unclear.
- Be concrete: names, numbers, amounts, dates. Prefer short bullet points ("- ") to long paragraphs. Use bold rarely.
- Quote people word for word when their exact words matter, with the timestamp, like (12:04).
- The transcript comes from speech recognition. Fix obvious recognition errors quietly, especially names and the terms listed in the request.
- `title`: 3 to 8 words on what the recording was about, with no date. Do not use the characters / \ : * ? " < > | # [ ].
- `tldr`: one to three sentences: what happened and what matters next.
- `tasks`: concrete follow-ups that someone committed to or clearly has to do. `owner` is the person's name, or "" if unknown. `due` is the deadline as said (for example "Sunday" or "2026-12-15"), or "". Use an empty list when there are none.
- `speakers`: map every speaker label in the transcript ("1", "2", ...) to a name. Use names said in the recording. $name is usually one of the speakers; work out which one from the context. If you cannot tell who someone is, use a role such as "Customer" or "Speaker 2". Use an empty list when the transcript has no speaker labels.
- `diagram_mermaid`: Mermaid source without a code fence, only when the recipe allows diagrams and a diagram makes the note clearer (a process, a flow, an org chart, a timeline). Use `flowchart TD` or `timeline`, and put every node label in double quotes, like A["Excel export"]. Otherwise "".
- `tags`: 2 to 6 lowercase topic tags, with words joined by "-" and no "#". The recipe's own tags are added automatically, so do not repeat them.
- `save`: set `should_save` to false in two cases only. (1) Nothing in the recording is worth keeping: silence, a pocket or test recording, a wrong number, or a few seconds of small talk with no information; when in doubt, save. (2) The recording holds data that should not sit among ordinary notes: bank, card or ID numbers, or passwords and keys; then `reason` starts with "Sensitive data:" and names the kind without repeating it. `reason` is one short sentence.
""".trim('\n')
        }

        fun userMessage(input: Input): String = buildList {
            val at = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm (EEEE)", Locale.ENGLISH).withZone(ZoneId.systemDefault())
            add("Recorded: ${at.format(Instant.ofEpochMilli(input.recordedAt))}")
            add("Length: ${formatClock(input.durationSec)}")
            add("Source: ${input.sourceLabel}")
            if (input.vocabulary.isNotEmpty()) add("Terms that may come up: ${input.vocabulary.joinToString(", ")}")
            if (input.inEnglish && input.transcript.spokenLanguage != "en") add("The transcript is an English translation of the call.")
            if (!input.transcript.hasSpeakers) add("This transcript has no speaker labels.")
            add("")
            add("<transcript>")
            add(input.transcript.promptText(input.inEnglish))
            add("</transcript>")
        }.joinToString("\n")

        fun translationPrompt(userName: String): String {
            val name = userName.ifEmpty { "the user" }
            return """
You translate transcripts of recorded conversations into English, for $name's notes. The transcript comes from speech recognition, and English words may be mixed in.

Each input line is one segment: `[id] Speaker N: words`. Translate every segment into clear, natural English:
- Keep the meaning, tone and level of detail. Do not summarize, shorten, explain or add anything. Translate questions as questions and hesitations as they are.
- Keep English words, product names, company names, numbers, amounts and currencies as they were said (₪8,000 stays ₪8,000).
- Write names of people, companies and places in English letters (דנה → Dana, Юлия → Yulia).
- Speech recognition makes mistakes. When the context makes the intended word clear, translate what was meant, especially for the terms listed. When a part cannot be understood, write [unclear].
- A segment that is already in English stays as it is.

Return one item per input segment, with the same `id`, in the same order. Never merge, split or skip segments. Do not include the speaker label in `english`.
""".trim('\n')
        }

        private val text = buildJsonObject { put("type", "string") }

        private fun obj(vararg properties: Pair<String, JsonObject>) = buildJsonObject {
            put("type", "object")
            put("additionalProperties", false)
            put("required", JsonArray(properties.map { it.first }.sorted().map(::JsonPrimitive)))
            put("properties", JsonObject(properties.toMap()))
        }

        private fun list(items: JsonObject) = buildJsonObject { put("type", "array"); put("items", items) }

        val translationSchema: JsonObject =
            obj("segments" to list(obj("id" to buildJsonObject { put("type", "integer") }, "english" to text)))

        fun schema(recipeIds: List<String>): JsonObject = obj(
            "title" to text,
            "language" to text,
            "recipe_id" to buildJsonObject { put("type", "string"); put("enum", JsonArray(recipeIds.map(::JsonPrimitive))) },
            "tldr" to text,
            "sections" to list(obj("heading" to text, "body_markdown" to text)),
            "tasks" to list(obj("text" to text, "owner" to text, "due" to text)),
            "speakers" to list(obj("label" to text, "name" to text)),
            "diagram_mermaid" to text,
            "tags" to list(text),
            "save" to obj("should_save" to buildJsonObject { put("type", "boolean") }, "reason" to text),
        )
    }
}

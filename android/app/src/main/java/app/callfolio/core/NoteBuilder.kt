package app.callfolio.core

import java.security.MessageDigest
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/** Turns the summary and the transcript into a Markdown note. The same notes as the iPhone app's. */
object NoteBuilder {
    private fun at(ms: Long, pattern: String): String =
        DateTimeFormatter.ofPattern(pattern, Locale.ENGLISH).withZone(ZoneId.systemDefault()).format(Instant.ofEpochMilli(ms))

    fun baseName(call: Call, title: String): String {
        val clean = title.map { if (it in "/\\:*?\"<>|#^[]\n\r\t") ' ' else it }.joinToString("")
            .replace(Regex(" {2,}"), " ").trim { it.isWhitespace() || it == '.' }.take(80).trim()
        return "${at(call.recordedAt, "yyyy-MM-dd HHmm")} $clean".trim()
    }

    fun markdown(call: Call, s: CallSummary, transcript: Transcript, recipe: Recipe?, style: NoteStyle, settings: Settings): String {
        val day = at(call.recordedAt, "yyyy-MM-dd")
        val time = at(call.recordedAt, "HH:mm")
        val recipeName = recipe?.name ?: s.recipe_id
        val translated = transcript.spokenLanguage != "en" && s.language.startsWith("en") && transcript.isTranslated
        val how = "Summary by ${settings.provider.label}, full transcript at the end" +
            (if (translated) ", translated to English (the original stays in Callfolio)" else "") + "."
        val transcriptTitle = if (s.isHebrew) "תמליל מלא" else "Full transcript"
        val out = mutableListOf<String>()

        if (style != NoteStyle.OBSIDIAN) {
            out += listOf("# ${s.title}", "", "*$day $time · ${formatMinutes(call.durationSec)} · $recipeName*", "", s.tldr, "")
            out += body(s, style)
            out += listOf("## $transcriptTitle", "")
            for (line in transcriptLines(transcript, s)) out += listOf(line, "")
            out += listOf("---", "", "*$how*", "")
            return stripDirectionMarks(out.joinToString("\n"))
        }

        val oneLine = s.tldr.lines().map { it.trim() }.filter { it.isNotEmpty() }.joinToString(" ")
        val names = s.speakers.map { it.name }.filter { it.isNotEmpty() }
        val tags = (recipe?.tags.orEmpty() + s.tags).distinctBy { it.lowercase() }.map(::tagSafe).filter { it.isNotEmpty() }
        out += "---"
        out += "summary: ${yaml(oneLine.ifEmpty { s.title })}"
        out += "url: ${yaml("callfolio://call/${call.id}")}"
        out += "captured: ${at(call.importedAt, "yyyy-MM-dd")}"
        out += "captured_by: callfolio"
        out += "lang: ${s.language.lowercase().filter { it.isLetter() || it == '-' }.take(8)}"
        out += "spoken_lang: ${transcript.spokenLanguage}"
        out += "date: $day"
        out += "time: ${yaml(time)}"
        out += "duration: ${yaml(formatClock(call.durationSec))}"
        out += "aliases: [${yaml(s.title)}]"
        out += "callfolio_recipe: ${s.recipe_id}"
        if (names.isNotEmpty()) out += "speakers: [${names.joinToString(", ", transform = ::yaml)}]"
        out += "tags: [${tags.joinToString(", ")}]"
        out += "transcribed_by: ${transcript.provider}"
        out += "callfolio_id: ${call.id}"
        out += settings.extraLines
        out += listOf("---", "", "# ${s.title}", "")
        val from = when (call.source) {
            "recorder" -> "Phone call, from the call recorder,"
            "phone" -> "Phone call"
            else -> "Recorded"
        }
        out += "> [!info] Callfolio call note"
        out += "> $from $day $time · ${formatClock(call.durationSec)} · recipe: $recipeName. $how The audio stays in the Callfolio app and is deleted after ${settings.keepAudioDays} days."
        out += listOf("", "> [!summary] TL;DR")
        out += s.tldr.lines().map { "> $it" }
        out += ""
        out += body(s, style)
        out += "> [!quote]- $transcriptTitle"
        for (line in transcriptLines(transcript, s)) out += listOf("> $line", ">")
        if (out.last() == ">") out.removeAt(out.lastIndex)
        out += ""
        return stripDirectionMarks(out.joinToString("\n"))
    }

    /** Sections, tasks and diagram: the same in every style, apart from what a document cannot show. */
    private fun body(s: CallSummary, style: NoteStyle): List<String> = buildList {
        for (section in s.sections) {
            if (section.body_markdown.isBlank()) continue
            addAll(listOf("## ${section.heading}", "", section.body_markdown.trim(), ""))
        }
        if (s.tasks.isNotEmpty()) {
            addAll(listOf("## ${if (s.isHebrew) "משימות" else "Tasks"}", ""))
            for (t in s.tasks) {
                val due = when {
                    t.due.isEmpty() -> ""
                    style == NoteStyle.OBSIDIAN && Regex("""\d{4}-\d{2}-\d{2}""").matches(t.due) -> " 📅 ${t.due}"
                    else -> " (${t.due})"
                }
                add((if (style == NoteStyle.DOCUMENT) "- " else "- [ ] ") + t.text + (if (t.owner.isEmpty()) "" else " — ${t.owner}") + due)
            }
            add("")
        }
        val diagram = s.diagram_mermaid.trim().removePrefix("```mermaid").removePrefix("```").removeSuffix("```").trim()
        if (diagram.isNotEmpty() && style != NoteStyle.DOCUMENT) {
            addAll(listOf("## ${if (s.isHebrew) "תרשים" else "Diagram"}", "", "```mermaid", diagram, "```", ""))
        }
    }

    private fun transcriptLines(transcript: Transcript, s: CallSummary): List<String> {
        val hasTimes = transcript.segments.any { it.endMs > 0 }
        return transcript.segments.map { seg ->
            (if (hasTimes) "`${Transcript.clock(seg.startMs)}` " else "") +
                (seg.speaker?.let { "**${s.nameFor(it) ?: "Speaker $it"}:** " } ?: "") + seg.englishOrOriginal.replace("\n", " ")
        }
    }

    /** U+200E/F, U+202A–E and U+2066–9: invisible, and they confuse search and scripts. */
    private fun stripDirectionMarks(s: String): String =
        s.filterNot { it.code == 0x200E || it.code == 0x200F || it.code in 0x202A..0x202E || it.code in 0x2066..0x2069 }

    private fun yaml(s: String): String = "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", " ") + "\""

    private fun tagSafe(t: String): String = t.lowercase().replace("#", "").split(Regex("\\s+")).filter { it.isNotEmpty() }
        .joinToString("-").filter { it.isLetterOrDigit() || it in "-_/" }
}

/** Rules for note files that do not depend on Android. */
object NoteFiles {
    fun hash(text: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(text).joinToString("") { "%02x".format(Locale.ROOT, it) }

    /** Android turns these characters into "_" by itself. Doing it first means finding the same folder again next time. */
    fun clean(folder: String): String =
        folder.split('/').map { it.trim().replace(Regex("""["*:<>?|\\\x00-\x1f\x7f]"""), "_") }.filter { it.isNotEmpty() && it != "." && it != ".." }.joinToString("/").ifEmpty { "Calls" }

    /** Whether the note saved at [path] may keep its place for this folder and name. It may have a number at the end. */
    fun samePlace(path: String?, folder: String, name: String): Boolean =
        path != null && Regex(Regex.escape("$folder/$name") + """(?: \d+| \(\d+\))?\.md""", RegexOption.IGNORE_CASE).matches(path)
}

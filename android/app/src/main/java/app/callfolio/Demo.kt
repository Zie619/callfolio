package app.callfolio

import app.callfolio.core.Call
import app.callfolio.core.CallStatus
import app.callfolio.core.CallSummary
import app.callfolio.core.NoteBuilder
import app.callfolio.core.Transcript
import app.callfolio.core.TranscriptSegment
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID

/**
 * A few made-up calls, so the app can be tried, changed and photographed without a key, a model or a real
 * conversation. Only debug builds call this, and release builds drop it. Nobody in it exists.
 */
internal object Demo {
    fun apply() {
        if (app.calls.calls.value.isNotEmpty()) return
        add(bakery, bakeryLines, 0, 9 * 60 + 40, 24.0, "phone")
        add(launch, launchLines, 0, 8 * 60 + 15, 31.0, "record")
        add(idea, ideaLines, 1, 18 * 60 + 5, 3.0, "record")
        add(family, familyLines, 1, 13 * 60 + 20, 7.0, "phone")
    }

    private fun add(s: CallSummary, lines: List<Triple<String?, Int, String>>, daysAgo: Long, minute: Long, minutes: Double, source: String) {
        val at = LocalDate.now().minusDays(daysAgo).atStartOfDay(ZoneId.systemDefault()).plusMinutes(minute).toInstant().toEpochMilli()
        val personal = s.recipe_id == "personal"
        val call = Call(
            UUID.randomUUID().toString(), at, at, source, "Demo", null, minutes * 60, if (personal) CallStatus.SKIPPED else CallStatus.SAVED,
            title = s.title, summary = s, recipeId = s.recipe_id, skipReason = "Personal call: the summary stays in Callfolio.".takeIf { personal },
        )
        app.calls.add(if (personal) call else call.copy(notePath = "Calls/${NoteBuilder.baseName(call, s.title)}.md"))
        val segments = lines.mapIndexed { i, l -> TranscriptSegment(i, l.first, l.second * 1000, (lines.getOrNull(i + 1)?.second ?: (l.second + 6)) * 1000, l.third) }
        app.calls.setTranscript(call.id, Transcript("whisper", segments, lines[0].first != null, "en"))
    }

    // MARK: The calls

    private val bakeryLines = listOf<Triple<String?, Int, String>>(
        Triple("1", 0, "Thanks for making time, Dana. I'd love to understand how orders work at the bakery today."),
        Triple("2", 7, "Sure. It's a mess, honestly. Cafés text me, some call, two of them still send a photo of a paper list."),
        Triple("1", 18, "When did that last go wrong?"),
        Triple("2", 21, "Last Friday. I missed a text from Harbor Café and they opened with no croissants. I drove over 40 myself at seven in the morning."),
        Triple("1", 34, "What have you tried to fix it?"),
        Triple("2", 37, "I paid for an ordering app in the spring, 60 a month. Nobody used it. They don't want another login."),
        Triple("1", 49, "If I put something together by next week, who else should see it?"),
        Triple("2", 54, "Bring it Tuesday at ten. My brother Omer does the deliveries, he should be there too."),
        Triple("1", 62, "Perfect. I'll send you a short summary today."),
    )
    private val bakery = CallSummary(
        title = "How Dana's bakery takes orders", language = "en", recipe_id = "customer-interview",
        tldr = "Orders reach Dana by text, phone and photos of paper lists. A missed text last Friday left a café with no croissants. Next: a demo on Tuesday at 10:00, with her brother Omer.",
        sections = listOf(
            CallSummary.Section(heading = "How they work today", body_markdown = "- Cafés order by **text, phone and photos** of a paper list (00:07)\n- Dana copies everything into one list by hand"),
            CallSummary.Section(heading = "The pain, in their words", body_markdown = "- \"I missed a text from Harbor Café and they opened with no croissants\" (00:21)\n- She drove **40 croissants** over herself at 7:00"),
            CallSummary.Section(heading = "What they have tried or paid for", body_markdown = "- An ordering app, **60 a month**, dropped: \"They don't want another login\" (00:37)"),
            CallSummary.Section(heading = "Commitments and next steps", body_markdown = "- Demo on **Tuesday at 10:00**. Omer, who does the deliveries, joins (00:54)"),
        ),
        tasks = listOf(CallSummary.TaskItem(text = "Send Dana a short summary", owner = "Me", due = "Today"),
                CallSummary.TaskItem(text = "Prepare a demo with no login", owner = "Me", due = "Tuesday 10:00")),
        speakers = listOf(CallSummary.Speaker(label = "1", name = "Me"), CallSummary.Speaker(label = "2", name = "Dana")),
        diagram_mermaid = "flowchart TD\n  A[\"Texts\"] --> D[\"Dana's list\"]\n  B[\"Calls\"] --> D\n  C[\"Photos of paper\"] --> D\n  D --> E[\"Friday bake\"]\n  A -. \"missed\" .-> F[\"No croissants\"]",
        tags = listOf("orders", "bakery"), save = CallSummary.SaveDecision(should_save = true, reason = "A real problem and a next step."))

    private val launchLines = listOf<Triple<String?, Int, String>>(
        Triple("1", 0, "Okay, the launch. Are we still good for the ninth?"),
        Triple("2", 5, "If the payment page is done by Thursday, yes."),
        Triple("3", 10, "It will be. I need the final texts from Noa by Wednesday."),
    )
    private val launch = CallSummary(
        title = "Launch moves to the ninth", language = "en", recipe_id = "meeting",
        tldr = "The launch is set for the 9th, as long as the payment page is done by Thursday. Noa owes the final texts by Wednesday.",
        sections = listOf(CallSummary.Section(heading = "Decisions", body_markdown = "- Launch on **the 9th** (00:00)"),
                   CallSummary.Section(heading = "Open questions", body_markdown = "- Who answers support mail in the first week?")),
        tasks = listOf(CallSummary.TaskItem(text = "Final texts for the payment page", owner = "Noa", due = "Wednesday"), CallSummary.TaskItem(text = "Finish the payment page", owner = "Ben", due = "Thursday")),
        speakers = listOf(CallSummary.Speaker(label = "1", name = "Me"), CallSummary.Speaker(label = "2", name = "Lior"), CallSummary.Speaker(label = "3", name = "Ben")),
        diagram_mermaid = "", tags = listOf("launch"), save = CallSummary.SaveDecision(should_save = true, reason = "Decisions and owners."))

    private val ideaLines = listOf<Triple<String?, Int, String>>(Triple(null, 0, "Idea while walking. What if the weekly report wrote itself from the calls of that week?"))
    private val idea = CallSummary(
        title = "A weekly report that writes itself", language = "en", recipe_id = "voice-note",
        tldr = "Build the weekly report from that week's call notes instead of from memory.",
        sections = listOf(CallSummary.Section(heading = "Note", body_markdown = "- The notes already hold decisions, tasks and quotes\n- One page every Friday: what moved, what is stuck, who is waiting")),
        tasks = listOf(), speakers = listOf(), diagram_mermaid = "", tags = listOf("idea"), save = CallSummary.SaveDecision(should_save = true, reason = "An idea worth keeping."))

    private val familyLines = listOf<Triple<String?, Int, String>>(Triple("1", 0, "Hi! Dinner on Saturday, right?"), Triple("2", 3, "Yes, at seven. Bring the salad."))
    private val family = CallSummary(
        title = "Dinner on Saturday", language = "en", recipe_id = "personal",
        tldr = "Dinner on Saturday at 19:00. Bring the salad.", sections = listOf(),
        tasks = listOf(CallSummary.TaskItem(text = "Bring the salad", owner = "Me", due = "Saturday")), speakers = listOf(), diagram_mermaid = "", tags = listOf("family"),
        save = CallSummary.SaveDecision(should_save = true, reason = "A plan to remember."))
}

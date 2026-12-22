#if DEBUG
import Foundation
import SwiftData

/// Debug builds only: opening `callfolio://demo` (or launching with --demo) adds a few made-up calls, so the app can be tried, changed and
/// photographed without a key, a model or a real conversation. Nobody in them exists.
@MainActor
enum DemoData {
    static func apply(context: ModelContext) {
        guard ((try? context.fetchCount(FetchDescriptor<Call>())) ?? 0) == 0 else { return }
        let day = Calendar.current.startOfDay(for: .now)
        func at(_ daysAgo: Int, _ h: Int, _ m: Int) -> Date {
            Calendar.current.date(byAdding: .minute, value: h * 60 + m - daysAgo * 1440, to: day) ?? .now
        }
        add(bakery, lines: bakeryLines, at: at(0, 9, 40), minutes: 24, source: "recorder", context)
        add(launch, lines: launchLines, at: at(0, 8, 15), minutes: 31, source: "record", context)
        add(idea, lines: ideaLines, at: at(1, 18, 5), minutes: 3, source: "record", context)
        add(family, lines: familyLines, at: at(1, 13, 20), minutes: 7, source: "recorder", context)
        try? context.save()
    }

    private static func add(_ s: CallSummary, lines: [(String?, Int, String)], at date: Date, minutes: Double,
                            source: String, _ context: ModelContext) {
        let call = Call(recordedAt: date, source: source, originalFilename: "Demo", audioFilename: nil, durationSec: minutes * 60)
        let segments = lines.enumerated().map { i, l in
            TranscriptSegment(id: i, speaker: l.0, startMs: l.1 * 1000,
                              endMs: (i + 1 < lines.count ? lines[i + 1].1 : l.1 + 6) * 1000, text: l.2)
        }
        call.transcript = Transcript(provider: "whisper", segments: segments, hasSpeakers: lines.first?.0 != nil, language: "en")
        call.summary = s
        call.title = s.title
        call.language = s.language
        call.recipeId = s.recipe_id
        if s.recipe_id == "personal" {
            call.status = .skipped
            call.skipReason = "Personal call: the summary stays in Callfolio."
        } else {
            call.status = .saved
            call.savedAt = date
            call.notePath = "Calls/\(NoteBuilder.baseName(for: call, title: s.title)).md"
        }
        context.insert(call)
    }

    // MARK: The calls

    private static let bakeryLines: [(String?, Int, String)] = [
        ("1", 0, "Thanks for making time, Dana. I'd love to understand how orders work at the bakery today."),
        ("2", 7, "Sure. It's a mess, honestly. Cafés text me, some call, two of them still send a photo of a paper list."),
        ("1", 18, "When did that last go wrong?"),
        ("2", 21, "Last Friday. I missed a text from Harbor Café and they opened with no croissants. I drove over 40 myself at seven in the morning."),
        ("1", 34, "What have you tried to fix it?"),
        ("2", 37, "I paid for an ordering app in the spring, 60 a month. Nobody used it. They don't want another login."),
        ("1", 49, "If I put something together by next week, who else should see it?"),
        ("2", 54, "Bring it Tuesday at ten. My brother Omer does the deliveries, he should be there too."),
        ("1", 62, "Perfect. I'll send you a short summary today."),
    ]
    private static let bakery = CallSummary(
        title: "How Dana's bakery takes orders", language: "en", recipe_id: "customer-interview",
        tldr: "Orders reach Dana by text, phone and photos of paper lists. A missed text last Friday left a café with no croissants. Next: a demo on Tuesday at 10:00, with her brother Omer.",
        sections: [
            .init(heading: "How they work today", body_markdown: "- Cafés order by **text, phone and photos** of a paper list (00:07)\n- Dana copies everything into one list by hand"),
            .init(heading: "The pain, in their words", body_markdown: "- \"I missed a text from Harbor Café and they opened with no croissants\" (00:21)\n- She drove **40 croissants** over herself at 7:00"),
            .init(heading: "What they have tried or paid for", body_markdown: "- An ordering app, **60 a month**, dropped: \"They don't want another login\" (00:37)"),
            .init(heading: "Commitments and next steps", body_markdown: "- Demo on **Tuesday at 10:00**. Omer, who does the deliveries, joins (00:54)"),
        ],
        tasks: [.init(text: "Send Dana a short summary", owner: "Me", due: "Today"),
                .init(text: "Prepare a demo with no login", owner: "Me", due: "Tuesday 10:00")],
        speakers: [.init(label: "1", name: "Me"), .init(label: "2", name: "Dana")],
        diagram_mermaid: "flowchart TD\n  A[\"Texts\"] --> D[\"Dana's list\"]\n  B[\"Calls\"] --> D\n  C[\"Photos of paper\"] --> D\n  D --> E[\"Friday bake\"]\n  A -. \"missed\" .-> F[\"No croissants\"]",
        tags: ["orders", "bakery"], save: .init(should_save: true, reason: "A real problem and a next step."))

    private static let launchLines: [(String?, Int, String)] = [
        ("1", 0, "Okay, the launch. Are we still good for the ninth?"),
        ("2", 5, "If the payment page is done by Thursday, yes."),
        ("3", 10, "It will be. I need the final texts from Noa by Wednesday."),
    ]
    private static let launch = CallSummary(
        title: "Launch moves to the ninth", language: "en", recipe_id: "meeting",
        tldr: "The launch is set for the 9th, as long as the payment page is done by Thursday. Noa owes the final texts by Wednesday.",
        sections: [.init(heading: "Decisions", body_markdown: "- Launch on **the 9th** (00:00)"),
                   .init(heading: "Open questions", body_markdown: "- Who answers support mail in the first week?")],
        tasks: [.init(text: "Final texts for the payment page", owner: "Noa", due: "Wednesday"), .init(text: "Finish the payment page", owner: "Ben", due: "Thursday")],
        speakers: [.init(label: "1", name: "Me"), .init(label: "2", name: "Lior"), .init(label: "3", name: "Ben")],
        diagram_mermaid: "", tags: ["launch"], save: .init(should_save: true, reason: "Decisions and owners."))

    private static let ideaLines: [(String?, Int, String)] = [(nil, 0, "Idea while walking. What if the weekly report wrote itself from the calls of that week?")]
    private static let idea = CallSummary(
        title: "A weekly report that writes itself", language: "en", recipe_id: "voice-note",
        tldr: "Build the weekly report from that week's call notes instead of from memory.",
        sections: [.init(heading: "Note", body_markdown: "- The notes already hold decisions, tasks and quotes\n- One page every Friday: what moved, what is stuck, who is waiting")],
        tasks: [], speakers: [], diagram_mermaid: "", tags: ["idea"], save: .init(should_save: true, reason: "An idea worth keeping."))

    private static let familyLines: [(String?, Int, String)] = [("1", 0, "Hi! Dinner on Saturday, right?"), ("2", 3, "Yes, at seven. Bring the salad.")]
    private static let family = CallSummary(
        title: "Dinner on Saturday", language: "en", recipe_id: "personal",
        tldr: "Dinner on Saturday at 19:00. Bring the salad.", sections: [],
        tasks: [.init(text: "Bring the salad", owner: "Me", due: "Saturday")], speakers: [], diagram_mermaid: "", tags: ["family"],
        save: .init(should_save: true, reason: "A plan to remember."))
}
#endif

/// Launched with --demo, for screenshots: no setup banner, no permission questions. Always off in release builds.
enum DemoMode {
    #if DEBUG
    static let on = CommandLine.arguments.contains("--demo")
    #else
    static let on = false
    #endif
}

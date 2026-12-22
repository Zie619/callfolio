import Foundation

/// Turns a transcript into a note, with whichever model the user picked: one request translates the
/// transcript (only when notes are in English and the call was not), one writes the whole note.
struct NoteWriter {
    let model: LanguageModel
    /// The provider's name, for progress and error messages.
    let service: String

    static func current() throws -> NoteWriter {
        let p = Provider.current
        return NoteWriter(model: try p.client(), service: p.name)
    }

    struct Input {
        var transcript: Transcript
        var recordedAt: Date
        var durationSec: Double
        var sourceLabel: String
        var recipes: [Recipe]
        var forcedRecipe: Recipe?
        var userName: String
        var vocabulary: [String]
        var effort: String
        /// The note is in English and the model reads the English transcript. False: it is in the call's own language.
        var inEnglish: Bool
    }

    func summarize(_ input: Input, onProgress: @MainActor @escaping (String) -> Void) async throws -> CallSummary {
        let service = service
        let texts = try await model.answer(system: Self.systemPrompt(input), user: Self.userMessage(input),
                                           effort: input.effort, schema: Self.schema(recipeIds: input.recipes.map(\.id))) { step in
            switch step {
            case .reading: onProgress("\(service) is reading the transcript")
            case .thinking: onProgress("\(service) is thinking")
            case .writing(let n): onProgress("\(service) is writing the note · \(n / 1000 + 1)k chars")
            }
        }
        for candidate in texts {
            if var summary = try? JSONDecoder().decode(CallSummary.self, from: Data(candidate.utf8)) {
                // Smaller models leave headings with nothing under them.
                summary.sections.removeAll { $0.body_markdown.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty }
                return summary
            }
        }
        throw APIError.badResponse(service)
    }

    private struct TranslationOut: Codable {
        struct Line: Codable { var id: Int; var english: String }
        var segments: [Line]
    }

    /// Translates transcript lines into English. Returns the English text by segment id.
    func translate(_ segments: [TranscriptSegment], userName: String, vocabulary: [String]) async throws -> [Int: String] {
        var lines: [String] = []
        if !vocabulary.isEmpty { lines.append("Terms that may come up: \(vocabulary.joined(separator: ", "))") }
        lines.append("")
        lines.append("<segments>")
        for seg in segments {
            let who = seg.speaker.map { " Speaker \($0):" } ?? ""
            lines.append("[\(seg.id)]\(who) \(seg.text.replacingOccurrences(of: "\n", with: " "))")
        }
        lines.append("</segments>")
        let texts = try await model.answer(system: Self.translationPrompt(userName), user: lines.joined(separator: "\n"),
                                           effort: "low", schema: Self.translationSchema) { _ in }
        for candidate in texts {
            if let out = try? JSONDecoder().decode(TranslationOut.self, from: Data(candidate.utf8)) {
                // Smaller models copy the "Speaker 1:" label into the text.
                return Dictionary(out.segments.map { ($0.id, $0.english.replacing(/^Speaker \w+:\s*/, with: "")) }, uniquingKeysWith: { first, _ in first })
            }
        }
        throw APIError.badResponse(service)
    }

    // MARK: - Prompts

    static func systemPrompt(_ input: Input) -> String {
        let name = input.userName.isEmpty ? "the user" : input.userName
        let recipeList = input.recipes.map { r in
            """
            - id: \(r.id)
              name: \(r.name)
              use for: \(r.purpose)
              sections: \(r.sections.joined(separator: " | "))
              diagram allowed: \(r.allowDiagram ? "yes" : "no")
              instructions: \(r.instructions)
            """
        }.joined(separator: "\n")

        let recipeRule: String
        if let forced = input.forcedRecipe {
            recipeRule = "The user chose the recipe \"\(forced.id)\" for this recording. Use it and put that id in `recipe_id`."
        } else {
            recipeRule = "Pick the recipe that fits the recording best and put its id in `recipe_id`. If none fits well, use \"meeting\" for conversations and \"voice-note\" for one person talking."
        }

        let language = input.inEnglish
            ? "Write the whole note in English: title, TL;DR, headings, bullets, tasks, speaker names, diagram labels and tags. When the call was in another language, the transcript you get is already translated into English. Quote people from this English transcript. Write people's names and places in English letters. `language` is always \"en\"."
            : "Write the whole note in the main language of the recording: title, TL;DR, headings (translate the recipe's section names), bullets, tasks and diagram labels. Keep words that were said in another language as they were said. Tags stay in English. `language` is the two-letter code of the language you wrote in, for example \"en\", \"he\" or \"es\"."

        return """
        You write notes from recorded conversations for \(name). \(name) recorded this (a phone call, a meeting, or a voice note) and reads the note later, often on a phone.

        # Language
        \(language)

        # Recipe
        \(recipeRule)
        Use the recipe's sections as `sections`, in that order. Leave a section out only when the recording has nothing for it. Follow the recipe's instructions.

        Recipes:
        \(recipeList)

        # How to write it
        - Use only what is in the transcript. Do not add facts. If something important is unclear, say briefly that it is unclear.
        - Be concrete: names, numbers, amounts, dates. Prefer short bullet points ("- ") to long paragraphs. Use bold rarely.
        - Quote people word for word when their exact words matter, with the timestamp, like (12:04).
        - The transcript comes from speech recognition. Fix obvious recognition errors quietly, especially names and the terms listed in the request.
        - `title`: 3 to 8 words on what the recording was about, with no date. Do not use the characters / \\ : * ? " < > | # [ ].
        - `tldr`: one to three sentences: what happened and what matters next.
        - `tasks`: concrete follow-ups that someone committed to or clearly has to do. `owner` is the person's name, or "" if unknown. `due` is the deadline as said (for example "Sunday" or "2026-12-15"), or "". Use an empty list when there are none.
        - `speakers`: map every speaker label in the transcript ("1", "2", ...) to a name. Use names said in the recording. \(name) is usually one of the speakers; work out which one from the context. If you cannot tell who someone is, use a role such as "Customer" or "Speaker 2". Use an empty list when the transcript has no speaker labels.
        - `diagram_mermaid`: Mermaid source without a code fence, only when the recipe allows diagrams and a diagram makes the note clearer (a process, a flow, an org chart, a timeline). Use `flowchart TD` or `timeline`, and put every node label in double quotes, like A["Excel export"]. Otherwise "".
        - `tags`: 2 to 6 lowercase topic tags, with words joined by "-" and no "#". The recipe's own tags are added automatically, so do not repeat them.
        - `save`: set `should_save` to false in two cases only. (1) Nothing in the recording is worth keeping: silence, a pocket or test recording, a wrong number, or a few seconds of small talk with no information; when in doubt, save. (2) The recording holds data that should not sit among ordinary notes: bank, card or ID numbers, or passwords and keys; then `reason` starts with "Sensitive data:" and names the kind without repeating it. `reason` is one short sentence.
        """
    }

    static func userMessage(_ input: Input) -> String {
        let f = DateFormatter()
        f.locale = Locale(identifier: "en_US_POSIX")
        f.dateFormat = "yyyy-MM-dd HH:mm (EEEE)"
        var lines = [
            "Recorded: \(f.string(from: input.recordedAt))",
            "Length: \(formatClock(input.durationSec))",
            "Source: \(input.sourceLabel)",
        ]
        if !input.vocabulary.isEmpty {
            lines.append("Terms that may come up: \(input.vocabulary.joined(separator: ", "))")
        }
        if input.inEnglish && input.transcript.spokenLanguage != "en" {
            lines.append("The transcript is an English translation of the call.")
        }
        if !input.transcript.hasSpeakers {
            lines.append("This transcript has no speaker labels.")
        }
        lines.append("")
        lines.append("<transcript>")
        lines.append(input.transcript.promptText(english: input.inEnglish))
        lines.append("</transcript>")
        return lines.joined(separator: "\n")
    }

    static func translationPrompt(_ name: String) -> String {
        """
        You translate transcripts of recorded conversations into English, for \(name.isEmpty ? "the user" : name)'s notes. The transcript comes from speech recognition, and English words may be mixed in.

        Each input line is one segment: `[id] Speaker N: words`. Translate every segment into clear, natural English:
        - Keep the meaning, tone and level of detail. Do not summarize, shorten, explain or add anything. Translate questions as questions and hesitations as they are.
        - Keep English words, product names, company names, numbers, amounts and currencies as they were said (₪8,000 stays ₪8,000).
        - Write names of people, companies and places in English letters (דנה → Dana, Юлия → Yulia).
        - Speech recognition makes mistakes. When the context makes the intended word clear, translate what was meant, especially for the terms listed. When a part cannot be understood, write [unclear].
        - A segment that is already in English stays as it is.

        Return one item per input segment, with the same `id`, in the same order. Never merge, split or skip segments. Do not include the speaker label in `english`.
        """
    }

    static var translationSchema: [String: Any] {
        [
            "type": "object", "additionalProperties": false, "required": ["segments"],
            "properties": [
                "segments": [
                    "type": "array",
                    "items": [
                        "type": "object", "additionalProperties": false, "required": ["english", "id"],
                        "properties": ["id": ["type": "integer"], "english": ["type": "string"]],
                    ],
                ],
            ],
        ]
    }

    static func schema(recipeIds: [String]) -> [String: Any] {
        func obj(_ props: [String: Any]) -> [String: Any] {
            ["type": "object", "additionalProperties": false, "required": Array(props.keys).sorted(), "properties": props]
        }
        let str: [String: Any] = ["type": "string"]
        return obj([
            "title": str,
            "language": str,
            "recipe_id": ["type": "string", "enum": recipeIds],
            "tldr": str,
            "sections": ["type": "array", "items": obj(["heading": str, "body_markdown": str])],
            "tasks": ["type": "array", "items": obj(["text": str, "owner": str, "due": str])],
            "speakers": ["type": "array", "items": obj(["label": str, "name": str])],
            "diagram_mermaid": str,
            "tags": ["type": "array", "items": str],
            "save": obj(["should_save": ["type": "boolean"], "reason": str]),
        ])
    }
}

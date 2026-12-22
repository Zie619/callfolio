import Foundation

/// Turns the summary and the transcript into a Markdown note.
enum NoteBuilder {
    static func baseName(for call: Call, title: String) -> String {
        let f = DateFormatter()
        f.locale = Locale(identifier: "en_US_POSIX")
        f.dateFormat = "yyyy-MM-dd HHmm"
        let bad = CharacterSet(charactersIn: "/\\:*?\"<>|#^[]\n\r\t")
        var clean = title.components(separatedBy: bad).joined(separator: " ")
        while clean.contains("  ") { clean = clean.replacingOccurrences(of: "  ", with: " ") }
        clean = clean.trimmingCharacters(in: .whitespacesAndNewlines.union(CharacterSet(charactersIn: ".")))
        if clean.count > 80 { clean = String(clean.prefix(80)).trimmingCharacters(in: .whitespaces) }
        return clean.isEmpty ? f.string(from: call.recordedAt) : "\(f.string(from: call.recordedAt)) \(clean)"
    }

    static func markdown(call: Call, summary s: CallSummary, transcript: Transcript, recipe: Recipe?, style: NoteStyle) -> String {
        let day = DateFormatter()
        day.locale = Locale(identifier: "en_US_POSIX")
        day.dateFormat = "yyyy-MM-dd"
        let hm = DateFormatter()
        hm.locale = Locale(identifier: "en_US_POSIX")
        hm.dateFormat = "HH:mm"

        let speakerNames = s.speakers.map(\.name).filter { !$0.isEmpty }
        let tags = unique((recipe?.tags ?? []) + s.tags).map(tagSafe).filter { !$0.isEmpty }
        let oneLine = s.tldr.split(whereSeparator: \.isNewline).map { $0.trimmingCharacters(in: .whitespaces) }
            .filter { !$0.isEmpty }.joined(separator: " ")
        let lang = String(s.language.lowercased().filter { $0.isLetter || $0 == "-" }.prefix(8))
        let spoken = transcript.spokenLanguage
        let translated = spoken != "en" && s.language.hasPrefix("en") && transcript.isTranslated

        var out: [String] = []
        let how = "Summary by \(Provider.current.name), full transcript at the end\(translated ? ", translated to English (the original stays in Callfolio)" : "")."
        if style != .obsidian {
            out.append("# \(s.title)")
            out.append("")
            out.append("*\(day.string(from: call.recordedAt)) \(hm.string(from: call.recordedAt)) · \(formatMinutes(call.durationSec)) · \(recipe?.name ?? s.recipe_id)*")
            out.append("")
            out.append(s.tldr)
            out.append("")
            out.append(contentsOf: body(s, style: style))
            out.append("## \(s.isHebrew ? "תמליל מלא" : "Full transcript")")
            out.append("")
            for line in transcriptLines(transcript, s) { out.append(line); out.append("") }
            out.append("---")
            out.append("")
            out.append("*\(how)*")
            out.append("")
            return stripDirectionMarks(out.joined(separator: "\n"))
        }
        out.append("---")
        out.append("summary: \(yaml(oneLine.isEmpty ? s.title : oneLine))")
        out.append("url: \(yaml("callfolio://call/\(call.id.uuidString)"))")
        out.append("captured: \(day.string(from: call.importedAt))")
        out.append("captured_by: callfolio")
        out.append("lang: \(lang)")
        out.append("spoken_lang: \(spoken)")
        out.append("date: \(day.string(from: call.recordedAt))")
        out.append("time: \(yaml(hm.string(from: call.recordedAt)))")
        out.append("duration: \(yaml(formatClock(call.durationSec)))")
        out.append("aliases: [\(yaml(s.title))]")
        out.append("callfolio_recipe: \(s.recipe_id)")
        if !speakerNames.isEmpty { out.append("speakers: [\(speakerNames.map(yaml).joined(separator: ", "))]") }
        out.append("tags: [\(tags.joined(separator: ", "))]")
        out.append("transcribed_by: \(transcript.provider)")
        out.append("callfolio_id: \(call.id.uuidString)")
        out.append(contentsOf: Prefs.extraFrontmatter)
        out.append("---")
        out.append("")
        out.append("# \(s.title)")
        out.append("")
        out.append("> [!info] Callfolio call note")
        out.append("> \(call.source == "recorder" ? "Phone call, from the call recorder" : "Recorded") \(day.string(from: call.recordedAt)) \(hm.string(from: call.recordedAt)) · \(formatClock(call.durationSec)) · recipe: \(recipe?.name ?? s.recipe_id). \(how) The audio stays in the Callfolio app and is deleted after \(Prefs.keepAudioDays) days.")
        out.append("")
        out.append("> [!summary] TL;DR")
        out.append(contentsOf: s.tldr.split(separator: "\n", omittingEmptySubsequences: false).map { "> \($0)" })
        out.append("")

        out.append(contentsOf: body(s, style: style))
        out.append("> [!quote]- \(s.isHebrew ? "תמליל מלא" : "Full transcript")")
        for line in transcriptLines(transcript, s) {
            out.append("> \(line)")
            out.append(">")
        }
        if out.last == ">" { out.removeLast() }
        out.append("")
        return stripDirectionMarks(out.joined(separator: "\n"))
    }

    /// Sections, tasks and diagram: the same in every style, apart from what a document cannot show.
    private static func body(_ s: CallSummary, style: NoteStyle) -> [String] {
        var out: [String] = []
        for section in s.sections where !section.body_markdown.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
            out.append("## \(section.heading)")
            out.append("")
            out.append(section.body_markdown.trimmingCharacters(in: .whitespacesAndNewlines))
            out.append("")
        }

        if !s.tasks.isEmpty {
            out.append("## \(s.isHebrew ? "משימות" : "Tasks")")
            out.append("")
            for t in s.tasks {
                var line = style == .document ? "- \(t.text)" : "- [ ] \(t.text)"
                if !t.owner.isEmpty { line += " — \(t.owner)" }
                if style == .obsidian, t.due.range(of: #"^\d{4}-\d{2}-\d{2}$"#, options: .regularExpression) != nil {
                    line += " 📅 \(t.due)"
                } else if !t.due.isEmpty {
                    line += " (\(t.due))"
                }
                out.append(line)
            }
            out.append("")
        }

        let diagram = s.diagram_mermaid.trimmingCharacters(in: .whitespacesAndNewlines)
        if !diagram.isEmpty && style != .document {
            out.append("## \(s.isHebrew ? "תרשים" : "Diagram")")
            out.append("")
            out.append("```mermaid")
            out.append(stripFence(diagram))
            out.append("```")
            out.append("")
        }
        return out
    }

    private static func transcriptLines(_ transcript: Transcript, _ s: CallSummary) -> [String] {
        let hasTimes = transcript.segments.contains { $0.endMs > 0 }
        return transcript.segments.map { seg in
            var prefix = ""
            if hasTimes { prefix += "`\(Transcript.clock(seg.startMs))` " }
            if let label = seg.speaker { prefix += "**\(s.name(for: label) ?? "Speaker \(label)"):** " }
            return prefix + seg.englishOrOriginal.replacingOccurrences(of: "\n", with: " ")
        }
    }

    /// U+200E/F, U+202A–E and U+2066–9: invisible, and they confuse search and scripts.
    private static func stripDirectionMarks(_ s: String) -> String {
        String(String.UnicodeScalarView(s.unicodeScalars.filter { u in
            !(u.value == 0x200E || u.value == 0x200F || (0x202A...0x202E).contains(u.value) || (0x2066...0x2069).contains(u.value))
        }))
    }

    private static func yaml(_ s: String) -> String {
        "\"" + s.replacingOccurrences(of: "\\", with: "\\\\").replacingOccurrences(of: "\"", with: "\\\"").replacingOccurrences(of: "\n", with: " ") + "\""
    }

    private static func tagSafe(_ t: String) -> String {
        t.lowercased()
            .replacingOccurrences(of: "#", with: "")
            .components(separatedBy: .whitespaces).filter { !$0.isEmpty }.joined(separator: "-")
            .filter { $0.isLetter || $0.isNumber || "-_/".contains($0) }
    }

    private static func unique(_ a: [String]) -> [String] {
        var seen = Set<String>()
        return a.filter { seen.insert($0.lowercased()).inserted }
    }

    private static func stripFence(_ s: String) -> String {
        var lines = s.components(separatedBy: "\n")
        if lines.first?.hasPrefix("```") == true { lines.removeFirst() }
        if lines.last?.hasPrefix("```") == true { lines.removeLast() }
        return lines.joined(separator: "\n")
    }
}

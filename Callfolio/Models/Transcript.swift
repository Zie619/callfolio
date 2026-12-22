import Foundation
import NaturalLanguage

struct TranscriptSegment: Codable, Hashable, Identifiable {
    var id: Int
    /// Raw speaker label from the transcription service ("1", "2"…); nil when the service has no speaker labels.
    var speaker: String?
    var startMs: Int
    var endMs: Int
    /// What the speech recognition heard, in the language that was spoken.
    var text: String
    /// English translation; nil until translated, or when notes are in the language of the call. English lines are copied as they are.
    var english: String? = nil

    var englishOrOriginal: String { english ?? text }
}

struct Transcript: Codable {
    var provider: String
    var segments: [TranscriptSegment]
    var hasSpeakers: Bool
    /// Two-letter code of the main language; set once, right after transcription.
    var language: String? = nil

    var speakerLabels: [String] {
        var seen: [String] = []
        for s in segments { if let sp = s.speaker, !seen.contains(sp) { seen.append(sp) } }
        return seen
    }

    var plainText: String { segments.map(\.text).joined(separator: " ") }

    /// Every line has its English version.
    var isTranslated: Bool { segments.allSatisfy { $0.english != nil } }

    var spokenLanguage: String { language ?? "en" }

    /// The main language of the text, worked out on the phone.
    mutating func detectLanguage() {
        guard language == nil else { return }
        let r = NLLanguageRecognizer()
        r.processString(String(plainText.prefix(20_000)))
        language = r.dominantLanguage.map { String($0.rawValue.prefix(2)) }
    }

    /// Lines to translate into English. In a call in a non-Latin script, a line in Latin letters is
    /// already English; in a Spanish or French call the letters say nothing, so every line goes.
    func lineNeedsTranslation(_ text: String) -> Bool {
        if Transcript.isNonLatin(text) { return true }
        return spokenLanguage != "en" && !segments.contains { Transcript.isNonLatin($0.text) }
    }

    /// True when the text has letters outside the Latin script (Hebrew, Arabic, Cyrillic…).
    static func isNonLatin(_ text: String) -> Bool {
        text.unicodeScalars.contains { $0.properties.isAlphabetic && $0.value > 0x024F && !(0x1E00...0x1EFF).contains($0.value) }
    }

    /// Splits lines into groups of at most `maxChars` characters, for one translation request each.
    static func chunks(_ segments: [TranscriptSegment], maxChars: Int) -> [[TranscriptSegment]] {
        var out: [[TranscriptSegment]] = []
        var current: [TranscriptSegment] = []
        var size = 0
        for seg in segments {
            if !current.isEmpty && size + seg.text.count > maxChars {
                out.append(current)
                current = []
                size = 0
            }
            current.append(seg)
            size += seg.text.count
        }
        if !current.isEmpty { out.append(current) }
        return out
    }

    /// Transcript as the model sees it: one line per turn, with time and speaker.
    func promptText(english: Bool = false) -> String {
        segments.map { seg in
            let t = "[\(Transcript.clock(seg.startMs))]"
            let words = english ? seg.englishOrOriginal : seg.text
            if let sp = seg.speaker { return "\(t) Speaker \(sp): \(words)" }
            return "\(t) \(words)"
        }.joined(separator: "\n")
    }

    static func clock(_ ms: Int) -> String {
        let s = ms / 1000
        if s >= 3600 { return String(format: "%d:%02d:%02d", s / 3600, (s % 3600) / 60, s % 60) }
        return String(format: "%02d:%02d", s / 60, s % 60)
    }
}

/// What the model returns for one call (matches the JSON schema in NoteWriter).
struct CallSummary: Codable {
    struct Section: Codable, Hashable { var heading: String; var body_markdown: String }
    struct TaskItem: Codable, Hashable { var text: String; var owner: String; var due: String }
    struct Speaker: Codable, Hashable { var label: String; var name: String }
    struct SaveDecision: Codable, Hashable { var should_save: Bool; var reason: String }

    var title: String
    var language: String
    var recipe_id: String
    var tldr: String
    var sections: [Section]
    var tasks: [TaskItem]
    var speakers: [Speaker]
    var diagram_mermaid: String
    var tags: [String]
    var save: SaveDecision

    var isHebrew: Bool { language.hasPrefix("he") }
    var isRTL: Bool { ["he", "ar", "fa", "ur"].contains(String(language.prefix(2))) || TextDirection.isRTL(title) }

    func name(for label: String?) -> String? {
        guard let label else { return nil }
        return speakers.first(where: { $0.label == label })?.name
    }
}

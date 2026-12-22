import XCTest
@testable import Callfolio

/// Writes a real note with a real model on this computer. Skipped unless you name the server, for example Ollama:
///   TEST_RUNNER_CALLFOLIO_SERVER=http://localhost:11434/v1 TEST_RUNNER_CALLFOLIO_SERVER_MODEL=qwen3:4b xcodebuild … test -only-testing:CallfolioTests/LiveModelTests
@MainActor
final class LiveModelTests: XCTestCase {
    func testWriteANote() async throws {
        let env = ProcessInfo.processInfo.environment
        guard let server = env["CALLFOLIO_SERVER"] else { throw XCTSkip("CALLFOLIO_SERVER is not set") }
        let d = UserDefaults.standard
        d.set(server, forKey: Provider.local.addressPrefKey)
        defer { d.removeObject(forKey: Provider.local.addressPrefKey); d.removeObject(forKey: Provider.local.modelPrefKey) }
        let models = try await Provider.local.availableModels()
        print("LIVE models: \(models)")
        d.set(env["CALLFOLIO_SERVER_MODEL"] ?? models.first, forKey: Provider.local.modelPrefKey)

        let lines = [("1", "Thanks for making time, Dana. How do orders work at the bakery today?"),
                     ("2", "It's a mess, honestly. Cafés text me, some call, two of them still send a photo of a paper list."),
                     ("1", "When did that last go wrong?"),
                     ("2", "Last Friday. I missed a text from Harbor Café and they opened with no croissants. I drove over 40 myself at seven in the morning."),
                     ("1", "What have you tried to fix it?"),
                     ("2", "I paid 60 a month for an ordering app. Nobody used it. They don't want another login."),
                     ("1", "I'll put something together. Can I show you on Tuesday at ten?"),
                     ("2", "Yes. My brother Omer does the deliveries, he should be there too.")]
        let t = Transcript(provider: "whisper", segments: lines.enumerated().map { .init(id: $0, speaker: $1.0, startMs: $0 * 8000, endMs: $0 * 8000 + 7000, text: $1.1) },
                           hasSpeakers: true, language: "en")
        let writer = NoteWriter(model: try Provider.local.client(), service: "Local")
        let began = Date()
        let s = try await writer.summarize(.init(transcript: t, recordedAt: .now, durationSec: 64, sourceLabel: "phone", recipes: Recipe.builtIn, forcedRecipe: nil,
                                                 userName: "Sam", vocabulary: [], effort: "high", inEnglish: false)) { _ in }
        print("LIVE note in \(Int(Date().timeIntervalSince(began))) s: \(s.title) · recipe \(s.recipe_id) · save \(s.save.should_save)\nLIVE \(s.tldr)")
        for x in s.sections { print("LIVE ## \(x.heading)\nLIVE \(x.body_markdown.replacingOccurrences(of: "\n", with: "\nLIVE "))") }
        for x in s.tasks { print("LIVE [ ] \(x.text) (\(x.owner), \(x.due))") }
        XCTAssertFalse(s.title.isEmpty)

        let hebrew = [TranscriptSegment(id: 0, speaker: "1", startMs: 0, endMs: 1, text: "שלום דנה, מתי נפגשים?"), .init(id: 1, speaker: "2", startMs: 1, endMs: 2, text: "ביום שלישי בעשר בבוקר.")]
        let english = try await writer.translate(hebrew, userName: "Sam", vocabulary: [])
        print("LIVE translation: \(english)")
        XCTAssertEqual(Set(english.keys), [0, 1])
    }
}

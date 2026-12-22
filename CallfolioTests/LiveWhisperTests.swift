import XCTest
@testable import Callfolio

/// Downloads a real speech model and transcribes real files. Skipped unless you name the files:
///   TEST_RUNNER_CALLFOLIO_AUDIO=/path/a.m4a,/path/b.m4a TEST_RUNNER_CALLFOLIO_MODEL=small xcodebuild … test -only-testing:CallfolioTests/LiveWhisperTests
@MainActor
final class LiveWhisperTests: XCTestCase {
    func testTranscribe() async throws {
        let env = ProcessInfo.processInfo.environment
        guard let files = env["CALLFOLIO_AUDIO"] else { throw XCTSkip("CALLFOLIO_AUDIO is not set") }
        let model = try XCTUnwrap(WhisperModel(rawValue: env["CALLFOLIO_MODEL"] ?? "small"))
        if !model.isDownloaded {
            let began = Date()
            WhisperStore.shared.download(model)
            while WhisperStore.shared.downloading != nil { try await Task.sleep(for: .milliseconds(300)) }
            print("LIVE download \(model.rawValue): \(Int(Date().timeIntervalSince(began))) s, error: \(WhisperStore.shared.error ?? "none")")
        }
        XCTAssertTrue(model.isDownloaded)
        for path in files.split(separator: ",").map(String.init) {
            let url = URL(fileURLWithPath: path)
            let seconds = await AudioStore.duration(of: url), began = Date()
            let t = try await WhisperTranscriber.shared.transcribe(url, model: model, language: env["CALLFOLIO_LANGUAGE"], durationSec: seconds) { _ in }
            print("LIVE \(url.lastPathComponent): \(Int(seconds)) s of audio in \(Int(Date().timeIntervalSince(began))) s, language \(t.language ?? "?"), speakers \(t.speakerLabels.count)")
            for s in t.segments { print("LIVE   [\(Transcript.clock(s.startMs))] \(s.speaker ?? "-"): \(s.text)") }
            XCTAssertFalse(t.segments.isEmpty)
        }
    }
}

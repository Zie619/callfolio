import XCTest
@testable import Callfolio

@MainActor
final class RecordingDetectorTests: XCTestCase {
    private let t0 = Date(timeIntervalSince1970: 1_766_300_000)

    private func file(_ name: String, size: Int, at start: Date? = nil) -> RecorderFile {
        RecorderFile(key: name, nameBytes: Data(name.utf8), title: name, size: size,
                     durationSec: Double(size) / 2000, recordedAt: start)
    }

    func testFirstListOnlySetsTheBaseline() {
        var d = RecordingDetector()
        XCTAssertNil(d.update([file("a", size: 10_000)], at: t0))
        XCTAssertNil(d.live)
    }

    func testAGrowingFileIsARecordingUntilItStopsGrowing() {
        var d = RecordingDetector()
        d.quiet = 8
        let start = t0.addingTimeInterval(-5)
        _ = d.update([file("old", size: 50_000), file("rec", size: 10_000, at: start)], at: t0)

        // Grew: recording, timed from the name.
        let e = d.update([file("old", size: 50_000), file("rec", size: 18_000, at: start)], at: t0.addingTimeInterval(4))
        guard case .started(let live) = e else { return XCTFail("expected started, got \(String(describing: e))") }
        XCTAssertEqual(live.key, "rec")
        XCTAssertEqual(live.startedAt, start)

        // Still growing: no new event.
        XCTAssertNil(d.update([file("old", size: 50_000), file("rec", size: 26_000, at: start)], at: t0.addingTimeInterval(8)))
        // Still for less than `quiet` (the recorder may write in blocks): still recording.
        XCTAssertNil(d.update([file("old", size: 50_000), file("rec", size: 26_000, at: start)], at: t0.addingTimeInterval(12)))
        XCTAssertEqual(d.live?.key, "rec")
        // Still for longer: finished.
        let end = d.update([file("old", size: 50_000), file("rec", size: 26_000, at: start)], at: t0.addingTimeInterval(17))
        guard case .ended(let done) = end else { return XCTFail("expected ended, got \(String(describing: end))") }
        XCTAssertEqual(done.key, "rec")
        XCTAssertNil(d.live)
    }

    func testANewFileCountsAsARecordingThatStarted() {
        var d = RecordingDetector()
        _ = d.update([file("old", size: 50_000)], at: t0)
        let e = d.update([file("old", size: 50_000), file("new", size: 4_000, at: t0.addingTimeInterval(1))],
                         at: t0.addingTimeInterval(4))
        guard case .started(let live) = e else { return XCTFail("expected started") }
        XCTAssertEqual(live.key, "new")
    }

    func testStartTimeFallsBackToTheLengthWhenTheClockIsWrong() {
        let now = t0
        // Named a day earlier, but only 60 s long: the recorder's clock was off.
        let f = file("x", size: 120_000, at: now.addingTimeInterval(-86_400))
        XCTAssertEqual(RecordingDetector.startTime(f, now: now), now.addingTimeInterval(-60))
        // No date in the name.
        let g = file("y", size: 20_000)
        XCTAssertEqual(RecordingDetector.startTime(g, now: now), now.addingTimeInterval(-10))
    }

    func testAFileThatDisappearsEndsTheRecording() {
        var d = RecordingDetector()
        _ = d.update([file("rec", size: 1_000)], at: t0)
        _ = d.update([file("rec", size: 5_000)], at: t0.addingTimeInterval(4))
        XCTAssertNotNil(d.live)
        let e = d.update([], at: t0.addingTimeInterval(8))
        guard case .ended = e else { return XCTFail("expected ended") }
    }

    func testResetForgetsTheBaseline() {
        var d = RecordingDetector()
        _ = d.update([file("rec", size: 1_000)], at: t0)
        d.reset()
        XCTAssertNil(d.update([file("rec", size: 5_000)], at: t0.addingTimeInterval(4)), "first list after a reset")
    }

    /// The quick recording check keeps list traffic out of the Bluetooth log, but not other frames.
    func testQuietListStaysOutOfTheLog() async throws {
        let fake = FakeRecorder.make(family: .sz2, recordings: [(Date(), Data(repeating: 0, count: 4_000))])
        var lines: [String] = []
        let c = RecorderClient(family: .sz2, bytesPerSec: 2000, transport: fake) { lines.append($0) }
        let files = try await c.list(quiet: true)
        XCTAssertEqual(files.count, 1)
        XCTAssertTrue(lines.isEmpty, "unexpected log lines: \(lines)")
        _ = try await c.list()
        XCTAssertFalse(lines.isEmpty)
    }

    /// Live Activity text for each recorder state.
    func testLockScreenStates() {
        let s = RecorderActivityAttributes.ContentState(mode: .recording, since: t0, battery: 80, detail: nil)
        let data = try? JSONEncoder().encode(s)
        XCTAssertNotNil(data)
        XCTAssertEqual(try? JSONDecoder().decode(RecorderActivityAttributes.ContentState.self, from: data!), s)
        XCTAssertLessThan(data!.count, 4_096, "ActivityKit content must stay under 4 KB")
    }
}

import CoreBluetooth

@MainActor
final class RecorderOfflineTests: XCTestCase {
    /// The S100525 closes the connection itself when it starts recording; a timeout means out of range or asleep.
    func testOnlyTheRecordersOwnDisconnectMeansRecording() {
        XCTAssertTrue(RecorderSync.isRecordingDisconnect(CBError(.peripheralDisconnected)))
        XCTAssertFalse(RecorderSync.isRecordingDisconnect(CBError(.connectionTimeout)))
        XCTAssertFalse(RecorderSync.isRecordingDisconnect(nil))
        XCTAssertFalse(RecorderSync.isRecordingDisconnect(RecorderError.disconnected))
    }
}

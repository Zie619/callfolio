import XCTest
@testable import Callfolio

@MainActor
final class StressTests: XCTestCase {
    /// The same client does clock, info and list, many times, for each family: the list must never come back empty.
    func testListAfterInfoNeverEmpty() async throws {
        let url = try XCTUnwrap(Bundle(for: Self.self).url(forResource: "call1", withExtension: "opus40"))
        let opus = try Data(contentsOf: url)
        let amr = try Data(contentsOf: try XCTUnwrap(Bundle(for: Self.self).url(forResource: "call1", withExtension: "amr")))
        for round in 0..<8 {
            for family in [RecorderFamily.sz, .sz2, .esp32] {
                let fake = FakeRecorder.make(family: family, recordings: [(Date(), family == .esp32 ? amr : opus)])
                var lines: [String] = []
                let c = RecorderClient(family: family, bytesPerSec: 2000, transport: fake) { lines.append($0) }
                c.stallTimeout = 0.3
                await c.setClock()
                _ = await c.readInfo()
                let files = try await c.list()
                if files.isEmpty {
                    XCTFail("round \(round) \(family): empty list\n" + lines.joined(separator: "\n"))
                    return
                }
            }
        }
    }
}

import XCTest
@testable import Callfolio

@MainActor
final class RecorderTests: XCTestCase {
    private func fixture(_ name: String, _ ext: String) throws -> Data {
        let url = try XCTUnwrap(Bundle(for: Self.self).url(forResource: name, withExtension: ext), "missing fixture \(name).\(ext)")
        return try Data(contentsOf: url)
    }

    private func tmp(_ name: String) -> URL {
        let u = FileManager.default.temporaryDirectory.appendingPathComponent("callfolio-tests-\(UUID().uuidString)-\(name)")
        return u
    }

    private let utc = TimeZone(identifier: "UTC")!

    // MARK: Names and frames

    func testNamePrefixesPickTheFamily() {
        XCTAssertEqual(RecorderNames.match("S100525_A1B2")?.family, .sz2)
        XCTAssertEqual(RecorderNames.match("S100524")?.family, .sz)
        XCTAssertEqual(RecorderNames.match("SmartLink BLE")?.family, .sz)   // spaces become "_"
        XCTAssertEqual(RecorderNames.match("X100524-77")?.family, .ats)
        XCTAssertEqual(RecorderNames.match("VC_123")?.family, .ats)
        XCTAssertEqual(RecorderNames.match("Voice Recorder")?.bytesPerSec, 32_000)
        XCTAssertEqual(RecorderNames.match("FOCASE-9")?.family, .esp32)
        XCTAssertNil(RecorderNames.match("AirPods"))
        XCTAssertNil(RecorderNames.match(nil))
    }

    func testAA55RequestBytes() {
        XCTAssertEqual([UInt8](AA55.list), [0x55, 0xAA, 0x01, 0x05])
        XCTAssertEqual([UInt8](AA55.cancel), [0x55, 0xAA, 0x01, 0x08])
        XCTAssertEqual([UInt8](AA55.battery), [0x55, 0xAA, 0x01, 0x0E])
        XCTAssertEqual([UInt8](AA55.firmware), [0x55, 0xAA, 0x01, 0x12])
        XCTAssertEqual([UInt8](AA55.storage), [0x55, 0xAA, 0x01, 0x0B])
        let name = Data("20261210153045".utf8)
        XCTAssertEqual([UInt8](AA55.download(name: name, offset: 0x0102_0304)),
                       [0x55, 0xAA, 0x13, 0x07] + Array("20261210153045".utf8) + [0x01, 0x02, 0x03, 0x04])
        XCTAssertEqual([UInt8](AA55.delete(name: name)), [0x55, 0xAA, 0x0F, 0x0A] + Array("20261210153045".utf8))
        let date = Date(timeIntervalSince1970: 1_796_916_645) // 2026-12-10 15:30:45 UTC
        XCTAssertEqual([UInt8](AA55.setTime(date, timeZone: utc)), [0x55, 0xAA, 0x0F, 0x02] + Array("20261210153045".utf8))
    }

    func testAA55ListEntryAndInfoReplies() throws {
        let entry = Data([0xAA, 0x55, 0x13, 0x05] + Array("20261210153045".utf8) + [0x00, 0x01, 0xB8, 0x00])
        let r = try XCTUnwrap(AA55.parse(entry))
        let f = try XCTUnwrap(AA55.listEntry(r, family: .sz2, bytesPerSec: 2000))
        XCTAssertEqual(f.size, 112_640)
        XCTAssertEqual(f.durationSec, 57)          // ceil(112640 / 2000)
        XCTAssertEqual(f.nameBytes, Data("20261210153045".utf8))
        XCTAssertEqual(f.title, "20261210153045")
        XCTAssertNotNil(f.recordedAt)

        XCTAssertTrue(AA55.isListEnd(AA55.parse(Data([0xAA, 0x55, 0x01, 0x06]))!))
        XCTAssertTrue(AA55.isListEnd(AA55.parse(Data([0xAA, 0x55, 0x01, 0xFE]))!))
        XCTAssertNil(AA55.parse(Data([0x55, 0xAA, 0x01, 0x06])))

        XCTAssertEqual(AA55.firmware(AA55.parse(Data([0xAA, 0x55, 0x06, 0x12] + Array("1.0.3".utf8) + [0, 0]))!), "1.0.3")
        XCTAssertEqual(AA55.megabytes(AA55.parse(Data([0xAA, 0x55, 0x03, 0x0C, 0x6C, 0x98]))!), 27_800)
        XCTAssertEqual(AA55.megabytes(AA55.parse(Data([0xAA, 0x55, 0x04, 0x0D, 0x01, 0x00, 0x00]))!), 65_536)
    }

    func testPackedRepliesAreSplit() {
        let e1: [UInt8] = [0xAA, 0x55, 0x13, 0x05] + Array("20261210153045".utf8) + [0, 0, 1, 0]
        let e2: [UInt8] = [0xAA, 0x55, 0x13, 0x05] + Array("20261210160000".utf8) + [0, 0, 2, 0]
        let end: [UInt8] = [0xAA, 0x55, 0x01, 0x06]
        XCTAssertEqual(AA55.split(Data(e1 + e2 + end)), [Data(e1), Data(e2), Data(end)])
        // A frame with 2 trailing bytes (firmware) stays whole; so does one followed by its own trailer.
        let fw: [UInt8] = [0xAA, 0x55, 0x06, 0x12] + Array("1.0.3".utf8) + [0, 0]
        XCTAssertEqual(AA55.split(Data(fw)), [Data(fw)])
        XCTAssertEqual(AA55.split(Data(fw + end)), [Data(fw), Data(end)])
        XCTAssertEqual(AA55.split(Data(e1)), [Data(e1)])
    }

    func testESP32Frames() throws {
        XCTAssertEqual([UInt8](ESP32.login(password: "123456")),
                       [0x6A, 0xA6, 0xFC, 0x01, 0x01, 0xF4, 0x00, 0x05, 0x31, 0x32, 0x33, 0x34, 0x35, 0x36])
        XCTAssertEqual([UInt8](ESP32.login(password: "12")).suffix(6), [0x31, 0x32, 0, 0, 0, 0])
        let file = RecorderFile(key: "25010112300000060", nameBytes: Data("250101123000".utf8), title: "250101123000",
                                size: nil, durationSec: 60, recordedAt: nil, esp32Duration: "00060")
        XCTAssertEqual([UInt8](ESP32.delete(file: file)), [0x6A, 0xA6, 0xFC, 0x04] + Array("/25010112300000060".utf8))
        let date = Date(timeIntervalSince1970: 1_796_916_645)
        XCTAssertEqual([UInt8](ESP32.setTime(date, timeZone: utc)), [0x6A, 0xA6, 0xFC, 0x07] + Array("202612101530".utf8))

        let fw = Array("E1.2".utf8)
        let reply: [UInt8] = [0x6A, 0xA6, 0xFC, 0x01, 0x01, 0x00, 0x50, 0x6C, 0x98, 0x78, 0x00, UInt8(fw.count)] + fw + [0x00, 0x00, 0x02, 0x00, 0x01]
        let login = try XCTUnwrap(ESP32.parseLogin(reply))
        XCTAssertEqual(login, ESP32.Login(ok: true, battery: 80, freeMB: 27_800, totalMB: 30_720, firmware: "E1.2", fileCount: 2, packageCount: 1))

        let list = ESP32.parseList("25010112300000060,25010213000000120,bad")
        XCTAssertEqual(list.map(\.title), ["250101123000", "250102130000"])
        XCTAssertEqual(list.map(\.durationSec), [60, 120])
        XCTAssertEqual(list.first?.esp32Duration, "00060")
    }

    func testDatesFromFileNames() {
        XCTAssertEqual(RecorderDates.fromName("20251210143000", timeZone: utc), Date(timeIntervalSince1970: 1_765_377_000))
        XCTAssertEqual(RecorderDates.fromName("01_20251210_01", timeZone: utc), Date(timeIntervalSince1970: 1_765_324_800))
        XCTAssertNil(RecorderDates.fromName("hello"))
        XCTAssertNil(RecorderDates.fromName("20991231235959"))   // in the future: the clock was wrong
    }

    // MARK: Audio

    func testSniffAndDecodeOpus() throws {
        let opus = try fixture("call1", "opus40")
        XCTAssertEqual(RecorderAudio.sniff(opus, family: .sz2), .opus40)
        XCTAssertEqual(RecorderAudio.sniff(opus, family: .ats), .opus40)  // the bytes win over the name
        let raw = tmp("a.opus40"), out = tmp("a.m4a")
        try opus.write(to: raw)
        let secs = try RecorderAudio.convert(raw: raw, format: .opus40, to: out)
        XCTAssertEqual(secs, 56.32, accuracy: 0.05)
    }

    func testSniffAndDecodeAMR() throws {
        let amr = try fixture("call1", "amr")
        XCTAssertEqual(RecorderAudio.sniff(amr, family: .esp32), .amr)
        let raw = tmp("a.amr"), out = tmp("b.m4a")
        try amr.write(to: raw)
        let secs = try RecorderAudio.convert(raw: raw, format: .amr, to: out)
        XCTAssertEqual(secs, 56.32, accuracy: 0.1)
        // Frames with no file header still decode.
        try amr.dropFirst(6).write(to: raw)
        XCTAssertEqual(try RecorderAudio.convert(raw: raw, format: .amr, to: out), 56.32, accuracy: 0.1)
    }

    func testASCAndUnknownAreKeptNotDecoded() throws {
        var asc = Data()
        for _ in 0..<60 { asc.append(contentsOf: [0x5B, 0x50] + (0..<80).map { _ in UInt8.random(in: 0...255) }) }
        XCTAssertEqual(RecorderAudio.sniff(asc, family: .ats), .asc)
        let raw = tmp("c.raw")
        try asc.write(to: raw)
        XCTAssertThrowsError(try RecorderAudio.convert(raw: raw, format: .asc, to: tmp("c.m4a"))) { e in
            guard case RecorderAudio.Failure.unsupported(.asc) = e else { return XCTFail("\(e)") }
        }
        let noise = Data((0..<4_000).map { _ in UInt8.random(in: 0...255) })
        XCTAssertEqual(RecorderAudio.sniff(noise, family: .sz), .unknown)
        XCTAssertEqual(RecorderAudio.sniff(noise, family: .ats, bytesPerSec: 32_000), .pcm16)
    }

    // MARK: Client against the fake recorder

    private func client(_ fake: FakeRecorder, family: RecorderFamily, log: @escaping (String) -> Void = { _ in }) -> RecorderClient {
        let c = RecorderClient(family: family, bytesPerSec: RecorderNames.bytesPerSec(name: nil, family: family), transport: fake, log: log)
        c.stallTimeout = 0.3
        return c
    }

    func testAA55ListDownloadResumeDelete() async throws {
        let opus = try fixture("call1", "opus40")
        let small = opus.prefix(8_000)
        let fake = FakeRecorder.make(family: .sz2, recordings: [(Date().addingTimeInterval(-7_200), opus),
                                                                (Date().addingTimeInterval(-3_600), Data(small))])
        fake.stallAfter = 30_000     // goes silent once at 30 KB
        fake.chunk = 200
        var lines: [String] = []
        let c = client(fake, family: .sz2) { lines.append($0) }

        let files = try await c.list()
        XCTAssertEqual(files.count, 2)
        XCTAssertEqual(files.map(\.size), [opus.count, small.count])

        let part = tmp("dl.raw")
        let size = try await c.download(files[0], to: part) { _, _ in }
        XCTAssertEqual(size, opus.count)
        XCTAssertEqual(try Data(contentsOf: part), opus)
        XCTAssertTrue(lines.contains { $0.contains("stalled at") }, "expected a stall and a resume")
        // The resume asked for the bytes after the ones already received.
        let resumes = fake.sent.filter { $0.starts(with: [0x55, 0xAA, 0x13, 0x07]) }
        XCTAssertEqual(resumes.count, 2)
        XCTAssertEqual(be32([UInt8](resumes[1]), at: 18), 30_000)

        // A download already complete on the phone is not requested again.
        let sentBefore = fake.sent.count
        _ = try await c.download(files[0], to: part) { _, _ in }
        XCTAssertEqual(fake.sent.count, sentBefore)

        try await c.delete(files[1])
        XCTAssertEqual(fake.files.count, 1)
        do {
            try await c.delete(files[1])
            XCTFail("deleting a missing file should fail")
        } catch {}
    }

    func testAA55ResumesAPartialFileFromAnEarlierConnection() async throws {
        let opus = try fixture("call1", "opus40")
        let fake = FakeRecorder.make(family: .sz, recordings: [(Date(), opus)])
        let c = client(fake, family: .sz)
        let files = try await c.list()
        let part = tmp("partial.raw")
        try opus.prefix(50_000).write(to: part)
        _ = try await c.download(files[0], to: part) { _, _ in }
        XCTAssertEqual(try Data(contentsOf: part), opus)
        let req = try XCTUnwrap(fake.sent.last { $0.starts(with: [0x55, 0xAA, 0x13, 0x07]) })
        XCTAssertEqual(be32([UInt8](req), at: 18), 50_000)
    }

    func testAA55InfoAndClock() async throws {
        let fake = FakeRecorder.make(family: .sz2, recordings: [])
        let c = client(fake, family: .sz2)
        await c.setClock()
        XCTAssertEqual(fake.clock?.count, 14)
        let info = await c.readInfo()
        XCTAssertEqual(info, RecorderClient.Info(battery: 87, freeMB: 27_800, totalMB: 30_720, firmware: "1.0.3"))
        let files = try await c.list()
        XCTAssertTrue(files.isEmpty)
    }

    func testAFileLargerThanTheRecordersStartsOver() async throws {
        let opus = try fixture("call1", "opus40")
        let fake = FakeRecorder.make(family: .sz, recordings: [(Date(), opus)])
        let c = client(fake, family: .sz)
        let files = try await c.list()
        let part = tmp("large.raw")
        try Data((0..<opus.count + 40).map { _ in UInt8.random(in: 0...255) }).write(to: part)
        _ = try await c.download(files[0], to: part) { _, _ in }
        XCTAssertEqual(try Data(contentsOf: part), opus)
    }

    func testThePasswordIsNotInTheLog() async throws {
        let fake = FakeRecorder.make(family: .esp32, recordings: [])
        fake.password = "481516"
        var lines: [String] = []
        let c = client(fake, family: .esp32) { lines.append($0) }
        c.password = "481516"
        _ = try await c.list()
        let text = lines.joined(separator: "\n")
        XCTAssertTrue(text.contains("6a a6 fc 01"), "the login itself should be logged")
        XCTAssertFalse(text.contains("34 38 31 35 31 36"))
        XCTAssertFalse(text.contains("481516"))
    }

    func testDeletingFromTheRecorderIsOffUntilTurnedOn() {
        UserDefaults.standard.removeObject(forKey: PrefKey.recorderCleanup)
        XCTAssertFalse(Prefs.recorderCleanup)
    }

    func testESP32ListDownloadDelete() async throws {
        let amr = try fixture("call1", "amr")
        let dates = (0..<12).map { Date().addingTimeInterval(-Double($0 + 1) * 3_600) }
        // 12 files make a list longer than one 100-byte page.
        let fake = FakeRecorder.make(family: .esp32, recordings: dates.map { ($0, amr) })
        fake.stallAfter = 1        // drops a packet once
        let c = client(fake, family: .esp32)

        let info = await c.readInfo()
        XCTAssertEqual(info.battery, 87)
        XCTAssertEqual(info.firmware, "E1.2")

        let files = try await c.list()
        XCTAssertEqual(files.count, 12)
        XCTAssertEqual(Set(files.map(\.title)).count, 12)

        let part = tmp("esp.amr")
        let size = try await c.download(files[0], to: part) { _, _ in }
        XCTAssertEqual(size, amr.count)
        XCTAssertEqual(try Data(contentsOf: part), amr)
        XCTAssertEqual(try RecorderAudio.convert(raw: part, format: .amr, to: tmp("esp.m4a")), 56.32, accuracy: 0.1)

        try await c.delete(files[0])
        XCTAssertEqual(fake.files.count, 11)
    }

    func testESP32WrongPassword() async throws {
        let fake = FakeRecorder.make(family: .esp32, recordings: [])
        fake.password = "123456"
        let c = client(fake, family: .esp32)
        do {
            _ = try await c.list()
            XCTFail("expected wrong password")
        } catch RecorderError.wrongPassword {}
        c.password = "123456"
        let files = try await c.list()
        XCTAssertTrue(files.isEmpty)
    }

    /// Callfolio must never send factory reset, password, USB or settings commands.
    func testNoDangerousCommandsAreEverSent() async throws {
        let opus = try fixture("call1", "opus40")
        for family in RecorderFamily.allCases where family != .ats {
            let data = family == .esp32 ? try fixture("call1", "amr") : opus
            let fake = FakeRecorder.make(family: family, recordings: [(Date(), data)])
            let c = client(fake, family: family)
            await c.setClock()
            _ = await c.readInfo()
            let files = try await c.list()
            let file = try XCTUnwrap(files.first, "\(family): empty list")
            _ = try await c.download(file, to: tmp("x.raw")) { _, _ in }
            try await c.delete(file)
            await c.cancel()
            for frame in fake.sent {
                let b = [UInt8](frame)
                if b.starts(with: [0x55, 0xAA]) {
                    XCTAssertFalse([0x1D, 0x1B, 0x1C, 0x1A, 0x30, 0x32].contains(b[3]), "sent \(hex(frame))")
                } else {
                    XCTAssertFalse([0x05, 0x06].contains(b[3]), "sent \(hex(frame))")
                }
            }
        }
    }

    // MARK: Ledger

    func testLedgerDeletesOnlyOldSavedRecordings() {
        let now = Date()
        func file(_ key: String, daysAgo: Double) -> RecorderFile {
            RecorderFile(key: key, nameBytes: Data(key.utf8), title: key, size: 100, durationSec: 60,
                         recordedAt: now.addingTimeInterval(-daysAgo * 86_400))
        }
        let old = file("old", daysAgo: 40), recent = file("recent", daysAgo: 5), oldSkipped = file("skip", daysAgo: 60),
            oldNew = file("new", daysAgo: 45), oldBad = file("bad", daysAgo: 50)
        var l = RecorderLedger()
        l.see([old, recent, oldNew, oldBad], now: now.addingTimeInterval(-50 * 86_400))
        l.see([oldSkipped], now: now.addingTimeInterval(-60 * 86_400), as: .skipped)
        for k in ["old", "recent"] { l[k]?.state = .imported; l[k]?.decodedSeconds = 60 }
        l["bad"]?.state = .undecodable

        let all = [old, recent, oldSkipped, oldNew, oldBad]
        XCTAssertEqual(l.toDelete(all, keepDays: 30, now: now).map(\.key), ["old"])
        XCTAssertEqual(l.toDelete(all, keepDays: 0, now: now), [])
        XCTAssertEqual(l.toDownload(all).map(\.key), ["new"])

        // Imported but seen only recently (clock was wrong on the recorder): kept.
        var l2 = RecorderLedger()
        l2.see([old], now: now)
        l2["old"]?.state = .imported
        l2["old"]?.decodedSeconds = 60
        XCTAssertEqual(l2.toDelete([old], keepDays: 30, now: now), [])
    }
}

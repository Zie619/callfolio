import Foundation

/// Plays the recorder's side of the protocol, for tests and the demo mode (the simulator has no Bluetooth).
/// Follows docs/PROTOCOL.md, including a stall partway through a download to exercise resume.
@MainActor
final class FakeRecorder: RecorderTransport {
    struct File {
        var name: Data          // 55 AA: 14 bytes; esp32: 12-char title
        var audio: Data
        var esp32Duration: String = "00000"
    }

    var onReceive: ((RecorderChannel, Data) -> Void)?
    let family: RecorderFamily
    var files: [File]
    var password = "888888"
    var battery: UInt8 = 87
    /// Stop sending after this many bytes, once per download (0 = never).
    var stallAfter = 0
    /// Bytes per data notification.
    var chunk = 180
    /// Pause between notifications, in seconds (0 = as fast as possible).
    var pace: Double = 0
    private(set) var sent: [Data] = []
    private(set) var deleted: [String] = []
    private var streaming: Task<Void, Never>?
    private var stalledOnce = Set<Data>()
    var clock: String?

    init(family: RecorderFamily, files: [File]) {
        self.family = family
        self.files = files
    }

    /// A recorder holding the given audio as files named for the given dates.
    static func make(family: RecorderFamily, recordings: [(Date, Data)]) -> FakeRecorder {
        let files = recordings.map { date, audio -> File in
            switch family {
            case .esp32:
                let seconds = max(1, audio.count / 1_600)
                return File(name: Data(RecorderDates.format(date, "yyMMddHHmmss").utf8), audio: audio,
                            esp32Duration: String(format: "%05d", seconds))
            case .ats:
                return File(name: Data(("01_20" + RecorderDates.format(date, "yyMMdd") + "_01").utf8), audio: audio)
            case .sz, .sz2:
                return File(name: Data(RecorderDates.format(date, "yyyyMMddHHmmss").utf8), audio: audio)
            }
        }
        return FakeRecorder(family: family, files: files)
    }

    func send(_ data: Data) async throws {
        sent.append(data)
        let b = [UInt8](data)
        if family.usesAA55 { handleAA55(b) } else { handleESP32(b) }
    }

    private var outbox: [(RecorderChannel, Data)] = []
    private var delivering = false

    /// Replies go out one at a time, in order, like notifications on one characteristic.
    private func reply(_ bytes: [UInt8], _ channel: RecorderChannel = .reply) {
        outbox.append((channel, Data(bytes)))
        guard !delivering else { return }
        delivering = true
        Task { @MainActor in
            while !self.outbox.isEmpty {
                await Task.yield()
                let (ch, d) = self.outbox.removeFirst()
                self.onReceive?(ch, d)
            }
            self.delivering = false
        }
    }

    // MARK: 55 AA

    private func handleAA55(_ b: [UInt8]) {
        guard b.count >= 4, b[0] == 0x55, b[1] == 0xAA else { return }
        let payload = Array(b[4...])
        switch b[3] {
        case 0x05:
            for f in files { reply([0xAA, 0x55, 0x13, 0x05] + [UInt8](f.name) + be32(f.audio.count)) }
            reply([0xAA, 0x55, 0x01, 0x06])
        case 0x07:
            guard payload.count >= 4 else { return }
            let name = Data(payload.dropLast(4))
            let offset = Int(be32(Array(payload.suffix(4)), at: 0))
            guard let f = files.first(where: { $0.name == name }) else { reply([0xAA, 0x55, 0x01, 0xFD]); return }
            reply([0xAA, 0x55, 0x13, 0x07] + [UInt8](name) + be32(f.audio.count))
            stream(f, from: offset)
        case 0x08:
            streaming?.cancel()
            reply([0xAA, 0x55, 0x01, 0x08])
        case 0x0A:
            let name = Data(payload)
            if let i = files.firstIndex(where: { $0.name == name }) {
                files.remove(at: i)
                deleted.append(String(decoding: name, as: UTF8.self))
                reply([0xAA, 0x55, 0x01, 0x0A])
            } else {
                reply([0xAA, 0x55, 0x01, 0xFC])
            }
        case 0x0E:
            reply([0xAA, 0x55, 0x02, 0x0E, battery])
        case 0x12:
            reply([0xAA, 0x55, 0x06, 0x12] + Array("1.0.3".utf8) + [0x00, 0x00])
        case 0x0B:
            reply([0xAA, 0x55, 0x03, 0x0C] + be16(27_800))
            reply([0xAA, 0x55, 0x03, 0x0D] + be16(30_720))
        case 0x02:
            clock = String(decoding: payload, as: UTF8.self)
        default:
            break
        }
    }

    // MARK: Pretend recording (demo only)

    private var growing: Task<Void, Never>?
    var isRecording: Bool { growing != nil }

    /// Starts a new file that grows like a recording in progress, from the given audio (whole 40-byte
    /// Opus packets, 2000 bytes a second, added every 2 s).
    func startRecording(source: Data, at date: Date = .now) {
        stopRecording()
        let name = Data(RecorderDates.format(date, "yyyyMMddHHmmss").utf8)
        files.append(File(name: name, audio: Data()))
        let usable = source.prefix(source.count - source.count % 40)
        guard !usable.isEmpty else { return }
        growing = Task { @MainActor [weak self] in
            var at = 0
            while !Task.isCancelled {
                try? await Task.sleep(nanoseconds: 2_000_000_000)
                guard let self, let i = self.files.firstIndex(where: { $0.name == name }) else { return }
                var add = Data()
                while add.count < 4_000 {
                    let end = min(at + 4_000 - add.count, usable.count)
                    add.append(usable.subdata(in: usable.startIndex + at..<usable.startIndex + end))
                    at = end == usable.count ? 0 : end
                }
                self.files[i].audio.append(add)
            }
        }
    }

    func stopRecording() {
        growing?.cancel()
        growing = nil
    }

    private func stream(_ f: File, from offset: Int) {
        streaming?.cancel()
        let stallAt = (stallAfter > 0 && !stalledOnce.contains(f.name) && offset < stallAfter) ? stallAfter : nil
        if stallAt != nil { stalledOnce.insert(f.name) }
        let audio = f.audio, chunk = chunk, pace = pace
        streaming = Task { @MainActor in
            var at = offset
            await Task.yield()
            while at < audio.count {
                if Task.isCancelled { return }
                if let stallAt, at >= stallAt { return }   // goes silent; the client re-requests
                let end = min(at + chunk, audio.count)
                self.onReceive?(.data, audio.subdata(in: at..<end))
                at = end
                if pace > 0 { try? await Task.sleep(nanoseconds: UInt64(pace * 1_000_000_000)) } else { await Task.yield() }
            }
            self.onReceive?(.reply, Data([0xAA, 0x55, 0x01, 0x09]))
        }
    }

    // MARK: esp32

    private func handleESP32(_ b: [UInt8]) {
        guard ESP32.isFrame(b), b.count >= 4 else { return }
        let h = ESP32.header
        switch b[3] {
        case 0x01:
            let pw = String(decoding: b[8..<min(14, b.count)].filter { $0 != 0 }, as: UTF8.self)
            let ok: UInt8 = pw == password ? 1 : 0
            let fw = Array("E1.2".utf8)
            let pages = listPages()
            reply(h + [0x01, ok, 0x00, battery] + be16(27_800) + be16(30_720) + [UInt8(fw.count)] + fw + [0x00]
                  + be16(files.count) + be16(pages.count))
        case 0x02:
            let pages = listPages()
            var i = 14
            while i + 1 < b.count {
                let idx = be16(b, at: i)
                if idx < pages.count { reply(h + [0x02, 0x00] + be16(idx) + pages[idx]) }
                i += 2
            }
            reply(h + [0x02, 0x01])
        case 0x03 where b.count > 4 && b[4] == 0x01:
            let name = String(decoding: b[9...], as: UTF8.self)
            guard let f = files.first(where: { String(decoding: $0.name, as: UTF8.self) + $0.esp32Duration + ".amr" == name }) else {
                reply(h + [0x03, 0x01, 0x00, 0x00]); return
            }
            let n = (f.audio.count + 199) / 200
            reply(h + [0x03, 0x01, 0x01] + be32(f.audio.count) + be16(n) + be16(200))
        case 0x03 where b.count > 4 && b[4] == 0x02:
            let nameLen = Int(b[9])
            let name = String(decoding: b[10..<(10 + nameLen)], as: UTF8.self)
            guard let f = files.first(where: { String(decoding: $0.name, as: UTF8.self) + ".amr" == name }) else { return }
            var i = 10 + nameLen
            var first = true
            while i + 1 < b.count {
                let idx = be16(b, at: i)
                let start = idx * 200
                // Drops one packet the first time, so the client must ask again.
                if !(first && stallAfter > 0 && !stalledOnce.contains(f.name)), start < f.audio.count {
                    reply(h + [0x03, 0x02] + be16(idx) + [UInt8](f.audio.subdata(in: start..<min(start + 200, f.audio.count))))
                } else if first {
                    stalledOnce.insert(f.name)
                }
                first = false
                i += 2
            }
            reply(h + [0x03, 0x03, 0x01])
        case 0x04:
            let name = String(decoding: b[4...], as: UTF8.self)
            if let i = files.firstIndex(where: { "/" + String(decoding: $0.name, as: UTF8.self) + $0.esp32Duration == name }) {
                deleted.append(String(decoding: files[i].name, as: UTF8.self))
                files.remove(at: i)
                reply(h + [0x04, 0x01])
            } else {
                reply(h + [0x04, 0x00])
            }
        case 0x07:
            clock = String(decoding: b[4...], as: UTF8.self)
            reply(h + [0x07, 0x01])
        default:
            break
        }
    }

    /// The list as text pages of up to 100 bytes.
    private func listPages() -> [[UInt8]] {
        let text = files.map { String(decoding: $0.name, as: UTF8.self) + $0.esp32Duration }.joined(separator: ",")
        let bytes = Array(text.utf8)
        return stride(from: 0, to: bytes.count, by: 100).map { Array(bytes[$0..<min($0 + 100, bytes.count)]) }
    }
}

import Foundation

/// Which notify characteristic a frame came from.
enum RecorderChannel: String {
    /// Command replies (x1203a on 55 AA recorders; the single aa01 characteristic on esp32).
    case reply
    /// Recording bytes (x1204a, 55 AA only).
    case data
    /// x1201a: probably live audio. The official app ignores it.
    case live
}

/// A connected recorder: Bluetooth on the phone, or a fake one in tests and the demo.
@MainActor
protocol RecorderTransport: AnyObject {
    var onReceive: ((RecorderChannel, Data) -> Void)? { get set }
    func send(_ data: Data) async throws
}

enum RecorderError: LocalizedError {
    case timeout(String)
    case notFound(String)
    case busy
    case wrongPassword
    case stalled(String)
    case disconnected
    case refused(String)

    var errorDescription: String? {
        switch self {
        case .timeout(let what): return "The recorder did not answer (\(what))."
        case .notFound(let name): return "The recorder says \(name) is not there."
        case .busy: return "The recorder is busy. Callfolio will try again."
        case .wrongPassword: return "The recorder rejected the password. Set it under Recorder › Password."
        case .stalled(let name): return "The download of \(name) kept stalling. Callfolio will resume it next time."
        case .disconnected: return "The recorder disconnected."
        case .refused(let what): return "The recorder refused: \(what)."
        }
    }
}

/// Holds reply frames until someone waits for them.
@MainActor
final class FrameInbox {
    private var buffer: [Data] = []
    private var waiter: (id: UUID, match: (Data) -> Bool, cont: CheckedContinuation<Data?, Never>)?

    func push(_ frame: Data) {
        if let w = waiter, w.match(frame) {
            waiter = nil
            w.cont.resume(returning: frame)
        } else {
            buffer.append(frame)
            if buffer.count > 2_000 { buffer.removeFirst(500) }
        }
    }

    func clear() { buffer.removeAll() }

    /// The next frame that matches, or nil after `timeout` seconds.
    func next(timeout: TimeInterval, where match: @escaping (Data) -> Bool) async -> Data? {
        if let i = buffer.firstIndex(where: match) { return buffer.remove(at: i) }
        let id = UUID()
        return await withCheckedContinuation { cont in
            waiter = (id, match, cont)
            Task { @MainActor [weak self] in
                try? await Task.sleep(nanoseconds: UInt64(timeout * 1_000_000_000))
                guard let self, let w = self.waiter, w.id == id else { return }
                self.waiter = nil
                w.cont.resume(returning: nil)
            }
        }
    }

    /// Wakes a waiter with nil (on disconnect).
    func cancelWaiter() {
        if let w = waiter {
            waiter = nil
            w.cont.resume(returning: nil)
        }
    }
}

/// Speaks the recorder's protocol over a transport. One command at a time.
@MainActor
final class RecorderClient {
    struct Info: Codable, Equatable {
        var battery: Int?
        var freeMB: Double?
        var totalMB: Double?
        var firmware: String?
    }

    let family: RecorderFamily
    let bytesPerSec: Double
    var password = "888888"
    /// Seconds without data before a download is re-requested from the current offset.
    var stallTimeout: TimeInterval = 2
    var maxStalls = 4
    private(set) var connected = true

    private let transport: RecorderTransport
    private let inbox = FrameInbox()
    private let log: (String) -> Void
    private var dataSink: ((Data) -> Void)?
    private var packetSink: (([UInt8]) -> Void)?
    private var liveBytes = 0
    /// Called for every notification on the live channel (x1201a). Its meaning is unknown; Callfolio uses it only
    /// as a hint to look at the file list.
    var onLive: (() -> Void)?
    /// While true, list traffic stays out of the Bluetooth log (the recording check lists every few seconds).
    private var quietList = false

    init(family: RecorderFamily, bytesPerSec: Double, transport: RecorderTransport, log: @escaping (String) -> Void) {
        self.family = family
        self.bytesPerSec = bytesPerSec
        self.transport = transport
        self.log = log
        transport.onReceive = { [weak self] channel, data in self?.receive(channel, data) }
    }

    func disconnected() {
        connected = false
        inbox.cancelWaiter()
    }

    private func receive(_ channel: RecorderChannel, _ data: Data) {
        switch channel {
        case .data:
            if let dataSink { dataSink(data) } else { log("← data \(data.count) B with no download running") }
        case .live:
            liveBytes += data.count
            if liveBytes <= 400 { log("← live \(hex(data, limit: 24))") }
            onLive?()
        case .reply:
            let b = [UInt8](data)
            if let packetSink, ESP32.isFrame(b, cmd: 0x03), b.count > 7, b[4] == 0x02 {
                packetSink(b)
                return
            }
            if !(quietList && isListTraffic(data)) { log("← \(shown(data))") }
            for frame in family.usesAA55 ? AA55.split(data) : [data] { inbox.push(frame) }
        }
    }

    /// List requests and replies: AA 55 05/06/FE, or esp32 login (01) and list pages (02).
    private func isListTraffic(_ data: Data) -> Bool {
        if family.usesAA55 {
            let frames = AA55.split(data)
            return !frames.isEmpty && frames.allSatisfy { $0.count > 3 && [0x05, 0x06, 0xFE].contains($0[$0.startIndex + 3]) }
        }
        let b = [UInt8](data)
        return ESP32.isFrame(b) && (b[3] == 0x01 || b[3] == 0x02)
    }

    /// Bytes for the log. People attach that log to public bug reports, so the recorder's password is left out.
    private func shown(_ data: Data) -> String {
        hex(data).replacingOccurrences(of: hex(Data(ESP32.password6(password))), with: "(password)")
    }

    private func send(_ data: Data, quiet: Bool = false) async throws {
        guard connected else { throw RecorderError.disconnected }
        if !quiet && !(quietList && isListTraffic(data)) { log("→ \(shown(data))") }
        try await transport.send(data)
    }

    private func replyAA55(_ timeout: TimeInterval, _ match: @escaping (AA55.Reply) -> Bool) async -> AA55.Reply? {
        let f = await inbox.next(timeout: timeout) { d in AA55.parse(d).map(match) ?? false }
        return f.flatMap(AA55.parse)
    }

    private func replyESP(_ timeout: TimeInterval, _ match: @escaping ([UInt8]) -> Bool) async -> [UInt8]? {
        let f = await inbox.next(timeout: timeout) { d in
            let b = [UInt8](d)
            return ESP32.isFrame(b) && match(b)
        }
        return f.map { [UInt8]($0) }
    }

    // MARK: - Clock and device info

    /// Sets the recorder's clock to the phone's, so file names carry the right time.
    func setClock(_ now: Date = .now) async {
        do {
            if family.usesAA55 {
                try await send(AA55.setTime(now))
                try? await Task.sleep(nanoseconds: 150_000_000)
            } else {
                try await send(ESP32.setTime(now))
                _ = await replyESP(2) { $0[3] == 0x07 }
            }
        } catch { log("set clock: \(error.localizedDescription)") }
    }

    func readInfo() async -> Info {
        var info = Info()
        if family.usesAA55 {
            inbox.clear()
            try? await send(AA55.battery)
            if let r = await replyAA55(2, { $0.cmd == 0x0E }), r.bytes.count > 4 { info.battery = Int(r.bytes[4]) }
            try? await send(AA55.firmware)
            if let r = await replyAA55(2, { $0.cmd == 0x12 }) { info.firmware = AA55.firmware(r) }
            try? await send(AA55.storage)
            if let r = await replyAA55(2, { $0.cmd == 0x0C }) { info.freeMB = AA55.megabytes(r) }
            if let r = await replyAA55(1, { $0.cmd == 0x0D }) { info.totalMB = AA55.megabytes(r) }
        } else if let login = try? await esp32Login() {
            info = Info(battery: login.battery, freeMB: login.freeMB, totalMB: login.totalMB, firmware: login.firmware)
        }
        return info
    }

    // MARK: - List

    /// `quiet`: keep the list's frames out of the Bluetooth log (for the frequent recording check).
    func list(quiet: Bool = false) async throws -> [RecorderFile] {
        quietList = quiet
        defer { quietList = false }
        return family.usesAA55 ? try await listAA55() : try await listESP32()
    }

    private func listAA55() async throws -> [RecorderFile] {
        inbox.clear()
        try await send(AA55.list)
        var files: [RecorderFile] = []
        var seen = Set<String>()
        // The official app allows 5 s for the first entry; entries then come back to back.
        var wait: TimeInterval = 6
        while true {
            guard let r = await replyAA55(wait, { $0.cmd == 0x05 || $0.cmd == 0x06 || $0.cmd == 0xFE }) else {
                if !connected { throw RecorderError.disconnected }
                if files.isEmpty { throw RecorderError.timeout("list") }
                log("list: no end frame, using the \(files.count) entries received")
                break
            }
            if AA55.isListEnd(r) {
                // Take any entry that arrives just after the end frame too.
                while let late = await replyAA55(0.3, { $0.cmd == 0x05 }) {
                    if let f = AA55.listEntry(late, family: family, bytesPerSec: bytesPerSec), seen.insert(f.key).inserted {
                        files.append(f)
                    }
                }
                break
            }
            if let f = AA55.listEntry(r, family: family, bytesPerSec: bytesPerSec), seen.insert(f.key).inserted {
                files.append(f)
            }
            wait = 4
        }
        return files
    }

    private func esp32Login() async throws -> ESP32.Login {
        inbox.clear()
        try await send(ESP32.login(password: password))
        guard let b = await replyESP(6, { $0[3] == 0x01 }), let login = ESP32.parseLogin(b) else {
            throw RecorderError.timeout("login")
        }
        guard login.ok else { throw RecorderError.wrongPassword }
        return login
    }

    private func listESP32() async throws -> [RecorderFile] {
        let login = try await esp32Login()
        let total = login.packageCount
        guard total > 0 else { return [] }
        var chunks = [Data?](repeating: nil, count: total)
        var rounds = 0
        while chunks.contains(where: { $0 == nil }) {
            rounds += 1
            if rounds > 20 { throw RecorderError.timeout("list pages") }
            let missing = chunks.indices.filter { chunks[$0] == nil }
            try await send(ESP32.listPages(password: password, indices: Array(missing.prefix(20))))
            // Pages: FC 02 00 <idx u16> <data>. Anything else on FC 02 ends the batch (02 = failed).
            while let b = await replyESP(3, { $0[3] == 0x02 }) {
                guard b.count > 4 else { break }
                if b[4] == 0x00, b.count >= 7 {
                    let idx = be16(b, at: 5)
                    if idx < total { chunks[idx] = Data(b[7...]) }
                    continue
                }
                if b[4] == 0x02 { log("list: the recorder reported an error") }
                break
            }
        }
        var joined = Data()
        for c in chunks { joined.append(c ?? Data()) }
        return ESP32.parseList(String(decoding: joined, as: UTF8.self))
    }

    // MARK: - Download

    /// Downloads into `part`, appending (resumes from the bytes already there). Returns the size on completion.
    func download(_ file: RecorderFile, to part: URL, progress: @escaping (Int, Int?) -> Void) async throws -> Int {
        family.usesAA55
            ? try await downloadAA55(file, to: part, progress: progress)
            : try await downloadESP32(file, to: part, progress: progress)
    }

    private func downloadAA55(_ file: RecorderFile, to part: URL, progress: @escaping (Int, Int?) -> Void) async throws -> Int {
        let fm = FileManager.default
        if !fm.fileExists(atPath: part.path) { fm.createFile(atPath: part.path, contents: nil) }
        let handle = try FileHandle(forWritingTo: part)
        defer { try? handle.close() }
        var got = Int(try handle.seekToEnd())
        var total = file.size
        if let total, total > 0, got == total { return got }
        if let total, got > total {
            // Larger than the recorder's file: start over.
            try handle.truncate(atOffset: 0)
            got = 0
        }

        var lastData = Date()
        var writeError: Error?
        dataSink = { data in
            do { try handle.write(contentsOf: data) } catch { writeError = error }
            got += data.count
            lastData = Date()
            progress(got, total)
        }
        defer { dataSink = nil }

        inbox.clear()
        try await send(AA55.download(name: file.nameBytes, offset: got))
        var stalls = 0
        var done = false
        var notFound = 0
        while !done {
            if let writeError { throw writeError }
            guard connected else { throw RecorderError.disconnected }
            let r = await replyAA55(0.5) { [0x07, 0x09, 0xFD, 0x08].contains($0.cmd) }
            if let r {
                switch r.cmd {
                case 0x07:
                    if r.bytes.count >= 8 {
                        let t = Int(be32(r.bytes, at: r.bytes.count - 4))
                        // The official app reads this as the full size. If it is smaller than the listed size
                        // (a remainder), the list wins; if larger, the file grew since the list.
                        total = max(file.size ?? 0, t)
                        log("download \(file.title): recorder says \(t) B, listed \(file.size ?? 0) B, from \(got)")
                    }
                case 0x09:
                    done = true
                case 0xFD:
                    notFound += 1
                    if notFound > 1 { throw RecorderError.notFound(file.title) }
                    try? await Task.sleep(nanoseconds: 1_000_000_000)
                    try await send(AA55.download(name: file.nameBytes, offset: got))
                case 0x08:
                    throw RecorderError.refused("download cancelled by the recorder")
                default:
                    break
                }
                continue
            }
            if Date().timeIntervalSince(lastData) > stallTimeout {
                stalls += 1
                if stalls > maxStalls { throw RecorderError.stalled(file.title) }
                try handle.synchronize()
                log("download \(file.title): stalled at \(got) B, resuming (try \(stalls))")
                lastData = Date()
                try await send(AA55.download(name: file.nameBytes, offset: got))
            }
        }
        try handle.synchronize()
        if let total, got < total {
            throw RecorderError.stalled(file.title)
        }
        return got
    }

    private func downloadESP32(_ file: RecorderFile, to part: URL, progress: @escaping (Int, Int?) -> Void) async throws -> Int {
        let fullName = file.title + (file.esp32Duration ?? "") + ".amr"
        let packetName = file.title + ".amr"
        inbox.clear()
        try await send(ESP32.startDownload(fileName: fullName))
        guard let start = await replyESP(6, { $0[3] == 0x03 && $0.count > 5 && $0[4] == 0x01 }) else {
            throw RecorderError.timeout("download start")
        }
        if start[5] == 0x00 {
            if start.count > 6, start[6] == 0x01 { throw RecorderError.busy }
            throw RecorderError.notFound(file.title)
        }
        guard start.count >= 14 else { throw RecorderError.refused("short download reply \(hex(Data(start)))") }
        let total = Int(be32(start, at: 6))
        let count = be16(start, at: 10)
        let packetLen = be16(start, at: 12)
        guard count > 0, packetLen > 0 else { throw RecorderError.refused("empty file") }
        log("download \(file.title): \(total) B in \(count) packets of \(packetLen) B")

        var packets = [Data?](repeating: nil, count: count)
        var received = 0
        var lastData = Date()
        var batchDone = false
        packetSink = { b in
            let idx = be16(b, at: 5)
            let data = Data(b[7...])
            let expected = idx == count - 1 ? total - packetLen * (count - 1) : packetLen
            guard idx < count, packets[idx] == nil, data.count == expected else { return }
            packets[idx] = data
            received += data.count
            lastData = Date()
            progress(received, total)
        }
        defer { packetSink = nil }

        var stalls = 0
        while packets.contains(where: { $0 == nil }) {
            guard connected else { throw RecorderError.disconnected }
            let missing = packets.indices.filter { packets[$0] == nil }
            try await send(ESP32.requestPackets(fileName: packetName, indices: Array(missing.prefix(20))), quiet: true)
            batchDone = false
            lastData = Date()
            while !batchDone {
                // `FC 03 03 01`: this batch is finished.
                if await replyESP(0.5, { $0[3] == 0x03 && $0.count > 4 && $0[4] == 0x03 }) != nil {
                    batchDone = true
                } else if Date().timeIntervalSince(lastData) > stallTimeout {
                    stalls += 1
                    if stalls > maxStalls * 3 { throw RecorderError.stalled(file.title) }
                    break
                }
            }
        }
        var out = Data()
        for p in packets { out.append(p!) }
        try out.write(to: part)
        return out.count
    }

    /// Stops a running transfer.
    func cancel() async {
        if family.usesAA55 { try? await send(AA55.cancel) }
    }

    // MARK: - Delete

    /// Deletes one recording. Only called for recordings Callfolio has downloaded, decoded and saved.
    func delete(_ file: RecorderFile) async throws {
        inbox.clear()
        if family.usesAA55 {
            try await send(AA55.delete(name: file.nameBytes))
            guard let r = await replyAA55(4, { $0.cmd == 0x0A || $0.cmd == 0xFC }) else { throw RecorderError.timeout("delete") }
            if r.cmd != 0x0A { throw RecorderError.refused("delete \(file.title)") }
        } else {
            try await send(ESP32.delete(file: file))
            guard let b = await replyESP(4, { $0[3] == 0x04 }) else { throw RecorderError.timeout("delete") }
            if b.count < 5 || b[4] != 0x01 { throw RecorderError.refused("delete \(file.title)") }
        }
    }
}

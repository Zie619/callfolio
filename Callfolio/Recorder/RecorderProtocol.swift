import Foundation

// The FOCASE recorder's Bluetooth protocol, worked out for interoperability (docs/PROTOCOL.md).
// Two command framings: "55 AA" (ats, sz, sz2) and "6A A6 FC" (esp32).
// Callfolio never builds the factory-reset, password or settings commands: they are not in this file on purpose.

/// Recorder families the official app knows. The advertised Bluetooth name picks the family.
enum RecorderFamily: String, Codable, CaseIterable {
    case ats, sz, sz2, esp32

    var usesAA55: Bool { self != .esp32 }

    var label: String {
        switch self {
        case .ats: return "ATS"
        case .sz: return "SZ"
        case .sz2: return "SZ2"
        case .esp32: return "ESP32"
        }
    }

    /// What the recorder stores, as the official app expects it.
    var audioLabel: String {
        switch self {
        case .ats: return "ASC (Actions codec)"
        case .sz, .sz2: return "Opus"
        case .esp32: return "AMR"
        }
    }
}

enum RecorderNames {
    /// Name prefix (spaces → "_") → family and the bytes per second the official app uses to estimate length.
    static let models: [(prefix: String, family: RecorderFamily, bytesPerSec: Double)] = [
        ("X100524", .ats, 4100),
        ("S100524", .sz, 2000),
        ("S100525", .sz2, 2000),
        ("SmartLink_BLE", .sz, 2000),
        ("FOCASE", .esp32, 0),
        ("Voice_Recorder", .ats, 32000),
        ("VC_", .ats, 32000),
    ]

    static func match(_ name: String?) -> (family: RecorderFamily, bytesPerSec: Double)? {
        guard let name else { return nil }
        let n = name.replacingOccurrences(of: " ", with: "_")
        return models.first { n.hasPrefix($0.prefix) }.map { ($0.family, $0.bytesPerSec) }
    }

    static func bytesPerSec(name: String?, family: RecorderFamily) -> Double {
        if let m = match(name), m.family == family, m.bytesPerSec > 0 { return m.bytesPerSec }
        switch family {
        case .ats: return 4100
        case .sz, .sz2: return 2000
        case .esp32: return 0
        }
    }
}

/// One recording on the recorder, as listed.
struct RecorderFile: Codable, Hashable, Identifiable {
    /// Stable key across lists: the device name as hex (55 AA) or the list entry text (esp32).
    var key: String
    /// 55 AA: the raw 14-byte name, sent back unchanged. esp32: UTF-8 of the 12-char title.
    var nameBytes: Data
    /// Printable name, for the log and the screen.
    var title: String
    /// Size in bytes (55 AA list); nil on esp32 until the download starts.
    var size: Int?
    /// Seconds: from the list (esp32) or size / bytes per second (55 AA).
    var durationSec: Double
    var recordedAt: Date?
    /// esp32 only: the 5-digit duration text that is part of its file name.
    var esp32Duration: String?

    var id: String { key }
}

// MARK: - 55 AA family (ats, sz, sz2)

enum AA55 {
    static func request(_ cmd: UInt8, _ payload: [UInt8] = []) -> Data {
        Data([0x55, 0xAA, UInt8(1 + payload.count), cmd] + payload)
    }

    static let list = request(0x05)
    static let cancel = request(0x08)
    static let battery = request(0x0E)
    static let firmware = request(0x12)
    static let storage = request(0x0B)

    /// Start or resume a download at a byte offset (resume = bytes already on the phone).
    static func download(name: Data, offset: Int) -> Data {
        request(0x07, [UInt8](name) + be32(offset))
    }

    static func delete(name: Data) -> Data { request(0x0A, [UInt8](name)) }

    /// Phone time as 14 ASCII digits, yyyyMMddHHmmss. The recorder names files with its clock.
    static func setTime(_ date: Date, timeZone: TimeZone = .current) -> Data {
        request(0x02, Array(RecorderDates.format(date, "yyyyMMddHHmmss", timeZone).utf8))
    }

    /// A reply frame: AA 55 <len> <cmd> <payload>.
    struct Reply {
        var len: UInt8
        var cmd: UInt8
        var bytes: [UInt8]
    }

    static func parse(_ data: Data) -> Reply? {
        let b = [UInt8](data)
        guard b.count >= 4, b[0] == 0xAA, b[1] == 0x55 else { return nil }
        return Reply(len: b[2], cmd: b[3], bytes: b)
    }

    /// Splits a notification that carries several reply frames back to back (open question: whether the
    /// recorder packs list entries). Splits only where another `AA 55` header follows, right after the frame
    /// or after 2 extra bytes, so a frame with trailing bytes stays whole.
    static func split(_ data: Data) -> [Data] {
        let b = [UInt8](data)
        guard b.count >= 4, b[0] == 0xAA, b[1] == 0x55 else { return [data] }
        var out: [Data] = []
        var start = 0
        while start < b.count {
            guard start + 3 < b.count, b[start] == 0xAA, b[start + 1] == 0x55 else {
                out.append(Data(b[start...]))
                break
            }
            let end = start + 3 + Int(b[start + 2])
            if let next = [end, end + 2].first(where: { $0 + 1 < b.count && b[$0] == 0xAA && b[$0 + 1] == 0x55 }) {
                out.append(Data(b[start..<next]))
                start = next
            } else {
                out.append(Data(b[start...]))
                break
            }
        }
        return out
    }

    /// `AA 55 13 05 <name> <size u32 BE>`: one recording in the list.
    static func listEntry(_ r: Reply, family: RecorderFamily, bytesPerSec: Double) -> RecorderFile? {
        guard r.len == 0x13, r.cmd == 0x05, r.bytes.count >= 9 else { return nil }
        let b = r.bytes
        let name = Data(b[4..<(b.count - 4)])
        let size = Int(be32(b, at: b.count - 4))
        let title = String(decoding: name, as: UTF8.self)
        return RecorderFile(
            key: name.map { String(format: "%02x", $0) }.joined(),
            nameBytes: name,
            title: title.trimmingCharacters(in: .controlCharacters),
            size: size,
            durationSec: bytesPerSec > 0 ? (Double(size) / bytesPerSec).rounded(.up) : 0,
            recordedAt: RecorderDates.fromName(title)
        )
    }

    /// End of the list: `AA 55 01 06`, or any `AA 55 xx FE`.
    static func isListEnd(_ r: Reply) -> Bool { (r.len == 0x01 && r.cmd == 0x06) || r.cmd == 0xFE }

    /// Storage replies `AA 55 03 0C|0D <value>`: megabytes, big-endian, 2 or 3 bytes.
    static func megabytes(_ r: Reply) -> Double? {
        let b = r.bytes
        if b.count > 6 { return Double(Int(b[4]) << 16 | Int(b[5]) << 8 | Int(b[6])) }
        if b.count > 5 { return Double(Int(b[4]) << 8 | Int(b[5])) }
        return nil
    }

    /// Firmware reply `AA 55 06 12 <ascii>`; the official app drops the last 2 bytes.
    static func firmware(_ r: Reply) -> String? {
        let b = r.bytes
        guard b.count > 6 else { return nil }
        let s = String(decoding: b[4..<(b.count - 2)], as: UTF8.self)
            .trimmingCharacters(in: .whitespacesAndNewlines.union(.controlCharacters))
        return s.isEmpty ? nil : s
    }
}

// MARK: - esp32 family (name "FOCASE")

enum ESP32 {
    static let header: [UInt8] = [0x6A, 0xA6, 0xFC]
    /// "mtu" 500 and the inter-packet delay (ms, default 5) the official app sends.
    static let mtu: [UInt8] = [0x01, 0xF4]
    static let delay: [UInt8] = [0x00, 0x05]

    static func frame(_ cmd: UInt8, _ payload: [UInt8]) -> Data { Data(header + [cmd] + payload) }

    static func password6(_ s: String) -> [UInt8] {
        let b = Array(s.utf8.prefix(6))
        return b + [UInt8](repeating: 0, count: 6 - b.count)
    }

    /// Login, device info and the list header in one request. Default password 888888.
    static func login(password: String) -> Data { frame(0x01, mtu + delay + password6(password)) }

    /// Ask for up to 20 list pages by index.
    static func listPages(password: String, indices: [Int]) -> Data {
        frame(0x02, mtu + delay + password6(password) + indices.prefix(20).flatMap { be16($0) })
    }

    static func startDownload(fileName: String) -> Data { frame(0x03, [0x01] + mtu + delay + Array(fileName.utf8)) }

    static func requestPackets(fileName: String, indices: [Int]) -> Data {
        let name = Array(fileName.utf8)
        return frame(0x03, [0x02] + mtu + delay + [UInt8(name.count)] + name + indices.prefix(20).flatMap { be16($0) })
    }

    static func delete(file: RecorderFile) -> Data {
        frame(0x04, Array(("/" + file.title + (file.esp32Duration ?? "")).utf8))
    }

    static func setTime(_ date: Date, timeZone: TimeZone = .current) -> Data {
        frame(0x07, Array(RecorderDates.format(date, "yyyyMMddHHmm", timeZone).utf8))
    }

    static func isFrame(_ b: [UInt8], cmd: UInt8? = nil) -> Bool {
        b.count >= 4 && b[0] == 0x6A && b[1] == 0xA6 && b[2] == 0xFC && (cmd == nil || b[3] == cmd)
    }

    struct Login: Equatable {
        var ok: Bool
        var battery: Int
        var freeMB: Double
        var totalMB: Double
        var firmware: String
        var fileCount: Int
        var packageCount: Int
    }

    /// `6A A6 FC 01 <ok> <?> <battery> <free u16> <total u16> <fwLen> <fw> <len2> <skip> <fileCount u16> <packageCount u16>`
    static func parseLogin(_ b: [UInt8]) -> Login? {
        guard isFrame(b, cmd: 0x01), b.count >= 12 else { return nil }
        let ok = b[4] == 1
        let l1 = Int(b[11])
        var i = 12 + l1
        guard b.count > i else { return Login(ok: ok, battery: Int(b[6]), freeMB: Double(be16(b, at: 7)), totalMB: Double(be16(b, at: 9)), firmware: "", fileCount: 0, packageCount: 0) }
        let firmware = String(decoding: b[12..<(12 + l1)], as: UTF8.self)
        let l2 = Int(b[i])
        i += 1 + l2
        let files = b.count >= i + 2 ? be16(b, at: i) : 0
        let packages = b.count >= i + 4 ? be16(b, at: i + 2) : 0
        return Login(ok: ok, battery: Int(b[6]), freeMB: Double(be16(b, at: 7)), totalMB: Double(be16(b, at: 9)),
                     firmware: firmware, fileCount: files, packageCount: packages)
    }

    /// The joined list pages: comma-separated `yyMMddHHmmss` + 5-digit duration.
    static func parseList(_ text: String) -> [RecorderFile] {
        text.split(separator: ",").compactMap { raw in
            let e = raw.trimmingCharacters(in: .whitespacesAndNewlines.union(.controlCharacters))
            guard e.count >= 17 else { return nil }
            let title = String(e.prefix(12))
            let dur = String(e.dropFirst(12))
            return RecorderFile(key: e, nameBytes: Data(title.utf8), title: title, size: nil,
                                durationSec: Double(Int(dur) ?? 0), recordedAt: RecorderDates.fromName("20" + title),
                                esp32Duration: dur)
        }
    }
}

// MARK: - Helpers

func be32(_ v: Int) -> [UInt8] { [UInt8((v >> 24) & 0xFF), UInt8((v >> 16) & 0xFF), UInt8((v >> 8) & 0xFF), UInt8(v & 0xFF)] }
func be16(_ v: Int) -> [UInt8] { [UInt8((v >> 8) & 0xFF), UInt8(v & 0xFF)] }
func be32(_ b: [UInt8], at i: Int) -> UInt32 {
    UInt32(b[i]) << 24 | UInt32(b[i + 1]) << 16 | UInt32(b[i + 2]) << 8 | UInt32(b[i + 3])
}
func be16(_ b: [UInt8], at i: Int) -> Int { Int(b[i]) << 8 | Int(b[i + 1]) }

func hex(_ d: Data, limit: Int = 48) -> String {
    let s = d.prefix(limit).map { String(format: "%02x", $0) }.joined(separator: " ")
    return d.count > limit ? s + " … (\(d.count) B)" : s
}

enum RecorderDates {
    static func format(_ date: Date, _ pattern: String, _ tz: TimeZone = .current) -> String {
        let f = DateFormatter()
        f.locale = Locale(identifier: "en_US_POSIX")
        f.calendar = Calendar(identifier: .gregorian)
        f.timeZone = tz
        f.dateFormat = pattern
        return f.string(from: date)
    }

    /// The recorder names files by its clock. Finds `yyyyMMddHHmmss` (sz) or `20yyMMdd…` digits in the name.
    static func fromName(_ name: String, timeZone: TimeZone = .current) -> Date? {
        let digits = String(name.filter(\.isNumber))
        guard let start = digits.range(of: "20")?.lowerBound else { return nil }
        let tail = String(digits[start...])
        let f = DateFormatter()
        f.locale = Locale(identifier: "en_US_POSIX")
        f.calendar = Calendar(identifier: .gregorian)
        f.timeZone = timeZone
        for pattern in ["yyyyMMddHHmmss", "yyyyMMddHHmm", "yyyyMMdd"] where tail.count >= pattern.count {
            f.dateFormat = pattern
            if let d = f.date(from: String(tail.prefix(pattern.count))),
               d > Date(timeIntervalSince1970: 1_577_836_800), d < Date().addingTimeInterval(86_400) {
                return d
            }
        }
        return nil
    }
}

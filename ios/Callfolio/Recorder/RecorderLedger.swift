import Foundation

/// What Callfolio knows about each recording on a recorder. Kept in Application Support/Recorder/ledger.json,
/// so a recording is downloaded once even if its call is deleted in Callfolio.
struct RecorderLedger: Codable {
    enum State: String, Codable {
        /// On the recorder, not downloaded yet.
        case new
        /// Was on the recorder before pairing and the user chose "only new ones".
        case skipped
        /// Downloaded and decoded, handed to the pipeline as a call.
        case imported
        /// Downloaded, but Callfolio can't decode the audio format. The raw file is kept.
        case undecodable
        /// Callfolio deleted it from the recorder after the retention period.
        case deleted
    }

    struct Entry: Codable, Equatable {
        var key: String
        var title: String
        var size: Int?
        var firstSeen: Date
        var recordedAt: Date?
        var state: State
        var callId: UUID?
        var decodedSeconds: Double?
        var format: String?
        var note: String?
        var downloadedAt: Date?
        var deletedAt: Date?
        var failures: Int = 0
    }

    var entries: [String: Entry] = [:]

    subscript(key: String) -> Entry? {
        get { entries[key] }
        set { entries[key] = newValue }
    }

    /// Adds files seen for the first time. Returns the new ones.
    @discardableResult
    mutating func see(_ files: [RecorderFile], now: Date = .now, as state: State = .new) -> [RecorderFile] {
        var added: [RecorderFile] = []
        for f in files where entries[f.key] == nil {
            entries[f.key] = Entry(key: f.key, title: f.title, size: f.size, firstSeen: now, recordedAt: f.recordedAt, state: state)
            added.append(f)
        }
        return added
    }

    /// Files to download now, newest first.
    func toDownload(_ files: [RecorderFile]) -> [RecorderFile] {
        files.filter { entries[$0.key]?.state == .new }
            .sorted { ($0.recordedAt ?? .distantPast) > ($1.recordedAt ?? .distantPast) }
    }

    /// Recordings to delete from the recorder: only ones Callfolio downloaded, decoded and handed on,
    /// recorded (or first seen) more than `keepDays` ago. Never anything else.
    func toDelete(_ files: [RecorderFile], keepDays: Int, now: Date = .now) -> [RecorderFile] {
        guard keepDays > 0 else { return [] }
        let cutoff = now.addingTimeInterval(-Double(keepDays) * 86_400)
        return files.filter { f in
            guard let e = entries[f.key], e.state == .imported, (e.decodedSeconds ?? 0) > 0 else { return false }
            return (e.recordedAt ?? e.firstSeen) < cutoff && e.firstSeen < cutoff
        }
    }

    // MARK: Storage

    static var directory: URL {
        let dir = FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask)[0]
            .appendingPathComponent("Recorder", isDirectory: true)
        try? FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        return dir
    }

    static func url(for recorder: String) -> URL {
        directory.appendingPathComponent("ledger-\(recorder).json")
    }

    static func load(recorder: String) -> RecorderLedger {
        guard let data = try? Data(contentsOf: url(for: recorder)),
              let l = try? JSONDecoder().decode(RecorderLedger.self, from: data) else { return RecorderLedger() }
        return l
    }

    func save(recorder: String) {
        guard let data = try? JSONEncoder().encode(self) else { return }
        try? data.write(to: Self.url(for: recorder), options: .atomic)
    }

    /// Where a download in progress (or an undecodable original) is kept.
    static func rawURL(recorder: String, key: String) -> URL {
        let dir = directory.appendingPathComponent(recorder, isDirectory: true)
        try? FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        let safe = key.replacingOccurrences(of: "/", with: "_")
        return dir.appendingPathComponent("\(safe).raw")
    }
}

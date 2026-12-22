import Foundation

/// Spots a recording in progress from successive lists of the recorder's files. The recorder has no
/// "recording now" command (docs/PROTOCOL.md), but the file it is writing grows from one list to the next.
struct RecordingDetector {
    struct Live: Equatable {
        var key: String
        var title: String
        var startedAt: Date
        var lastGrowth: Date
    }

    enum Event: Equatable {
        case started(Live)
        case ended(Live)
    }

    private(set) var live: Live?
    /// Seconds without growth before a recording counts as finished. Longer than the time between lists.
    var quiet: TimeInterval = 8
    private var last: [String: Double] = [:]
    private var primed = false

    /// Forget everything (after a disconnect): the next list only sets the baseline.
    mutating func reset() {
        last = [:]
        primed = false
        live = nil
    }

    /// Feed one list. Returns what changed, if anything.
    mutating func update(_ files: [RecorderFile], at now: Date = .now) -> Event? {
        let current = Dictionary(files.map { ($0.key, Self.measure($0)) }, uniquingKeysWith: { max($0, $1) })
        defer {
            last = current
            primed = true
        }
        // The first list after connecting has nothing to compare with.
        guard primed else { return nil }

        // Grew since the last list, or appeared since it (a recording that started in between).
        let grown = files.filter { f in
            guard let old = last[f.key] else { return true }
            return (current[f.key] ?? 0) > old
        }
        if let g = grown.max(by: { Self.order($0) < Self.order($1) }) {
            if var l = live, l.key == g.key {
                l.lastGrowth = now
                live = l
                return nil
            }
            let l = Live(key: g.key, title: g.title, startedAt: Self.startTime(g, now: now), lastGrowth: now)
            live = l
            return .started(l)
        }
        if let l = live, current[l.key] == nil || now.timeIntervalSince(l.lastGrowth) >= quiet {
            live = nil
            return .ended(l)
        }
        return nil
    }

    /// Size in bytes when the list gives one (55 AA), else the listed seconds (esp32).
    static func measure(_ f: RecorderFile) -> Double {
        f.size.map(Double.init) ?? f.durationSec
    }

    private static func order(_ f: RecorderFile) -> Date {
        f.recordedAt ?? .distantPast
    }

    /// When the recording started: the time in its file name (Callfolio sets the recorder's clock on every sync),
    /// unless that is far from what its length says, as with a recorder whose clock was never set.
    static func startTime(_ f: RecorderFile, now: Date) -> Date {
        let bySize = f.durationSec > 0 ? now.addingTimeInterval(-f.durationSec) : now
        if let named = f.recordedAt, named <= now.addingTimeInterval(60), abs(named.timeIntervalSince(bySize)) < 300 {
            return min(named, now)
        }
        return bySize
    }
}

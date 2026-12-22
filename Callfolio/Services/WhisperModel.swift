import Foundation
import UIKit

/// The speech models Callfolio can run on the phone. Each is pinned to one exact revision on Hugging Face,
/// so what gets downloaded is what was reviewed, even if the repository changes later.
enum WhisperModel: String, CaseIterable, Identifiable {
    case small, turbo, hebrew
    var id: String { rawValue }

    var name: String {
        switch self {
        case .small: return "Small"
        case .turbo: return "Large v3 Turbo"
        case .hebrew: return "Hebrew (ivrit.ai)"
        }
    }
    var detail: String {
        switch self {
        case .small: return "Fastest and lightest. Fine for clear English."
        case .turbo: return "The best all-round choice, about 100 languages."
        case .hebrew: return "Large v3 Turbo trained on Hebrew by ivrit.ai."
        }
    }
    var megabytes: Int {
        switch self {
        case .small: return 217
        case .turbo: return 627
        case .hebrew: return 900
        }
    }
    /// A model trained for one language is told to expect it.
    var fixedLanguage: String? { self == .hebrew ? "he" : nil }

    fileprivate var repo: String {
        self == .hebrew ? "eranshir/ivrit-ai-whisper-large-v3-turbo-coreml-int8" : "argmaxinc/whisperkit-coreml"
    }
    fileprivate var revision: String {
        self == .hebrew ? "569118ac51ac2d85cb90f88e6f798058f74b3fa4" : "0f63a7800b00dd0226abd051b906c246e1907482"
    }
    /// Folder inside the repository; empty: the repository is the model.
    fileprivate var path: String {
        switch self {
        case .small: return "openai_whisper-small_216MB"
        case .turbo: return "openai_whisper-large-v3-v20240930_626MB"
        case .hebrew: return ""
        }
    }

    static var root: URL {
        FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask)[0].appendingPathComponent("Whisper", isDirectory: true)
    }
    var folder: URL { Self.root.appendingPathComponent(rawValue, isDirectory: true) }
    /// Moved into place only when every file has arrived, so a folder that exists is complete.
    var isDownloaded: Bool { FileManager.default.fileExists(atPath: folder.path) }
}

/// Downloads and deletes speech models, for Settings.
@MainActor
final class WhisperStore: ObservableObject {
    static let shared = WhisperStore()
    @Published private(set) var downloading: WhisperModel?
    @Published private(set) var fraction = 0.0
    @Published private(set) var error: String?
    private var task: Task<Void, Never>?

    func download(_ model: WhisperModel) {
        guard downloading == nil else { return }
        downloading = model
        fraction = 0
        error = nil
        UIApplication.shared.isIdleTimerDisabled = true
        task = Task {
            do { try await fetch(model) } catch {
                if !Task.isCancelled { self.error = "The download stopped: \(error.localizedDescription) Tap Download to go on." }
            }
            UIApplication.shared.isIdleTimerDisabled = false
            downloading = nil
        }
    }

    func cancel() { task?.cancel() }

    func delete(_ model: WhisperModel) {
        try? FileManager.default.removeItem(at: model.folder)
        objectWillChange.send()
    }

    private struct Entry: Decodable { var type: String; var path: String; var size: Int? }

    private func fetch(_ model: WhisperModel) async throws {
        let fm = FileManager.default
        let host = "https://huggingface.co"
        let sub = model.path.isEmpty ? "" : "/\(model.path)"
        let list = URLRequest(url: URL(string: "\(host)/api/models/\(model.repo)/tree/\(model.revision)\(sub)?recursive=true")!)
        let entries = try JSONDecoder().decode([Entry].self, from: try await HTTP.send(list, service: "Hugging Face"))
            .filter { $0.type == "file" && ($0.path.contains(".mlmodelc/") || $0.path.hasSuffix(".json")) && !$0.path.contains("..") }
        let total = entries.reduce(0) { $0 + ($1.size ?? 0) }
        guard total > 0 else { throw APIError.badResponse("Hugging Face") }

        // Files that already arrived stay in the partial folder, so a stopped download goes on from there.
        let partial = WhisperModel.root.appendingPathComponent("\(model.rawValue).partial", isDirectory: true)
        try fm.createDirectory(at: partial, withIntermediateDirectories: true)
        var root = WhisperModel.root
        var skipBackup = URLResourceValues()
        skipBackup.isExcludedFromBackup = true
        try? root.setResourceValues(skipBackup)

        var done = 0
        for e in entries {
            try Task.checkCancellation()
            let name = model.path.isEmpty ? e.path : String(e.path.dropFirst(model.path.count + 1))
            let dest = partial.appendingPathComponent(name)
            let size = e.size ?? 0
            if (try? fm.attributesOfItem(atPath: dest.path)[.size] as? Int) != size {
                try fm.createDirectory(at: dest.deletingLastPathComponent(), withIntermediateDirectories: true)
                let before = done
                let url = URL(string: "\(host)/\(model.repo)/resolve/\(model.revision)/\(e.path)")!
                let meter = Meter { bytes in Task { @MainActor in self.fraction = Double(before + bytes) / Double(total) } }
                let (tmp, resp) = try await HTTP.session.download(from: url, delegate: meter)
                guard (resp as? HTTPURLResponse)?.statusCode == 200 else { throw APIError.badResponse("Hugging Face") }
                try? fm.removeItem(at: dest)
                try fm.moveItem(at: tmp, to: dest)
                guard (try? fm.attributesOfItem(atPath: dest.path)[.size] as? Int) == size else {
                    try? fm.removeItem(at: dest)
                    throw APIError.failed("a file arrived incomplete.")
                }
            }
            done += size
            fraction = Double(done) / Double(total)
        }
        try? fm.removeItem(at: model.folder)
        try fm.moveItem(at: partial, to: model.folder)
    }

    private final class Meter: NSObject, URLSessionDownloadDelegate, @unchecked Sendable {
        let report: @Sendable (Int) -> Void
        private var progress: NSKeyValueObservation?
        init(_ report: @escaping @Sendable (Int) -> Void) { self.report = report }
        func urlSession(_ session: URLSession, didCreateTask task: URLSessionTask) {
            progress = task.progress.observe(\.completedUnitCount) { [report] p, _ in report(Int(p.completedUnitCount)) }
        }
        func urlSession(_ session: URLSession, downloadTask: URLSessionDownloadTask, didFinishDownloadingTo location: URL) {}
    }
}

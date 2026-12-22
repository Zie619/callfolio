import Foundation
import SwiftData

enum CallStatus: String, Codable, CaseIterable {
    case imported, transcribing, translating, summarizing, writing, saved, skipped, failed

    var isWorking: Bool { [.imported, .transcribing, .translating, .summarizing, .writing].contains(self) }
}

@Model
final class Call {
    @Attribute(.unique) var id: UUID
    /// When the conversation happened (file date or recording start).
    var recordedAt: Date
    var importedAt: Date
    /// "import", "record" or "recorder".
    var source: String
    var originalFilename: String
    /// File name inside the audio folder. Nil once the audio has expired and been deleted.
    var audioFilename: String?
    var durationSec: Double
    var statusRaw: String
    var stepDetail: String
    var errorMessage: String?
    /// Recipe chosen by the user; nil: the model picks.
    var recipeId: String?
    var title: String?
    var language: String?
    var transcriptData: Data?
    var summaryData: Data?
    /// Where the note is: its path in the notes folder, or in Google Drive.
    var notePath: String?
    /// SHA-256 of the note as it was written. When the file no longer matches, the user has edited it.
    var noteHash: String?
    /// Set when the note is in Google Drive.
    var driveFileId: String?
    var driveLink: String?
    var savedAt: Date?
    var skipReason: String?
    /// Set when the user overrides the model's "not worth saving" decision.
    var forceSave: Bool
    /// Soniox job and file ids, kept so an interrupted transcription resumes instead of uploading again.
    var remoteJobId: String?
    var remoteFileId: String?

    init(recordedAt: Date, source: String, originalFilename: String, audioFilename: String?, durationSec: Double) {
        self.id = UUID()
        self.recordedAt = recordedAt
        self.importedAt = .now
        self.source = source
        self.originalFilename = originalFilename
        self.audioFilename = audioFilename
        self.durationSec = durationSec
        self.statusRaw = CallStatus.imported.rawValue
        self.stepDetail = ""
        self.forceSave = false
    }

    var status: CallStatus {
        get { CallStatus(rawValue: statusRaw) ?? .failed }
        set { statusRaw = newValue.rawValue }
    }

    var transcript: Transcript? {
        get { transcriptData.flatMap { try? JSONDecoder().decode(Transcript.self, from: $0) } }
        set { transcriptData = newValue.flatMap { try? JSONEncoder().encode($0) } }
    }

    var summary: CallSummary? {
        get { summaryData.flatMap { try? JSONDecoder().decode(CallSummary.self, from: $0) } }
        set { summaryData = newValue.flatMap { try? JSONEncoder().encode($0) } }
    }

    var audioURL: URL? {
        audioFilename.map { AudioStore.directory.appendingPathComponent($0) }
    }

    var displayTitle: String {
        if let title, !title.isEmpty { return title }
        let f = DateFormatter()
        f.dateFormat = "HH:mm"
        switch source {
        case "record": return "Recording \(f.string(from: recordedAt))"
        case "recorder": return "Call \(f.string(from: recordedAt))"
        default: return (originalFilename as NSString).deletingPathExtension
        }
    }
}

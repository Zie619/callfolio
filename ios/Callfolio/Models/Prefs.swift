import Foundation
import Security

/// UserDefaults keys shared by views (@AppStorage) and services.
enum PrefKey {
    static let userName = "userName"
    static let vocabulary = "vocabulary"            // one term per line
    static let letModelSkip = "letModelSkip"
    static let provider = "provider"                // Provider.rawValue: who writes the notes
    static let transcriber = "transcriber"          // "whisper" (on the phone) | "soniox"
    static let whisperModel = "whisperModel"        // WhisperModel.rawValue
    static let spokenLanguage = "spokenLanguage"    // "auto" or a two-letter code
    static let noteLanguage = "noteLanguage"        // "same" as the call | "en"
    static let extraFrontmatter = "extraFrontmatter" // YAML lines added to every note
    static let openInObsidian = "openInObsidian"
    static let destination = "destination"          // Destination.rawValue: where notes are saved
    static let callsFolder = "callsFolder"          // subfolder for the notes, default "Calls"
    static let sortByRecipe = "sortByRecipe"        // put notes in <folder>/<recipe folder>
    static let folderName = "folderName"            // the picked folder; none: the app's own
    static let folderBookmark = "folderBookmark"
    static let obsidianStyle = "obsidianStyle"      // properties and callouts, for Obsidian
    static let driveAsDoc = "driveAsDoc"            // Google Doc, or a Markdown file
    static let driveFolderId = "driveFolderId"
    static let keepAudioDays = "keepAudioDays"
    static let summaryEffort = "summaryEffort"      // "medium" | "high"
    static let appearance = "appearance"            // "dark" | "light" | "system"
    static let recorderPaired = "recorderPaired"    // JSON of RecorderSync.Paired
    static let recorderLastSync = "recorderLastSync"
    static let recorderOfflineSince = "recorderOfflineSince"  // the recorder dropped Bluetooth to record, at this time
    static let recorderAutoSync = "recorderAutoSync"
    static let recorderCleanup = "recorderCleanup"  // delete saved recordings from the recorder after keepAudioDays
    static let recorderPassword = "recorderPassword"
    static let recorderLiveStatus = "recorderLiveStatus"  // recorder status on the Lock Screen / Dynamic Island
}

/// Where finished notes go.
enum Destination: String {
    case folder, drive
}

/// How a note is written down.
enum NoteStyle {
    /// Properties at the top and callouts, which Obsidian understands.
    case obsidian
    /// Markdown any app can read.
    case plain
    /// Markdown that turns into a clean document: no diagram source, no checkbox brackets.
    case document
}

enum Prefs {
    private static var d: UserDefaults { .standard }

    static func registerDefaults() {
        d.register(defaults: [
            PrefKey.userName: "",
            PrefKey.vocabulary: "",
            PrefKey.provider: Provider.claude.rawValue,
            PrefKey.transcriber: "whisper",
            PrefKey.whisperModel: WhisperModel.turbo.rawValue,
            PrefKey.spokenLanguage: "auto",
            PrefKey.noteLanguage: "same",
            PrefKey.extraFrontmatter: "",
            PrefKey.appearance: "dark",
            PrefKey.letModelSkip: true,
            PrefKey.openInObsidian: false,
            PrefKey.destination: Destination.folder.rawValue,
            PrefKey.driveAsDoc: true,
            PrefKey.callsFolder: "Calls",
            PrefKey.sortByRecipe: false,
            PrefKey.keepAudioDays: 30,
            PrefKey.summaryEffort: "high",
            PrefKey.recorderAutoSync: true,
            PrefKey.recorderCleanup: false,
            PrefKey.recorderPassword: "888888",
            PrefKey.recorderLiveStatus: true,
        ])
    }

    static var userName: String { (d.string(forKey: PrefKey.userName) ?? "").trimmingCharacters(in: .whitespaces) }
    static var vocabulary: [String] {
        (d.string(forKey: PrefKey.vocabulary) ?? "")
            .split(whereSeparator: \.isNewline)
            .map { $0.trimmingCharacters(in: .whitespaces) }
            .filter { !$0.isEmpty }
    }
    static var letModelSkip: Bool { d.bool(forKey: PrefKey.letModelSkip) }
    static var useWhisper: Bool { (d.string(forKey: PrefKey.transcriber) ?? "whisper") != "soniox" }
    static var whisperModel: WhisperModel { WhisperModel(rawValue: d.string(forKey: PrefKey.whisperModel) ?? "") ?? .turbo }
    /// nil: let the transcriber work it out.
    static var spokenLanguage: String? {
        let v = d.string(forKey: PrefKey.spokenLanguage) ?? "auto"
        return v == "auto" || v.isEmpty ? nil : v
    }
    static var notesInEnglish: Bool { d.string(forKey: PrefKey.noteLanguage) == "en" }
    /// Lines like "status: unread". Anything that could end the note's header early is dropped.
    static var extraFrontmatter: [String] {
        (d.string(forKey: PrefKey.extraFrontmatter) ?? "").split(whereSeparator: \.isNewline).map(String.init)
            .filter { !$0.trimmingCharacters(in: .whitespaces).isEmpty && !$0.hasPrefix("---") }
    }
    static var openInObsidian: Bool { d.bool(forKey: PrefKey.openInObsidian) }
    static var callsFolder: String {
        let v = (d.string(forKey: PrefKey.callsFolder) ?? "").trimmingCharacters(in: CharacterSet(charactersIn: "/ "))
        return v.isEmpty ? "Calls" : v
    }
    static var sortByRecipe: Bool { d.bool(forKey: PrefKey.sortByRecipe) }
    static var folderName: String? { d.string(forKey: PrefKey.folderName) }
    static var destination: Destination { Destination(rawValue: d.string(forKey: PrefKey.destination) ?? "") ?? .folder }
    static var noteStyle: NoteStyle {
        switch destination {
        case .folder: return d.bool(forKey: PrefKey.obsidianStyle) ? .obsidian : .plain
        case .drive: return d.bool(forKey: PrefKey.driveAsDoc) ? .document : .plain
        }
    }
    static var keepAudioDays: Int { max(1, d.integer(forKey: PrefKey.keepAudioDays)) }
    static var summaryEffort: String { d.string(forKey: PrefKey.summaryEffort) ?? "high" }
    static var recorderAutoSync: Bool { d.bool(forKey: PrefKey.recorderAutoSync) }
    static var recorderCleanup: Bool { d.bool(forKey: PrefKey.recorderCleanup) }
    static var recorderLiveStatus: Bool { d.bool(forKey: PrefKey.recorderLiveStatus) }
    static var recorderPassword: String {
        let v = (d.string(forKey: PrefKey.recorderPassword) ?? "").trimmingCharacters(in: .whitespaces)
        return v.isEmpty ? "888888" : v
    }
}

/// API keys live in the iOS Keychain, never in UserDefaults, files or the app itself.
/// One entry per service: a Provider's rawValue, or "soniox".
enum Keychain {
    static let soniox = "soniox"
    private static var service: String { (Bundle.main.bundleIdentifier ?? "callfolio") + ".keys" }

    static func get(_ account: String) -> String? {
        let q: [String: Any] = [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: service,
            kSecAttrAccount as String: account,
            kSecReturnData as String: true,
            kSecMatchLimit as String: kSecMatchLimitOne,
        ]
        var out: CFTypeRef?
        guard SecItemCopyMatching(q as CFDictionary, &out) == errSecSuccess, let data = out as? Data else { return nil }
        let s = String(data: data, encoding: .utf8)?.trimmingCharacters(in: .whitespacesAndNewlines)
        return (s?.isEmpty ?? true) ? nil : s
    }

    /// Stores (or removes, when empty) a key. Returns false if iOS refused to store it.
    @discardableResult
    static func set(_ value: String?, for account: String) -> Bool {
        let base: [String: Any] = [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: service,
            kSecAttrAccount as String: account,
        ]
        SecItemDelete(base as CFDictionary)
        guard let value = value?.trimmingCharacters(in: .whitespacesAndNewlines), !value.isEmpty else { return true }
        var add = base
        add[kSecValueData as String] = Data(value.utf8)
        // This device only: the key is not in backups and does not sync to other devices.
        add[kSecAttrAccessible as String] = kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly
        return SecItemAdd(add as CFDictionary, nil) == errSecSuccess
    }

    static func has(_ account: String) -> Bool { get(account) != nil }
}

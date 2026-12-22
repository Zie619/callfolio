import Foundation
import UIKit

/// Saves notes as files in a folder: the app's own folder in Files, or any folder the user picked once in
/// Settings (iCloud Drive, an Obsidian vault…). iOS keeps access to a picked folder through a bookmark.
enum NoteFolder {
    enum FolderError: LocalizedError {
        case noAccess
        var errorDescription: String? { "Callfolio lost access to your notes folder. Pick it again in Settings." }
    }

    static var isPicked: Bool { UserDefaults.standard.data(forKey: PrefKey.folderBookmark) != nil }
    /// What to call the folder on screen.
    static var name: String { Prefs.folderName ?? "Files › Callfolio" }

    /// The app's Documents folder. Files shows it as On My iPhone › Callfolio.
    static var own: URL { FileManager.default.urls(for: .documentDirectory, in: .userDomainMask)[0] }

    /// Saves access to a folder picked with the system folder picker. An Obsidian vault turns on Obsidian's formatting.
    static func remember(_ url: URL) throws {
        let scoped = url.startAccessingSecurityScopedResource()
        defer { if scoped { url.stopAccessingSecurityScopedResource() } }
        let data = try url.bookmarkData(options: .minimalBookmark, includingResourceValuesForKeys: nil, relativeTo: nil)
        let d = UserDefaults.standard
        d.set(data, forKey: PrefKey.folderBookmark)
        d.set(url.lastPathComponent, forKey: PrefKey.folderName)
        d.set(isObsidianVault(url), forKey: PrefKey.obsidianStyle)
    }

    static func isObsidianVault(_ url: URL) -> Bool {
        FileManager.default.fileExists(atPath: url.appendingPathComponent(".obsidian").path)
    }

    /// Back to the app's own folder.
    static func forget() {
        for key in [PrefKey.folderBookmark, PrefKey.folderName, PrefKey.obsidianStyle] { UserDefaults.standard.removeObject(forKey: key) }
    }

    private static func resolve() throws -> URL {
        guard let data = UserDefaults.standard.data(forKey: PrefKey.folderBookmark) else { return own }
        var stale = false
        guard let url = try? URL(resolvingBookmarkData: data, options: [], relativeTo: nil, bookmarkDataIsStale: &stale) else {
            throw FolderError.noAccess
        }
        if stale, let fresh = try? url.bookmarkData(options: .minimalBookmark, includingResourceValuesForKeys: nil, relativeTo: nil) {
            UserDefaults.standard.set(fresh, forKey: PrefKey.folderBookmark)
        }
        return url
    }

    /// Writes the note and returns its path inside the folder, e.g. "Calls/Interviews/2026-01-31 1430 Title.md".
    /// `previousPath` is the note written for this call before (it gets replaced).
    static func write(markdown: String, folder: String, baseName: String, previousPath: String?) throws -> String {
        let root = try resolve()
        let scoped = root.startAccessingSecurityScopedResource()
        guard scoped || !isPicked else { throw FolderError.noAccess }
        defer { if scoped { root.stopAccessingSecurityScopedResource() } }
        return try write(markdown: markdown, root: root, folder: folder, baseName: baseName, previousPath: previousPath)
    }

    static func write(markdown: String, root: URL, folder: String, baseName: String, previousPath: String?) throws -> String {
        let fm = FileManager.default
        let dir = folder.split(separator: "/").reduce(root) { $0.appendingPathComponent(String($1), isDirectory: true) }
        try fm.createDirectory(at: dir, withIntermediateDirectories: true)

        var relPath = "\(folder)/\(baseName).md"
        var target = dir.appendingPathComponent("\(baseName).md")
        if relPath != previousPath {
            var n = 2
            while fm.fileExists(atPath: target.path) {
                relPath = "\(folder)/\(baseName) \(n).md"
                target = dir.appendingPathComponent("\(baseName) \(n).md")
                n += 1
            }
        }

        var coordError: NSError?
        var writeError: Error?
        NSFileCoordinator().coordinate(writingItemAt: target, options: .forReplacing, error: &coordError) { url in
            do { try Data(markdown.utf8).write(to: url) } catch { writeError = error }
        }
        if let e = coordError ?? writeError { throw e }

        // The call moved (new title or recipe): remove the old note so there is one copy.
        if let previousPath, previousPath != relPath {
            let old = root.appendingPathComponent(previousPath)
            NSFileCoordinator().coordinate(writingItemAt: old, options: .forDeleting, error: nil) { url in
                try? fm.removeItem(at: url)
            }
        }
        return relPath
    }

    /// obsidian://open?vault=…&file=… (opening Obsidian also lets Obsidian Sync upload the note).
    static func obsidianURL(for relPath: String) -> URL? {
        guard let vault = Prefs.folderName else { return nil }
        let allowed = CharacterSet.alphanumerics.union(CharacterSet(charactersIn: "-._~"))
        let file = relPath.hasSuffix(".md") ? String(relPath.dropLast(3)) : relPath
        guard let v = vault.addingPercentEncoding(withAllowedCharacters: allowed),
              let f = file.addingPercentEncoding(withAllowedCharacters: allowed) else { return nil }
        return URL(string: "obsidian://open?vault=\(v)&file=\(f)")
    }

    @MainActor
    static func openInObsidian(_ relPath: String) {
        guard let url = obsidianURL(for: relPath) else { return }
        UIApplication.shared.open(url)
    }
}

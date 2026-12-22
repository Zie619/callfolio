import SwiftData
import XCTest
@testable import Callfolio

/// Where notes go and what they look like there.
@MainActor
final class SavingTests: XCTestCase {
    typealias Stub = ProviderWireTests.Stub
    private var realSession: URLSession!
    private var root: URL!

    override func setUp() async throws {
        realSession = HTTP.session
        let c = URLSessionConfiguration.ephemeral
        c.protocolClasses = [Stub.self]
        HTTP.session = URLSession(configuration: c)
        Stub.answers = []
        Stub.seen = []
        UserDefaults.standard.removeObject(forKey: PrefKey.driveFolderId)
        root = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        try FileManager.default.createDirectory(at: root, withIntermediateDirectories: true)
    }
    override func tearDown() async throws {
        HTTP.session = realSession
        UserDefaults.standard.removeObject(forKey: PrefKey.driveFolderId)
        try? FileManager.default.removeItem(at: root)
    }

    // MARK: Folder

    func testANoteTheUserEditedIsKept() throws {
        func write(_ text: String, _ name: String, _ previous: String?, _ was: String) throws -> String {
            try NoteFolder.write(markdown: text, root: root, folder: "Calls", baseName: name, previousPath: previous, previousHash: NoteFolder.hash(Data(was.utf8)))
        }
        func read(_ path: String) -> String? { try? String(contentsOf: root.appendingPathComponent(path), encoding: .utf8) }
        let first = try write("one", "Note", nil, "")
        try "one, and my own line".write(to: root.appendingPathComponent(first), atomically: true, encoding: .utf8)

        let second = try write("two", "Note", first, "one")
        XCTAssertEqual(second, "Calls/Note 2.md")
        XCTAssertEqual(read(first), "one, and my own line")
        XCTAssertEqual(try write("three", "Note", second, "two"), second, "a note with a number keeps its place")

        try "three, edited".write(to: root.appendingPathComponent(second), atomically: true, encoding: .utf8)
        XCTAssertEqual(try write("four", "New title", second, "three"), "Calls/New title.md")
        XCTAssertEqual(read(second), "three, edited", "an edited note is not deleted when the title changes")

        // Renamed or deleted by the user: saving still works.
        try FileManager.default.removeItem(at: root.appendingPathComponent("Calls/New title.md"))
        XCTAssertEqual(try write("five", "New title", "Calls/New title.md", "four"), "Calls/New title.md")
    }

    @MainActor
    func testAudioWithoutATranscriptIsNeverExpired() throws {
        let container = try ModelContainer(for: Call.self, configurations: ModelConfiguration(isStoredInMemoryOnly: true))
        let context = ModelContext(container)
        func old(_ name: String) -> Call {
            let c = Call(recordedAt: .distantPast, source: "import", originalFilename: name, audioFilename: "\(name).m4a", durationSec: 60)
            c.importedAt = .now.addingTimeInterval(-86_400 * 400)
            c.status = .failed
            context.insert(c)
            return c
        }
        let waiting = old("waiting"), done = old("done")
        done.transcript = Transcript(provider: "whisper", segments: [], hasSpeakers: false, language: "en")
        AudioStore.deleteExpiredAudio(context: context)
        XCTAssertNotNil(waiting.audioFilename)
        XCTAssertNil(done.audioFilename)
    }

    func testWritesRenamesAndNeverOverwritesAnotherNote() throws {
        func write(_ text: String, _ name: String, _ previous: String?) throws -> String {
            // The note on disk is as it was written: the user has not edited it.
            let hash = previous.flatMap { try? Data(contentsOf: root.appendingPathComponent($0)) }.map(NoteFolder.hash)
            return try NoteFolder.write(markdown: text, root: root, folder: "Calls/Meetings", baseName: name, previousPath: previous, previousHash: hash)
        }
        func read(_ path: String) -> String? { try? String(contentsOf: root.appendingPathComponent(path), encoding: .utf8) }
        let a = try write("one", "Note", nil)
        XCTAssertEqual(a, "Calls/Meetings/Note.md")
        XCTAssertEqual(try write("other call", "Note", nil), "Calls/Meetings/Note 2.md")
        XCTAssertEqual(read(a), "one")
        XCTAssertEqual(try write("one again", "Note", a), a)
        XCTAssertEqual(read(a), "one again")
        let b = try write("renamed", "New title", a)
        XCTAssertEqual(read(b), "renamed")
        XCTAssertNil(read(a))
    }

    func testObsidianVaultIsRecognised() throws {
        XCTAssertFalse(NoteFolder.isObsidianVault(root))
        try FileManager.default.createDirectory(at: root.appendingPathComponent(".obsidian"), withIntermediateDirectories: true)
        XCTAssertTrue(NoteFolder.isObsidianVault(root))
    }

    // MARK: Styles

    private func note(_ style: NoteStyle) -> String {
        let call = Call(recordedAt: Date(timeIntervalSince1970: 1_700_000_000), source: "record", originalFilename: "x", audioFilename: nil, durationSec: 90)
        let s = CallSummary(title: "Title", language: "en", recipe_id: "meeting", tldr: "Short.",
                            sections: [.init(heading: "Decisions", body_markdown: "- Yes")], tasks: [.init(text: "Do it", owner: "Me", due: "2026-01-31")],
                            speakers: [.init(label: "1", name: "Dana")], diagram_mermaid: "flowchart TD\n A-->B", tags: ["x"], save: .init(should_save: true, reason: ""))
        let t = Transcript(provider: "whisper", segments: [.init(id: 0, speaker: "1", startMs: 0, endMs: 900, text: "Hello")], hasSpeakers: true, language: "en")
        return NoteBuilder.markdown(call: call, summary: s, transcript: t, recipe: nil, style: style)
    }

    func testObsidianStyle() {
        let n = note(.obsidian)
        XCTAssertTrue(n.hasPrefix("---\nsummary: \"Short.\""))
        for part in ["> [!summary] TL;DR", "## Decisions", "- [ ] Do it — Me 📅 2026-01-31", "```mermaid", "> [!quote]- Full transcript", "> `00:00` **Dana:** Hello"] {
            XCTAssertTrue(n.contains(part), part)
        }
    }

    func testPlainStylesHaveNothingOnlyObsidianReads() {
        let plain = note(.plain), document = note(.document)
        for n in [plain, document] {
            XCTAssertTrue(n.hasPrefix("# Title\n"))
            XCTAssertFalse(n.contains("[!"))
            XCTAssertFalse(n.contains("callfolio_id"))
            XCTAssertTrue(n.contains("## Full transcript"))
            XCTAssertTrue(n.contains("**Dana:** Hello"))
        }
        XCTAssertTrue(plain.contains("- [ ] Do it — Me (2026-01-31)"))
        XCTAssertTrue(plain.contains("```mermaid"))
        XCTAssertTrue(document.contains("- Do it — Me (2026-01-31)"))
        XCTAssertFalse(document.contains("mermaid"))
    }

    // MARK: Google Drive

    private func save(_ previous: String? = nil, asDoc: Bool = true, folder: String = "Calls") async throws -> GoogleDrive.Saved {
        try await GoogleDrive.shared.save(markdown: "# Hi", name: "Note", folder: folder, asDoc: asDoc, previousId: previous, token: "t")
    }

    func testDriveMakesFoldersThenADoc() async throws {
        Stub.answers = [(200, #"{"files":[]}"#), (200, #"{"id":"top"}"#), (200, #"{"files":[{"id":"calls"}]}"#), (200, #"{"id":"note","webViewLink":"https://docs.google.com/x"}"#)]
        let saved = try await save()
        XCTAssertEqual(saved.id, "note")
        XCTAssertEqual(saved.link, "https://docs.google.com/x")
        XCTAssertEqual(Stub.seen.map(\.method), ["GET", "POST", "GET", "POST"])
        XCTAssertEqual(Stub.seen[1].body["name"] as? String, "Callfolio")
        XCTAssertTrue(Stub.seen[2].url.contains("top"))
        XCTAssertTrue(Stub.seen[3].url.hasPrefix("https://www.googleapis.com/upload/drive/v3/files?uploadType=multipart"))
        XCTAssertTrue(Stub.seen[3].text.contains("application\\/vnd.google-apps.document"))
        XCTAssertTrue(Stub.seen[3].text.contains("Content-Type: text/markdown; charset=UTF-8\r\n\r\n# Hi\r\n--"))
        XCTAssertTrue(Stub.seen.allSatisfy { $0.headers["Authorization"] == "Bearer t" })
        XCTAssertEqual(UserDefaults.standard.string(forKey: PrefKey.driveFolderId), "top")
    }

    func testDriveReplacesTheSameNote() async throws {
        Stub.answers = [(200, #"{"id":"note","trashed":false}"#)]
        let saved = try await save("note", asDoc: false)
        XCTAssertEqual(saved.id, "note")
        XCTAssertEqual(Stub.seen.map(\.method), ["PATCH"])
        XCTAssertTrue(Stub.seen[0].text.contains("Note.md"))
    }

    func testDriveNoteDeletedByTheUserIsWrittenAgain() async throws {
        UserDefaults.standard.set("top", forKey: PrefKey.driveFolderId)
        Stub.answers = [(404, "{}"), (200, #"{"trashed":false}"#), (200, #"{"files":[{"id":"calls"}]}"#), (200, #"{"id":"new"}"#)]
        let saved = try await save("old")
        XCTAssertEqual(saved.id, "new")
    }

    func testDriveRefusalIsNotCalledAKeyProblem() async {
        Stub.answers = [(403, #"{"error":{"message":"The API is not enabled"}}"#)]
        do { _ = try await save("x"); XCTFail("accepted") } catch {
            XCTAssertTrue(error.localizedDescription.contains("not enabled"))
            XCTAssertFalse(error.localizedDescription.contains("API key"))
        }
    }

    func testGoogleSignInAddress() throws {
        let id = "123-abc.apps.googleusercontent.com"
        XCTAssertEqual(GoogleDrive.redirectScheme(id), "com.googleusercontent.apps.123-abc")
        // The verifier and challenge from RFC 7636, appendix B.
        let url = GoogleDrive.signInURL(clientId: id, verifier: "dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk", state: "s")
        XCTAssertTrue(url.absoluteString.contains("code_challenge=E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM"))
        XCTAssertTrue(url.absoluteString.contains("drive.file"))
        let back = "com.googleusercontent.apps.123-abc:/oauth2redirect?code=c1&state="
        XCTAssertEqual(try GoogleDrive.code(from: URL(string: back + "s")!, state: "s"), "c1")
        XCTAssertThrowsError(try GoogleDrive.code(from: URL(string: back + "other")!, state: "s"))
    }
}

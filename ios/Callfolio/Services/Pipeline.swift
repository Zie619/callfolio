import Foundation
import SwiftData
import UIKit
import UserNotifications

/// Runs each call through: transcribe → summarize → (save or skip) → write note.
/// Every step stores its result on the Call, so an interrupted run picks up where it stopped.
@MainActor
final class Pipeline: ObservableObject {
    private var context: ModelContext?
    private var recipes: RecipeStore?
    private var queue: [UUID] = []
    private var running = false
    @Published private(set) var activeId: UUID?

    func attach(context: ModelContext, recipes: RecipeStore) {
        self.context = context
        self.recipes = recipes
    }

    // MARK: - Adding calls

    func importFiles(_ urls: [URL]) async -> [String] {
        var errors: [String] = []
        for url in urls {
            do {
                let imp = try await AudioStore.importFile(at: url)
                let call = Call(recordedAt: imp.recordedAt, source: "import", originalFilename: imp.originalName,
                                audioFilename: imp.filename, durationSec: imp.duration)
                context?.insert(call)
                save()
                enqueue(call)
            } catch {
                errors.append("\(url.lastPathComponent): \(error.localizedDescription)")
            }
        }
        return errors
    }

    func addRecording(filename: String, duration: Double, startedAt: Date) {
        let call = Call(recordedAt: startedAt, source: "record", originalFilename: "Recording", audioFilename: filename, durationSec: duration)
        context?.insert(call)
        save()
        enqueue(call)
    }

    /// A recording downloaded from the call recorder (already decoded into Audio/).
    @discardableResult
    func addRecorderCall(filename: String, duration: Double, recordedAt: Date, originalName: String) -> UUID? {
        guard let context else { return nil }
        let call = Call(recordedAt: recordedAt, source: "recorder", originalFilename: originalName, audioFilename: filename, durationSec: duration)
        context.insert(call)
        save()
        enqueue(call)
        return call.id
    }

    // MARK: - User actions

    func retry(_ call: Call) {
        call.errorMessage = nil
        call.status = .imported
        save()
        enqueue(call)
    }

    func resummarize(_ call: Call, recipeId: String?) {
        call.recipeId = recipeId
        call.summaryData = nil
        call.skipReason = nil
        retry(call)
    }

    func saveAnyway(_ call: Call) {
        call.forceSave = true
        call.skipReason = nil
        retry(call)
    }

    func delete(_ call: Call) {
        queue.removeAll { $0 == call.id }
        // Audio still waiting at Soniox goes too.
        if call.remoteJobId != nil || call.remoteFileId != nil, let key = Keychain.get(Keychain.soniox) {
            let (job, file) = (call.remoteJobId, call.remoteFileId)
            Task { await SonioxClient(apiKey: key).cleanUp(jobId: job, fileId: file) }
        }
        AudioStore.deleteAudio(of: call)
        context?.delete(call)
        save()
    }

    func resumeUnfinished() {
        guard let context, let calls = try? context.fetch(FetchDescriptor<Call>(sortBy: [SortDescriptor(\.importedAt)])) else { return }
        for call in calls where call.status.isWorking { enqueue(call) }
    }

    // MARK: - Queue

    private func enqueue(_ call: Call) {
        guard activeId != call.id, !queue.contains(call.id) else { return }
        if call.status != .imported && !call.status.isWorking { call.status = .imported }
        call.stepDetail = "Waiting"
        queue.append(call.id)
        Task { await drain() }
    }

    private func drain() async {
        guard !running else { return }
        running = true
        defer { running = false; activeId = nil }
        while !queue.isEmpty {
            let id = queue.removeFirst()
            guard let call = fetch(id) else { continue }
            activeId = id
            var bgTask: UIBackgroundTaskIdentifier = .invalid
            bgTask = UIApplication.shared.beginBackgroundTask(withName: "callfolio.process") {
                UIApplication.shared.endBackgroundTask(bgTask)
                bgTask = .invalid
            }
            await process(call)
            if bgTask != .invalid { UIApplication.shared.endBackgroundTask(bgTask) }
        }
    }

    private func fetch(_ id: UUID) -> Call? {
        var d = FetchDescriptor<Call>(predicate: #Predicate { $0.id == id })
        d.fetchLimit = 1
        return try? context?.fetch(d).first
    }

    private func save() { try? context?.save() }

    /// A note saved for this call before is the user's by now: it is not deleted, but the reason says that it is there.
    static func earlierNote(_ call: Call) -> String {
        call.notePath.map { " The note saved earlier is still there: \($0)" } ?? ""
    }

    // MARK: - Steps

    private func process(_ call: Call) async {
        call.errorMessage = nil
        do {
            if call.transcriptData == nil {
                call.status = .transcribing
                save()
                try await transcribe(call)
                save()
            }
            if let t = call.transcript, t.segments.isEmpty, !call.forceSave {
                call.status = .skipped
                call.skipReason = "No speech in the recording."
                call.stepDetail = ""
                save()
                return
            }
            if Prefs.notesInEnglish, let t = call.transcript, !t.isTranslated {
                call.status = .translating
                save()
                try await translate(call)
                save()
            }
            if call.summaryData == nil {
                call.status = .summarizing
                save()
                try await summarize(call)
                save()
            }
            guard let summary = call.summary else { throw APIError.badResponse(Provider.current.name) }

            if !summary.save.should_save && Prefs.letModelSkip && !call.forceSave {
                call.status = .skipped
                call.skipReason = summary.save.reason + Self.earlierNote(call)
                call.stepDetail = ""
                save()
                notify(call, "Not saved: \(call.displayTitle)", summary.save.reason)
                return
            }
            if let recipe = recipes?.recipe(id: summary.recipe_id), !recipe.saveNote, !call.forceSave {
                call.status = .skipped
                call.skipReason = "\(recipe.name): the summary stays in Callfolio." + Self.earlierNote(call)
                call.stepDetail = ""
                save()
                notify(call, "Summary ready: \(call.displayTitle)", "Kept in Callfolio only.")
                return
            }

            call.status = .writing
            call.stepDetail = Prefs.destination == .drive ? "Saving to Google Drive" : "Saving the note"
            save()
            try await writeNote(call, summary: summary)
            call.status = .saved
            call.savedAt = .now
            call.stepDetail = ""
            save()
            notify(call, "Saved: \(call.displayTitle)", call.notePath ?? "")
            if Prefs.openInObsidian, Prefs.noteStyle == .obsidian, UIApplication.shared.applicationState == .active, let path = call.notePath {
                NoteFolder.openInObsidian(path)
            }
        } catch is CancellationError {
            call.stepDetail = "Paused"
            save()
        } catch {
            call.status = .failed
            call.errorMessage = error.localizedDescription
            call.stepDetail = ""
            save()
            notify(call, "Failed: \(call.displayTitle)", error.localizedDescription)
        }
    }

    private func transcribe(_ call: Call) async throws {
        guard let audio = call.audioURL, FileManager.default.fileExists(atPath: audio.path) else {
            throw APIError.failed("The audio for this call is gone (deleted after \(Prefs.keepAudioDays) days).")
        }
        if Prefs.useWhisper {
            // A long call takes minutes, and iOS stops apps that work in the background: keep the screen on.
            UIApplication.shared.isIdleTimerDisabled = true
            defer { UIApplication.shared.isIdleTimerDisabled = false }
            var t = try await WhisperTranscriber.shared.transcribe(audio, model: Prefs.whisperModel, language: Prefs.spokenLanguage,
                                                                   durationSec: call.durationSec) { [weak call] status in call?.stepDetail = status }
            t.detectLanguage()
            call.transcript = t
            return
        }
        guard let key = Keychain.get(Keychain.soniox) else {
            throw APIError.missingKey("Add your Soniox key in Settings, or switch to Whisper, which is free.")
        }
        guard Permission.has(Permission.soniox) else {
            throw APIError.missingKey("Allow sending audio to Soniox in Settings, or switch to Whisper, which stays on this phone.")
        }
        let client = SonioxClient(apiKey: key)
        if call.remoteJobId == nil {
            // Left by a try that stopped between the upload and the job.
            if let left = call.remoteFileId { await client.cleanUp(jobId: nil, fileId: left) }
            call.stepDetail = "Preparing audio"
            let upload = try await AudioStore.makeUploadCopy(of: audio)
            defer { try? FileManager.default.removeItem(at: upload) }
            call.stepDetail = "Uploading to Soniox"
            let fileId = try await client.upload(upload)
            call.remoteFileId = fileId
            save()
            call.remoteJobId = try await client.createTranscription(fileId: fileId, terms: Prefs.vocabulary, language: Prefs.spokenLanguage)
            save()
        }
        guard let jobId = call.remoteJobId else { return }
        do {
            try await client.waitUntilDone(id: jobId) { [weak call] status in call?.stepDetail = status }
            call.stepDetail = "Downloading transcript"
            var t = try await client.transcript(id: jobId)
            t.detectLanguage()
            call.transcript = t
        } catch APIError.http(_, 404, _) {
            // The job expired at Soniox: start over on the next try.
            await client.cleanUp(jobId: nil, fileId: call.remoteFileId)
            call.remoteJobId = nil
            call.remoteFileId = nil
            throw APIError.failed("Soniox no longer has this job. Tap Retry to upload again.")
        } catch let e as APIError {
            if case .failed = e {
                await client.cleanUp(jobId: call.remoteJobId, fileId: call.remoteFileId)
                call.remoteJobId = nil
                call.remoteFileId = nil
            }
            throw e
        }
        await client.cleanUp(jobId: call.remoteJobId, fileId: call.remoteFileId)
        call.remoteJobId = nil
        call.remoteFileId = nil
    }

    /// Fills in the English text of every transcript line. English lines are copied; the rest go to
    /// the model in parts of about 12,000 characters, all at once. Progress is kept if a part fails.
    private func translate(_ call: Call) async throws {
        guard var t = call.transcript else { return }
        for i in t.segments.indices where t.segments[i].english == nil && !t.lineNeedsTranslation(t.segments[i].text) {
            t.segments[i].english = t.segments[i].text
        }
        call.transcript = t
        if t.isTranslated { return }
        let writer = try NoteWriter.current()
        let name = Prefs.userName
        let terms = Prefs.vocabulary
        let position = Dictionary(t.segments.enumerated().map { ($1.id, $0) }, uniquingKeysWith: { a, _ in a })

        // A second round catches any line the model left out the first time.
        for _ in 0..<2 {
            let parts = Transcript.chunks(t.segments.filter { $0.english == nil }, maxChars: 12_000)
            if parts.isEmpty { break }
            call.stepDetail = parts.count > 1 ? "Translating to English · \(parts.count) parts" : "Translating to English"
            var done = 0
            try await withThrowingTaskGroup(of: [Int: String].self) { group in
                for part in parts {
                    group.addTask { try await writer.translate(part, userName: name, vocabulary: terms) }
                }
                for try await result in group {
                    for (id, english) in result {
                        if let i = position[id], t.segments[i].english == nil { t.segments[i].english = english }
                    }
                    call.transcript = t
                    done += 1
                    if parts.count > 1 { call.stepDetail = "Translating to English · \(done) of \(parts.count) parts done" }
                    save()
                }
            }
        }
        if !t.isTranslated {
            throw APIError.failed("\(writer.service) left part of the transcript untranslated. Tap Retry.")
        }
    }

    private func summarize(_ call: Call) async throws {
        let writer = try NoteWriter.current()
        guard let transcript = call.transcript, let recipes else { return }
        call.stepDetail = "Sending to \(writer.service)"
        let input = NoteWriter.Input(
            transcript: transcript,
            recordedAt: call.recordedAt,
            durationSec: call.durationSec,
            sourceLabel: call.source == "record" ? "recorded in the app"
                : call.source == "recorder" ? "a phone call from the call recorder"
                : "imported file \"\(call.originalFilename)\"",
            recipes: recipes.recipes,
            forcedRecipe: recipes.recipe(id: call.recipeId),
            userName: Prefs.userName,
            vocabulary: Prefs.vocabulary,
            effort: Prefs.summaryEffort,
            inEnglish: Prefs.notesInEnglish
        )
        let summary = try await writer.summarize(input) { [weak call] text in call?.stepDetail = text }
        call.summary = summary
        call.title = summary.title
        call.language = summary.language
        call.recipeId = summary.recipe_id
    }

    private func writeNote(_ call: Call, summary: CallSummary) async throws {
        guard let transcript = call.transcript else { return }
        let recipe = recipes?.recipe(id: summary.recipe_id)
        let markdown = NoteBuilder.markdown(call: call, summary: summary, transcript: transcript, recipe: recipe, style: Prefs.noteStyle)
        // Default: flat in one folder; Settings can sort notes into a folder per recipe.
        var folder = Prefs.callsFolder
        if Prefs.sortByRecipe, let sub = recipe?.folder.trimmingCharacters(in: CharacterSet(charactersIn: "/ ")), !sub.isEmpty {
            folder += "/\(sub)"
        }
        let name = NoteBuilder.baseName(for: call, title: summary.title)
        switch Prefs.destination {
        case .folder:
            // A path from Google Drive means nothing in the folder.
            call.notePath = try NoteFolder.write(markdown: markdown, folder: folder, baseName: name,
                                                 previousPath: call.driveFileId == nil ? call.notePath : nil, previousHash: call.noteHash)
            call.noteHash = NoteFolder.hash(Data(markdown.utf8))
            call.driveFileId = nil
            call.driveLink = nil
        case .drive:
            let saved = try await GoogleDrive.shared.save(markdown: markdown, name: name, folder: folder,
                                                          asDoc: Prefs.noteStyle == .document, previousId: call.driveFileId)
            call.driveFileId = saved.id
            call.driveLink = saved.link
            call.notePath = "Callfolio/\(folder)/\(name)"
        }
    }

    private func notify(_ call: Call, _ title: String, _ body: String) {
        guard UIApplication.shared.applicationState != .active else { return }
        let content = UNMutableNotificationContent()
        content.title = title
        content.body = body
        content.userInfo = ["callId": call.id.uuidString]
        UNUserNotificationCenter.current().add(UNNotificationRequest(identifier: call.id.uuidString, content: content, trigger: nil))
    }
}

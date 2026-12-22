import SwiftUI
import UniformTypeIdentifiers

/// Settings › Where notes go: a folder in Files, or Google Drive.
struct SavingSection: View {
    @AppStorage(PrefKey.destination) private var destination = Destination.folder.rawValue
    @AppStorage(PrefKey.folderName) private var folderName = ""
    @AppStorage(PrefKey.obsidianStyle) private var obsidianStyle = false
    @AppStorage(PrefKey.openInObsidian) private var openInObsidian = false
    @AppStorage(PrefKey.extraFrontmatter) private var extraFrontmatter = ""
    @AppStorage(PrefKey.driveAsDoc) private var driveAsDoc = true
    @AppStorage(PrefKey.callsFolder) private var callsFolder = "Calls"
    @AppStorage(PrefKey.sortByRecipe) private var sortByRecipe = false
    @AppStorage(PrefKey.letModelSkip) private var letModelSkip = true
    @ObservedObject private var drive = GoogleDrive.shared
    @State private var picking = false
    @State private var connecting = false
    @State private var problem: String?

    private var toDrive: Bool { destination == Destination.drive.rawValue }

    var body: some View {
        Section {
            // A build without a Google client ID has nothing to choose.
            if GoogleDrive.clientId != nil || toDrive {
                Picker("Save to", selection: $destination) {
                    Text("A folder").tag(Destination.folder.rawValue)
                    Text("Google Drive").tag(Destination.drive.rawValue)
                }
            }
            if toDrive { driveRows } else { folderRows }
            if let problem { Text(problem).font(.footnote).foregroundStyle(Theme.warnText) }
            HStack {
                Text("Subfolder")
                Spacer()
                TextField("Calls", text: $callsFolder)
                    .multilineTextAlignment(.trailing)
                    .submitLabel(.done)
                    .foregroundStyle(Theme.secondary)
            }
            Toggle("Sort into recipe folders", isOn: $sortByRecipe)
            Toggle("Skip empty or sensitive calls", isOn: $letModelSkip)
        } header: { Text("Where notes go") } footer: { Text(footer) }
        .fileImporter(isPresented: $picking, allowedContentTypes: [.folder]) { result in
            do {
                try NoteFolder.remember(result.get())
                problem = nil
            } catch {
                problem = "Could not keep access to that folder: \(error.localizedDescription)"
            }
        }
    }

    @ViewBuilder private var folderRows: some View {
        Button { picking = true } label: {
            HStack {
                Text("Folder").foregroundStyle(Theme.ink)
                Spacer()
                Text(folderName.isEmpty ? NoteFolder.name : folderName).foregroundStyle(Theme.secondary)
                Image(systemName: "chevron.right").font(.system(size: 12, weight: .semibold)).foregroundStyle(Theme.secondary)
            }
        }
        if !folderName.isEmpty {
            Button("Use Callfolio's own folder") { NoteFolder.forget() }
        }
        Toggle("Format for Obsidian", isOn: $obsidianStyle)
        if obsidianStyle {
            Toggle("Open Obsidian after saving", isOn: $openInObsidian)
            TextField("Extra note properties, one per line", text: $extraFrontmatter, axis: .vertical)
                .lineLimit(1...8)
                .font(.system(size: 14, design: .monospaced))
                .textInputAutocapitalization(.never)
                .autocorrectionDisabled()
        }
    }

    @ViewBuilder private var driveRows: some View {
        if drive.isConnected {
            HStack {
                Label("Connected", systemImage: "checkmark.circle.fill").foregroundStyle(Theme.ok)
                Spacer()
                Button("Disconnect", role: .destructive) { Task { await drive.disconnect() } }.buttonStyle(.borderless)
            }
            Picker("Save as", selection: $driveAsDoc) {
                Text("Google Doc").tag(true)
                Text("Markdown file").tag(false)
            }
        } else {
            Button {
                connecting = true
                problem = nil
                Task {
                    do { try await drive.connect() } catch { problem = error.localizedDescription }
                    connecting = false
                }
            } label: {
                HStack {
                    Text("Connect Google Drive")
                    if connecting { Spacer(); ProgressView() }
                }
            }
            .disabled(connecting || GoogleDrive.clientId == nil)
        }
    }

    private var footer: String {
        let sub = (callsFolder.isEmpty ? "Calls" : callsFolder) + (sortByRecipe ? " › the recipe's folder" : "")
        let place = toDrive
            ? "Notes go to Google Drive › Callfolio › \(sub). Callfolio can see only the files it creates there, nothing else in your Drive."
            : "Notes go to \(folderName.isEmpty ? NoteFolder.name : folderName) › \(sub). Pick any folder in iCloud Drive or on this iPhone, or your Obsidian vault."
        return place + " Personal calls, and calls with bank details, ID numbers or passwords, are not saved there. Audio never is."
    }
}

/// A note as a Markdown file, for the share sheet.
struct NoteFile: Transferable {
    var name: String
    var text: String
    static var transferRepresentation: some TransferRepresentation {
        FileRepresentation(exportedContentType: UTType(filenameExtension: "md") ?? .plainText) { note in
            let url = FileManager.default.temporaryDirectory.appendingPathComponent(note.name + ".md")
            try Data(note.text.utf8).write(to: url)
            return SentTransferredFile(url)
        }
    }
}

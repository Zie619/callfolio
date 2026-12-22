import SwiftUI
import SwiftData
import UniformTypeIdentifiers

struct CallsView: View {
    @EnvironmentObject private var pipeline: Pipeline
    @EnvironmentObject private var recorder: RecorderSync
    @EnvironmentObject private var recipes: RecipeStore
    @Query(sort: \Call.recordedAt, order: .reverse) private var calls: [Call]
    @State private var importing = false
    @State private var recording = false
    @State private var importErrors: [String] = []
    @ObservedObject private var drive = GoogleDrive.shared
    @State private var path: [UUID] = []

    var body: some View {
        NavigationStack(path: $path) {
            ScrollView {
                VStack(alignment: .leading, spacing: 18) {
                    if !DemoMode.on, let missing = setupMissing { SetupBanner(text: missing) }
                    RecorderBanner()
                    if calls.isEmpty {
                        EmptyCalls(onImport: { importing = true }, onRecord: { recording = true })
                    } else {
                        ForEach(groups, id: \.title) { group in
                            VStack(alignment: .leading, spacing: 8) {
                                Text(group.title.uppercased())
                                    .font(.system(size: 12, weight: .semibold))
                                    .tracking(0.6)
                                    .foregroundStyle(Theme.secondary)
                                    .padding(.leading, 4)
                                VStack(spacing: 0) {
                                    ForEach(Array(group.calls.enumerated()), id: \.element.id) { i, call in
                                        NavigationLink(value: call.id) {
                                            CallRow(call: call, recipeName: recipes.recipe(id: call.recipeId)?.name)
                                        }
                                        .buttonStyle(.plain)
                                        if i < group.calls.count - 1 { Divider().padding(.leading, 16) }
                                    }
                                }
                                .background(Theme.surface, in: RoundedRectangle(cornerRadius: 16, style: .continuous))
                            }
                        }
                    }
                }
                .padding(.horizontal, 16)
                .padding(.bottom, 24)
            }
            .background(Theme.ground)
            .safeAreaInset(edge: .bottom) {
                if !calls.isEmpty { RecordBar(onRecord: { recording = true }, onImport: { importing = true }) }
            }
            .navigationTitle("Calls")
            #if DEBUG
            .task {
                // For screenshots: --call 0 opens the newest call.
                let args = CommandLine.arguments
                guard let i = args.firstIndex(of: "--call"), i + 1 < args.count, let n = Int(args[i + 1]) else { return }
                try? await Task.sleep(for: .seconds(1))
                if calls.indices.contains(n) { path = [calls[n].id] }
            }
            #endif
            .navigationDestination(for: UUID.self) { id in
                if let call = calls.first(where: { $0.id == id }) { CallDetailView(call: call) }
            }
            .toolbar {
                ToolbarItem(placement: .topBarTrailing) {
                    Menu {
                        Button { importing = true } label: { Label("Import audio file", systemImage: "square.and.arrow.down") }
                        Button { recording = true } label: { Label("Record", systemImage: "mic") }
                        if recorder.paired != nil {
                            Button { recorder.sync() } label: { Label("Sync recorder", systemImage: "arrow.triangle.2.circlepath") }
                                .disabled(!recorder.isConnected)
                        }
                    } label: {
                        Image(systemName: "plus.circle.fill").font(.system(size: 22))
                    }
                    .accessibilityLabel("Add call")
                }
            }
            .fileImporter(isPresented: $importing, allowedContentTypes: [.audio, .mpeg4Audio, .mp3, .wav], allowsMultipleSelection: true) { result in
                guard case .success(let urls) = result else { return }
                Task { importErrors = await pipeline.importFiles(urls) }
            }
            .sheet(isPresented: $recording) { RecordView().presentationDetents([.medium]) }
            .alert("Some files were not imported", isPresented: Binding(get: { !importErrors.isEmpty }, set: { if !$0 { importErrors = [] } })) {
                Button("OK", role: .cancel) {}
            } message: {
                Text(importErrors.joined(separator: "\n"))
            }
        }
    }

    private var setupMissing: String? {
        var missing: [String] = []
        if let m = Provider.current.missing { missing.append(m) }
        if Prefs.useWhisper {
            if !Prefs.whisperModel.isDownloaded { missing.append("a speech model") }
        } else if !Keychain.has(Keychain.soniox) {
            missing.append("your Soniox key")
        } else if !Permission.has(Permission.soniox) {
            missing.append("your permission to send audio to Soniox")
        }
        if Prefs.destination == .drive && !drive.isConnected { missing.append("Google Drive") }
        guard !missing.isEmpty else { return nil }
        let list = missing.count > 1 ? missing.dropLast().joined(separator: ", ") + " and " + missing.last! : missing[0]
        return "To finish setup, add \(list) in Settings."
    }

    private struct Group { var title: String; var calls: [Call] }

    private var groups: [Group] {
        let cal = Calendar.current
        let f = DateFormatter()
        f.dateFormat = "EEEE, d MMM"
        var out: [Group] = []
        for call in calls {
            let title: String
            if cal.isDateInToday(call.recordedAt) { title = "Today" }
            else if cal.isDateInYesterday(call.recordedAt) { title = "Yesterday" }
            else { title = f.string(from: call.recordedAt) }
            if out.last?.title == title { out[out.count - 1].calls.append(call) } else { out.append(Group(title: title, calls: [call])) }
        }
        return out
    }
}

struct CallRow: View {
    let call: Call
    let recipeName: String?

    var body: some View {
        HStack(alignment: .top, spacing: 12) {
            StatusDot(status: call.status)
                .padding(.top, 5)
            VStack(alignment: .leading, spacing: 5) {
                Text(call.displayTitle)
                    .font(.system(size: 16, weight: .semibold))
                    .foregroundStyle(Theme.ink)
                    .lineLimit(2)
                    .multilineTextAlignment(TextDirection.isRTL(call.displayTitle) ? .trailing : .leading)
                    .frame(maxWidth: .infinity, alignment: TextDirection.isRTL(call.displayTitle) ? .trailing : .leading)
                HStack(spacing: 6) {
                    Text(call.recordedAt, format: .dateTime.hour().minute())
                    Text("·")
                    Text(formatMinutes(call.durationSec))
                    if let recipeName {
                        Text("·")
                        Text(recipeName)
                    }
                }
                .font(.system(size: 13))
                .foregroundStyle(Theme.secondary)
                statusLine
            }
            Image(systemName: "chevron.right")
                .font(.system(size: 12, weight: .semibold))
                .foregroundStyle(Theme.chipBorder)
                .padding(.top, 5)
        }
        .padding(.horizontal, 16)
        .padding(.vertical, 14)
        .contentShape(Rectangle())
    }

    @ViewBuilder private var statusLine: some View {
        switch call.status {
        case .imported, .transcribing, .translating, .summarizing, .writing:
            HStack(spacing: 6) {
                ProgressView().controlSize(.mini)
                Text(call.stepDetail.isEmpty ? "Working" : call.stepDetail)
            }
            .font(.system(size: 12, weight: .medium))
            .foregroundStyle(Theme.accent)
        case .failed:
            Text(call.errorMessage ?? "Failed")
                .font(.system(size: 12, weight: .medium))
                .foregroundStyle(Theme.warnText)
                .lineLimit(2)
        case .skipped:
            Text("Not saved · \(call.skipReason ?? "")")
                .font(.system(size: 12))
                .foregroundStyle(Theme.secondary)
                .lineLimit(1)
        case .saved:
            if let tldr = call.summary?.tldr, !tldr.isEmpty {
                let rtl = TextDirection.isRTL(tldr)
                Text(tldr)
                    .font(.system(size: 14))
                    .foregroundStyle(Theme.ink.opacity(0.85))
                    .lineLimit(3)
                    .multilineTextAlignment(rtl ? .trailing : .leading)
                    .frame(maxWidth: .infinity, alignment: rtl ? .trailing : .leading)
                    .padding(.top, 2)
            }
        }
    }
}

struct StatusDot: View {
    let status: CallStatus
    var body: some View {
        Circle()
            .fill(color)
            .frame(width: 8, height: 8)
    }
    private var color: Color {
        switch status {
        case .saved: return Theme.ok
        case .failed: return Theme.warn
        case .skipped: return Theme.chipBorder
        default: return Theme.accent
        }
    }
}

private struct SetupBanner: View {
    let text: String
    var body: some View {
        HStack(alignment: .top, spacing: 10) {
            Image(systemName: "key.fill").foregroundStyle(Theme.accent)
            Text(text).font(.system(size: 14)).foregroundStyle(Theme.ink)
        }
        .padding(14)
        .frame(maxWidth: .infinity, alignment: .leading)
        .background(Theme.accentTint, in: RoundedRectangle(cornerRadius: 14, style: .continuous))
    }
}

private struct EmptyCalls: View {
    let onImport: () -> Void
    let onRecord: () -> Void
    var body: some View {
        Card(padding: 22) {
            VStack(alignment: .leading, spacing: 12) {
                Image(systemName: "waveform").font(.system(size: 28, weight: .semibold)).foregroundStyle(Theme.accent)
                Text("No calls yet").font(.system(size: 20, weight: .semibold)).foregroundStyle(Theme.ink)
                Text("Import a recording or record a meeting. Callfolio transcribes it, writes the note, and saves it where you want.")
                    .font(.system(size: 15))
                    .foregroundStyle(Theme.secondary)
                HStack(spacing: 10) {
                    Button(action: onImport) { Label("Import file", systemImage: "square.and.arrow.down") }
                        .prominent()
                    Button(action: onRecord) { Label("Record", systemImage: "mic") }
                        .buttonStyle(.bordered)
                }
                .padding(.top, 4)
            }
        }
    }
}

/// One tap to start recording; importing a file sits next to it.
private struct RecordBar: View {
    let onRecord: () -> Void
    let onImport: () -> Void
    var body: some View {
        HStack(spacing: 10) {
            Button(action: onRecord) {
                Label("Record", systemImage: "mic.fill")
                    .font(.system(size: 17, weight: .semibold))
                    .frame(maxWidth: .infinity)
                    .frame(height: 52)
                    .foregroundStyle(Theme.onAccent)
                    .background(Theme.accent, in: Capsule())
            }
            Button(action: onImport) {
                Image(systemName: "square.and.arrow.down")
                    .font(.system(size: 18, weight: .semibold))
                    .frame(width: 52, height: 52)
                    .foregroundStyle(Theme.accent)
                    .background(Theme.surface, in: Circle())
                    .overlay(Circle().stroke(Theme.line))
            }
            .accessibilityLabel("Import audio file")
        }
        .padding(.horizontal, 16)
        .padding(.bottom, 8)
    }
}

struct RecordView: View {
    @EnvironmentObject private var pipeline: Pipeline
    @Environment(\.dismiss) private var dismiss
    @StateObject private var recorder = Recorder()
    @State private var error: String?

    var body: some View {
        VStack(spacing: 22) {
            Text(recorder.isRecording ? "Recording" : "Ready")
                .font(.system(size: 13, weight: .semibold))
                .foregroundStyle(recorder.isRecording ? Theme.warn : Theme.secondary)
                .textCase(.uppercase)
            Text(formatClock(recorder.elapsed))
                .font(.system(size: 52, weight: .semibold, design: .rounded))
                .monospacedDigit()
                .foregroundStyle(Theme.ink)
            Capsule()
                .fill(Theme.accentTint)
                .frame(height: 8)
                .overlay(alignment: .leading) {
                    GeometryReader { g in
                        Capsule().fill(Theme.accent).frame(width: g.size.width * recorder.level)
                    }
                }
                .padding(.horizontal, 40)
            if let error {
                Text(error).font(.footnote).foregroundStyle(Theme.warnText).multilineTextAlignment(.center)
            } else {
                Text("Keeps recording if you lock the phone.")
                    .font(.footnote)
                    .foregroundStyle(Theme.secondary)
            }
            HStack(spacing: 14) {
                Button("Cancel", role: .cancel) { recorder.cancel(); dismiss() }
                    .buttonStyle(.bordered)
                Button {
                    if let r = recorder.stop() {
                        pipeline.addRecording(filename: r.filename, duration: r.duration, startedAt: r.startedAt)
                    }
                    dismiss()
                } label: {
                    Label("Stop and process", systemImage: "stop.fill")
                }
                .prominent()
                .disabled(!recorder.isRecording)
            }
        }
        .padding(24)
        .task {
            do { try await recorder.start() } catch { self.error = error.localizedDescription }
        }
        .interactiveDismissDisabled(recorder.isRecording)
    }
}

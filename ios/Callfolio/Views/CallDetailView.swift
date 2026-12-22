import SwiftUI

struct CallDetailView: View {
    @Bindable var call: Call
    @EnvironmentObject private var pipeline: Pipeline
    @EnvironmentObject private var recipes: RecipeStore
    @Environment(\.dismiss) private var dismiss
    @StateObject private var player = Player()
    @State private var tab = 0
    @State private var showOriginal = false
    @State private var confirmDelete = false

    private var summary: CallSummary? { call.summary }
    private var rtl: Bool { summary?.isRTL ?? TextDirection.isRTL(call.transcript?.plainText ?? "") }

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 14) {
                header
                PlayerCard(player: player, hasAudio: call.audioFilename != nil, keepDays: Prefs.keepAudioDays)
                if call.status.isWorking { StepsCard(call: call) }
                if call.transcript != nil || summary != nil {
                    Picker("", selection: $tab) {
                        Text("Summary").tag(0)
                        Text("Transcript").tag(1)
                    }
                    .pickerStyle(.segmented)
                    .padding(.top, 4)
                    if tab == 0 {
                        if let summary { SummaryContent(summary: summary, rtl: rtl) }
                        else { Card { Text("The summary appears here when it is ready.").foregroundStyle(Theme.secondary) } }
                    } else if let t = call.transcript {
                        if t.spokenLanguage != "en" && t.isTranslated {
                            Picker("Transcript language", selection: $showOriginal) {
                                Text("English").tag(false)
                                Text("Original").tag(true)
                            }
                            .pickerStyle(.segmented)
                            .frame(maxWidth: 220)
                        }
                        TranscriptContent(transcript: t, summary: summary,
                                          rtl: showOriginal || !t.isTranslated ? TextDirection.isRTL(t.plainText) : false,
                                          original: showOriginal || !t.isTranslated) { ms in
                            player.seek(to: Double(ms) / 1000)
                            if !player.isPlaying { player.toggle() }
                        }
                    }
                }
            }
            .padding(.horizontal, 16)
            .padding(.bottom, 120)
        }
        .background(Theme.ground)
        .navigationBarTitleDisplayMode(.inline)
        .toolbar(.hidden, for: .tabBar)
        .safeAreaInset(edge: .bottom) { bottomBar }
        .toolbar { ToolbarItem(placement: .topBarTrailing) { menu } }
        .onAppear { player.load(call.audioURL) }
        .onDisappear { player.stop() }
        .confirmationDialog("Delete this call from Callfolio?", isPresented: $confirmDelete, titleVisibility: .visible) {
            Button("Delete", role: .destructive) {
                player.stop()
                pipeline.delete(call)
                dismiss()
            }
        } message: {
            Text("The audio and transcript are removed from the app. A note that was already saved stays where it is.")
        }
    }

    private var header: some View {
        VStack(alignment: rtl ? .trailing : .leading, spacing: 8) {
            Text(call.displayTitle)
                .font(.system(size: 26, weight: .bold))
                .foregroundStyle(Theme.ink)
                .multilineTextAlignment(rtl ? .trailing : .leading)
                .frame(maxWidth: .infinity, alignment: rtl ? .trailing : .leading)
            HStack(spacing: 8) {
                Text(call.recordedAt, format: .dateTime.weekday(.abbreviated).day().month(.abbreviated).hour().minute())
                Text("·")
                Text(formatMinutes(call.durationSec))
            }
            .font(.system(size: 14))
            .foregroundStyle(Theme.secondary)
            .frame(maxWidth: .infinity, alignment: .leading)
            ScrollView(.horizontal, showsIndicators: false) {
                HStack(spacing: 6) {
                    if let r = recipes.recipe(id: call.recipeId) { Chip(text: r.name, systemImage: "doc.text", fg: Theme.accent, bg: Theme.accentTint) }
                    if let t = call.transcript { Chip(text: t.provider.capitalized, systemImage: "waveform") }
                    ForEach(summary?.tags ?? [], id: \.self) { Chip(text: "#\($0)") }
                }
                .fixedSize()
            }
            .environment(\.layoutDirection, .leftToRight)
            .frame(maxWidth: .infinity, alignment: .leading)
        }
        .padding(.top, 8)
    }

    private var menu: some View {
        Menu {
            if call.summary != nil || call.status == .failed {
                Menu {
                    Button { pipeline.resummarize(call, recipeId: nil) } label: { Label("Pick for me", systemImage: "sparkles") }
                    ForEach(recipes.recipes) { r in
                        Button(r.name) { pipeline.resummarize(call, recipeId: r.id) }
                    }
                } label: { Label("Re-summarize as…", systemImage: "arrow.triangle.2.circlepath") }
            }
            if let open { Button(action: open.1) { Label(open.0, systemImage: "arrow.up.right.square") } }
            if let file = noteFile {
                ShareLink(item: file.text) { Label("Share as text", systemImage: "square.and.arrow.up") }
                ShareLink(item: file, preview: SharePreview(file.name)) { Label("Share as a file", systemImage: "doc") }
            }
            Button(role: .destructive) { confirmDelete = true } label: { Label("Delete call", systemImage: "trash") }
        } label: {
            Image(systemName: "ellipsis.circle")
        }
    }

    /// The app the saved note opens in, if there is one.
    private var open: (String, () -> Void)? {
        if let link = call.driveLink.flatMap(URL.init(string:)) { return ("Open in Drive", { UIApplication.shared.open(link) }) }
        guard call.driveFileId == nil, Prefs.noteStyle == .obsidian, let path = call.notePath else { return nil }
        return ("Open in Obsidian", { NoteFolder.openInObsidian(path) })
    }

    private var noteFile: NoteFile? {
        guard let summary, let t = call.transcript else { return nil }
        return NoteFile(name: NoteBuilder.baseName(for: call, title: summary.title),
                        text: NoteBuilder.markdown(call: call, summary: summary, transcript: t, recipe: recipes.recipe(id: summary.recipe_id), style: .plain))
    }

    @ViewBuilder private var bottomBar: some View {
        switch call.status {
        case .saved:
            BottomBar(icon: "checkmark.circle.fill", tint: Theme.ok, bg: Theme.okTint,
                      title: "Saved to \(call.driveFileId != nil ? "Google Drive" : NoteFolder.name)", detail: call.notePath ?? "",
                      action: open, share: open == nil ? noteFile : nil)
        case .skipped:
            BottomBar(icon: "tray", tint: Theme.secondary, bg: Theme.surface,
                      title: "Not saved to your notes", detail: call.skipReason ?? "",
                      action: ("Save anyway", { pipeline.saveAnyway(call) }))
        case .failed:
            BottomBar(icon: "exclamationmark.triangle.fill", tint: Theme.warn, bg: Theme.warnTint,
                      title: "Something went wrong", detail: call.errorMessage ?? "",
                      action: ("Retry", { pipeline.retry(call) }))
        default:
            EmptyView()
        }
    }
}

// MARK: - Pieces

private struct BottomBar: View {
    let icon: String
    let tint: Color
    let bg: Color
    let title: String
    let detail: String
    let action: (String, () -> Void)?
    var share: NoteFile? = nil

    var body: some View {
        HStack(spacing: 12) {
            Image(systemName: icon).font(.system(size: 20)).foregroundStyle(tint)
            VStack(alignment: .leading, spacing: 2) {
                Text(title).font(.system(size: 14, weight: .semibold)).foregroundStyle(Theme.ink)
                if !detail.isEmpty {
                    Text(detail).font(.system(size: 12)).foregroundStyle(Theme.secondary).lineLimit(2)
                }
            }
            Spacer(minLength: 8)
            if let action {
                Button(action.0, action: action.1)
                    .font(.system(size: 14, weight: .semibold))
                    .prominent()
            } else if let share {
                ShareLink("Share", item: share, preview: SharePreview(share.name))
                    .font(.system(size: 14, weight: .semibold))
                    .prominent()
            }
        }
        .padding(14)
        .background(bg, in: RoundedRectangle(cornerRadius: 18, style: .continuous))
        .overlay(RoundedRectangle(cornerRadius: 18, style: .continuous).stroke(Theme.line))
        .padding(.horizontal, 16)
        .padding(.bottom, 8)
    }
}

private struct PlayerCard: View {
    @ObservedObject var player: Player
    let hasAudio: Bool
    let keepDays: Int

    var body: some View {
        Card(padding: 14) {
            if hasAudio && player.isAvailable {
                HStack(spacing: 12) {
                    Button { player.toggle() } label: {
                        Image(systemName: player.isPlaying ? "pause.fill" : "play.fill")
                            .font(.system(size: 18, weight: .bold))
                            .foregroundStyle(Theme.onAccent)
                            .frame(width: 44, height: 44)
                            .background(Theme.accent, in: Circle())
                    }
                    .accessibilityLabel(player.isPlaying ? "Pause" : "Play")
                    VStack(spacing: 4) {
                        Slider(value: Binding(get: { player.current }, set: { player.seek(to: $0) }), in: 0...max(player.duration, 1))
                        HStack {
                            Text(formatClock(player.current))
                            Spacer()
                            Text(formatClock(player.duration))
                        }
                        .font(.system(size: 12).monospacedDigit())
                        .foregroundStyle(Theme.secondary)
                    }
                }
            } else {
                Label("Audio deleted after \(keepDays) days. The note and transcript stay.", systemImage: "speaker.slash")
                    .font(.system(size: 13))
                    .foregroundStyle(Theme.secondary)
            }
        }
    }
}

private struct StepsCard: View {
    let call: Call

    var body: some View {
        Card {
            VStack(alignment: .leading, spacing: 12) {
                step("Transcribe", done: call.transcriptData != nil, active: call.status == .transcribing || call.status == .imported)
                if Prefs.notesInEnglish { step("Translate to English", done: call.transcript?.isTranslated == true, active: call.status == .translating) }
                step("Summarize with \(Provider.current.name)", done: call.summaryData != nil, active: call.status == .summarizing)
                step("Save the note", done: false, active: call.status == .writing)
                if !call.stepDetail.isEmpty {
                    Text(call.stepDetail)
                        .font(.system(size: 13))
                        .foregroundStyle(Theme.accent)
                        .padding(.leading, 30)
                }
            }
        }
    }

    private func step(_ title: String, done: Bool, active: Bool) -> some View {
        HStack(spacing: 10) {
            ZStack {
                if done {
                    Image(systemName: "checkmark.circle.fill").foregroundStyle(Theme.ok)
                } else if active {
                    ProgressView().controlSize(.small)
                } else {
                    Circle().stroke(Theme.chipBorder, lineWidth: 1.5).frame(width: 16, height: 16)
                }
            }
            .frame(width: 20)
            Text(title)
                .font(.system(size: 15, weight: active ? .semibold : .regular))
                .foregroundStyle(done || active ? Theme.ink : Theme.secondary)
        }
    }
}

struct SummaryContent: View {
    let summary: CallSummary
    let rtl: Bool

    var body: some View {
        VStack(alignment: .leading, spacing: 12) {
            Card {
                VStack(alignment: .leading, spacing: 8) {
                    Text("TL;DR")
                        .font(.system(size: 12, weight: .bold))
                        .foregroundStyle(Theme.accent)
                    MarkdownText(summary.tldr, size: 16)
                }
            }
            .background(Theme.accentTint.opacity(0.0))

            ForEach(summary.sections, id: \.self) { section in
                Card {
                    VStack(alignment: .leading, spacing: 8) {
                        Text(section.heading)
                            .font(.system(size: 17, weight: .semibold))
                            .foregroundStyle(Theme.ink)
                        MarkdownText(section.body_markdown, size: 15)
                    }
                }
            }

            if !summary.tasks.isEmpty {
                Card {
                    VStack(alignment: .leading, spacing: 10) {
                        Text(summary.isHebrew ? "משימות" : "Tasks").font(.system(size: 17, weight: .semibold))
                        ForEach(summary.tasks, id: \.self) { task in
                            HStack(alignment: .top, spacing: 10) {
                                Image(systemName: "square").foregroundStyle(Theme.secondary).padding(.top, 2)
                                VStack(alignment: .leading, spacing: 2) {
                                    Text(task.text).font(.system(size: 15))
                                    let meta = [task.owner, task.due].filter { !$0.isEmpty }.joined(separator: " · ")
                                    if !meta.isEmpty { Text(meta).font(.system(size: 12)).foregroundStyle(Theme.secondary) }
                                }
                            }
                        }
                    }
                }
            }

            if !summary.speakers.isEmpty {
                Card {
                    VStack(alignment: .leading, spacing: 8) {
                        Text(summary.isHebrew ? "דוברים" : "Speakers").font(.system(size: 17, weight: .semibold))
                        ForEach(Array(summary.speakers.enumerated()), id: \.offset) { i, sp in
                            HStack(spacing: 8) {
                                Circle().fill(Theme.speakerColors[i % Theme.speakerColors.count]).frame(width: 8, height: 8)
                                Text(sp.name).font(.system(size: 15))
                            }
                        }
                    }
                }
            }

            if !summary.diagram_mermaid.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
                Card {
                    VStack(alignment: .leading, spacing: 8) {
                        HStack {
                            Text(summary.isHebrew ? "תרשים" : "Diagram").font(.system(size: 17, weight: .semibold))
                            Spacer()
                            Text("Mermaid").font(.system(size: 12)).foregroundStyle(Theme.secondary)
                        }
                        ScrollView(.horizontal, showsIndicators: false) {
                            Text(summary.diagram_mermaid)
                                .font(.system(size: 12, design: .monospaced))
                                .foregroundStyle(Theme.secondary)
                                .environment(\.layoutDirection, .leftToRight)
                        }
                    }
                }
            }
        }
        .foregroundStyle(Theme.ink)
        .contentDirection(rtl: rtl)
    }
}

/// Renders the note's markdown (bold, italics, links, bullet lines) with line breaks kept.
struct MarkdownText: View {
    let source: String
    let size: CGFloat
    init(_ source: String, size: CGFloat) { self.source = source; self.size = size }

    var body: some View {
        let lines = source.replacingOccurrences(of: "\n- ", with: "\n• ").replacingOccurrences(of: "\n* ", with: "\n• ")
        let text = lines.hasPrefix("- ") || lines.hasPrefix("* ") ? "• " + lines.dropFirst(2) : lines
        let attributed = (try? AttributedString(markdown: text, options: .init(interpretedSyntax: .inlineOnlyPreservingWhitespace))) ?? AttributedString(text)
        Text(attributed)
            .font(.system(size: size))
            .lineSpacing(3)
            .frame(maxWidth: .infinity, alignment: .leading)
            .fixedSize(horizontal: false, vertical: true)
    }
}

struct TranscriptContent: View {
    let transcript: Transcript
    let summary: CallSummary?
    let rtl: Bool
    /// Show what was said instead of the English translation.
    var original = false
    let onSeek: (Int) -> Void

    var body: some View {
        let labels = transcript.speakerLabels
        let hasTimes = transcript.segments.contains { $0.endMs > 0 }
        LazyVStack(alignment: .leading, spacing: 14) {
            if !transcript.hasSpeakers {
                Text("This transcript has no speaker labels.")
                    .font(.system(size: 12))
                    .foregroundStyle(Theme.secondary)
                    .environment(\.layoutDirection, .leftToRight)
            }
            ForEach(transcript.segments) { seg in
                VStack(alignment: .leading, spacing: 4) {
                    HStack(spacing: 8) {
                        if let label = seg.speaker {
                            let i = labels.firstIndex(of: label) ?? 0
                            Text(summary?.name(for: label) ?? "Speaker \(label)")
                                .font(.system(size: 13, weight: .semibold))
                                .foregroundStyle(Theme.speakerColors[i % Theme.speakerColors.count])
                        }
                        if hasTimes {
                            Button(Transcript.clock(seg.startMs)) { onSeek(seg.startMs) }
                                .font(.system(size: 12).monospacedDigit())
                                .foregroundStyle(Theme.secondary)
                                .buttonStyle(.plain)
                        }
                    }
                    Text(original ? seg.text : seg.englishOrOriginal)
                        .font(.system(size: 16))
                        .foregroundStyle(Theme.ink)
                        .lineSpacing(3)
                        .frame(maxWidth: .infinity, alignment: .leading)
                        .textSelection(.enabled)
                }
            }
        }
        .padding(16)
        .background(Theme.surface, in: RoundedRectangle(cornerRadius: 16, style: .continuous))
        .contentDirection(rtl: rtl)
    }
}

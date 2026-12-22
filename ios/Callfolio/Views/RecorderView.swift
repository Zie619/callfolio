import SwiftUI

/// Settings › Call recorder: pairing, status, what is on the recorder, and the Bluetooth log.
struct RecorderView: View {
    @EnvironmentObject private var recorder: RecorderSync
    @AppStorage(PrefKey.recorderAutoSync) private var autoSync = true
    @AppStorage(PrefKey.recorderCleanup) private var cleanup = false
    @AppStorage(PrefKey.keepAudioDays) private var keepDays = 30
    @AppStorage(PrefKey.recorderPassword) private var password = "888888"
    @AppStorage(PrefKey.recorderLiveStatus) private var liveStatus = true
    @State private var showOthers = false
    @State private var confirmForget = false

    var body: some View {
        Form {
            if let paired = recorder.paired {
                pairedSections(paired)
            } else {
                pairingSections
            }
            Section {
                NavigationLink("Bluetooth log") { RecorderLogView() }
            } footer: {
                Text("Every message to and from the recorder. If something doesn't work, attach it to a GitHub issue. Check it first: it holds the times of your recordings.")
            }
        }
        .scrollContentBackground(.hidden)
        .background(Theme.ground)
        .navigationTitle("Call recorder")
        .navigationBarTitleDisplayMode(.inline)
        .onDisappear { if recorder.scanning { recorder.stopScan() } }
        .confirmationDialog("Forget this recorder?", isPresented: $confirmForget, titleVisibility: .visible) {
            Button("Forget", role: .destructive) { recorder.forget() }
        } message: {
            Text("Callfolio stops syncing with it. Nothing is deleted from the recorder or from Callfolio.")
        }
    }

    // MARK: Not paired

    @ViewBuilder private var pairingSections: some View {
        Section {
            VStack(alignment: .leading, spacing: 10) {
                Image(systemName: "dot.radiowaves.left.and.right")
                    .font(.system(size: 26, weight: .semibold))
                    .foregroundStyle(Theme.accent)
                Text("Pair your call recorder")
                    .font(.system(size: 18, weight: .semibold))
                Text("Turn the recorder on and keep it near the phone. Close the recorder's own app first: it can only talk to one app at a time. After pairing, Callfolio downloads new calls on its own and sends them through transcription and the summary.")
                    .font(.system(size: 14))
                    .foregroundStyle(Theme.secondary)
                Button {
                    recorder.scanning ? recorder.stopScan() : recorder.startScan()
                } label: {
                    Label(recorder.scanning ? "Stop looking" : "Find recorder", systemImage: recorder.scanning ? "stop.circle" : "magnifyingglass")
                        .frame(maxWidth: .infinity)
                }
                .prominent()
                .padding(.top, 4)
            }
            .padding(.vertical, 6)
            if recorder.phase == .unauthorized || recorder.bluetooth == .unauthorized {
                Text("Callfolio is not allowed to use Bluetooth. Turn it on in iPhone Settings › Apps › Callfolio.")
                    .font(.footnote).foregroundStyle(Theme.warnText)
            } else if recorder.scanning && recorder.bluetooth == .poweredOff {
                Text("Bluetooth is off. Turn it on in Control Center.")
                    .font(.footnote).foregroundStyle(Theme.warnText)
            } else if recorder.scanning && recorder.bluetooth == .unsupported {
                Text("This device has no Bluetooth (the simulator doesn't). Use a demo recorder below.")
                    .font(.footnote).foregroundStyle(Theme.warnText)
            }
            if recorder.phase == .connecting {
                HStack { ProgressView(); Text("Connecting…").foregroundStyle(Theme.secondary) }
            }
            if let e = recorder.lastError { Text(e).font(.footnote).foregroundStyle(Theme.warnText) }
        }

        if recorder.scanning || !recorder.scanResults.isEmpty {
            let known = recorder.scanResults.filter { $0.family != nil }.sorted { $0.rssi > $1.rssi }
            let others = recorder.scanResults.filter { $0.family == nil }.sorted { $0.rssi > $1.rssi }
            Section {
                if known.isEmpty {
                    HStack(spacing: 10) {
                        if recorder.scanning { ProgressView() }
                        Text(recorder.scanning ? "Looking for a FOCASE recorder…" : "No recorder found.")
                            .foregroundStyle(Theme.secondary)
                    }
                }
                ForEach(known) { r in scanRow(r) }
                Toggle("Show other Bluetooth devices", isOn: $showOthers)
                if showOthers {
                    ForEach(others) { r in scanRow(r) }
                }
            } header: { Text("Nearby") } footer: {
                Text("Callfolio knows the names X100524, S100524, S100525, SmartLink_BLE, Voice_Recorder and FOCASE. If yours has another name, find it under other devices.")
            }
        }

        #if DEBUG
        Section {
            Button("Demo recorder, Opus (S100525)") { recorder.pairDemo(family: .sz2) }
            Button("Demo recorder, AMR (FOCASE)") { recorder.pairDemo(family: .esp32) }
        } header: { Text("Testing") } footer: {
            Text("Debug builds only. A pretend recorder that serves the files in Callfolio's Documents/DemoRecorder folder.")
        }
        #endif
    }

    private func scanRow(_ r: ScannedRecorder) -> some View {
        Button { recorder.pair(r) } label: {
            HStack {
                VStack(alignment: .leading, spacing: 2) {
                    Text(r.name).foregroundStyle(Theme.ink)
                    Text(r.family.map { "FOCASE recorder · \($0.label) · \($0.audioLabel)" } ?? "Unknown device")
                        .font(.caption).foregroundStyle(Theme.secondary)
                }
                Spacer()
                SignalBars(rssi: r.rssi)
            }
        }
    }

    // MARK: Paired

    @ViewBuilder private func pairedSections(_ paired: RecorderSync.Paired) -> some View {
        Section {
            VStack(alignment: .leading, spacing: 8) {
                HStack(spacing: 10) {
                    Circle().fill(statusColor).frame(width: 10, height: 10)
                    Text(paired.name).font(.system(size: 18, weight: .semibold))
                    Spacer()
                    if let b = recorder.info.battery { BatteryLabel(percent: b) }
                }
                if let r = recorder.recordingNow {
                    RecordingNowLabel(recording: r)
                } else {
                    Text(statusText).font(.system(size: 14)).foregroundStyle(Theme.secondary)
                }
                if let p = recorder.progress {
                    VStack(alignment: .leading, spacing: 4) {
                        Text("Downloading \(p.index) of \(p.count) · \(p.fraction.map { "\(Int($0 * 100))%" } ?? ByteCountFormatter.string(fromByteCount: Int64(p.bytes), countStyle: .file))")
                            .font(.footnote.weight(.medium)).foregroundStyle(Theme.accent)
                        ProgressView(value: p.fraction ?? 0)
                    }
                }
                if let e = recorder.lastError {
                    Text(e).font(.footnote).foregroundStyle(Theme.warnText)
                }
                Button {
                    recorder.sync()
                } label: {
                    Label(recorder.phase == .syncing ? "Syncing…" : "Sync now", systemImage: "arrow.triangle.2.circlepath")
                        .frame(maxWidth: .infinity)
                }
                .prominent()
                .disabled(recorder.phase == .syncing || !recorder.isConnected)
                .padding(.top, 4)
            }
            .padding(.vertical, 6)
        }

        Section("Recorder") {
            LabeledContent("Type", value: "\(paired.family.label) · \(paired.family.audioLabel)")
            if let free = recorder.info.freeMB {
                LabeledContent("Free space", value: recorder.info.totalMB.map { "\(gb(free)) of \(gb($0))" } ?? gb(free))
            }
            if let fw = recorder.info.firmware { LabeledContent("Firmware", value: fw) }
            LabeledContent("Last sync", value: recorder.lastSync.map { $0.formatted(.relative(presentation: .named)) } ?? "Never")
            if paired.family == .esp32 {
                HStack {
                    Text("Password")
                    Spacer()
                    TextField("888888", text: $password)
                        .keyboardType(.numberPad)
                        .multilineTextAlignment(.trailing)
                        .foregroundStyle(Theme.secondary)
                        .frame(width: 100)
                }
            }
        }

        Section {
            Toggle("Sync automatically", isOn: $autoSync)
            Toggle("Delete from the recorder after \(keepDays) days", isOn: $cleanup)
        } footer: {
            Text(cleanupFooter(paired))
        }

        Section {
            Toggle("Show on Lock Screen", isOn: $liveStatus)
                .onChange(of: liveStatus) { _, _ in RecorderLiveStatus.shared.refresh() }
        } footer: {
            Text("Shows on the Lock Screen and at the top of the screen whether the recorder is connected or recording, with a timer. The recorder turns Bluetooth off while it records, so \"Recording\" runs from the moment it drops the connection until it comes back; then Callfolio downloads the call. iOS ends this display after 8 hours; opening Callfolio starts it again.")
        }

        Section {
            if recorder.files.isEmpty {
                Text(recorder.isConnected ? "No recordings." : "Connect to see what is on the recorder.")
                    .foregroundStyle(Theme.secondary)
            }
            ForEach(recorder.files.sorted { ($0.recordedAt ?? .distantPast) > ($1.recordedAt ?? .distantPast) }) { f in
                FileRow(file: f, state: recorder.state(of: f)) { recorder.importOne(f) }
            }
        } header: {
            Text("On the recorder\(recorder.files.isEmpty ? "" : " (\(recorder.files.count))")")
        }

        Section {
            Button("Forget this recorder", role: .destructive) { confirmForget = true }
        }

        #if DEBUG
        if paired.demo {
            Section {
                Button(recorder.demoRecording ? "Stop pretend recording" : "Start pretend recording") {
                    recorder.toggleDemoRecording()
                }
            } header: { Text("Testing") } footer: {
                Text("Debug builds only. The demo recorder writes a growing file, as a real one does while recording.")
            }
        }
        #endif
    }

    private func cleanupFooter(_ p: RecorderSync.Paired) -> String {
        var s = "Callfolio deletes only recordings it has downloaded and saved, once they are \(keepDays) days old (the same period as the audio on this phone). Nothing else is ever deleted."
        if !p.verified { s += " Starts after Callfolio has downloaded its first recording from this recorder." }
        return s
    }

    private var statusColor: Color {
        if recorder.recordingNow != nil { return .red }
        switch recorder.phase {
        case .connected, .syncing: return Theme.ok
        case .connecting, .searching: return Theme.accent
        default: return Theme.warn
        }
    }

    private var statusText: String {
        switch recorder.phase {
        case .notPaired: return "Not paired"
        case .bluetoothOff: return "Bluetooth is off."
        case .unauthorized: return "Callfolio is not allowed to use Bluetooth (iPhone Settings › Apps › Callfolio)."
        case .searching: return "Waiting for it. Callfolio connects when the recorder is on and nearby, even in the background."
        case .connecting: return "Connecting…"
        case .connected: return "Connected. New calls download on their own."
        case .syncing: return "Checking for new recordings…"
        }
    }

    private func gb(_ mb: Double) -> String { String(format: "%.1f GB", mb / 1024) }
}

private struct FileRow: View {
    let file: RecorderFile
    let state: RecorderLedger.State?
    let onImport: () -> Void

    var body: some View {
        HStack(spacing: 10) {
            VStack(alignment: .leading, spacing: 2) {
                Text(file.recordedAt.map { $0.formatted(date: .abbreviated, time: .shortened) } ?? file.title)
                    .foregroundStyle(Theme.ink)
                Text([file.durationSec > 0 ? formatClock(file.durationSec) : nil,
                      file.size.map { ByteCountFormatter.string(fromByteCount: Int64($0), countStyle: .file) },
                      file.recordedAt == nil ? nil : file.title].compactMap { $0 }.joined(separator: " · "))
                    .font(.caption).foregroundStyle(Theme.secondary)
            }
            Spacer()
            switch state {
            case .imported: Chip(text: "In Callfolio", systemImage: "checkmark", fg: Theme.ok, bg: Theme.okTint)
            case .undecodable: Chip(text: "Can't decode", fg: Theme.warnText, bg: Theme.warnTint)
            case .deleted: Chip(text: "Deleted")
            case .skipped:
                Button("Import", action: onImport).buttonStyle(.bordered).controlSize(.small)
            case .new, .none: Chip(text: "New", fg: Theme.accent, bg: Theme.accentTint)
            }
        }
    }
}

private struct SignalBars: View {
    let rssi: Int
    var body: some View {
        let level = rssi > -60 ? 3 : rssi > -75 ? 2 : 1
        HStack(alignment: .bottom, spacing: 2) {
            ForEach(1...3, id: \.self) { i in
                RoundedRectangle(cornerRadius: 1)
                    .fill(i <= level ? Theme.accent : Theme.chipBorder)
                    .frame(width: 4, height: CGFloat(4 + i * 4))
            }
        }
    }
}

private struct BatteryLabel: View {
    let percent: Int
    var body: some View {
        Label("\(percent)%", systemImage: percent > 60 ? "battery.75" : percent > 25 ? "battery.50" : "battery.25")
            .font(.footnote.weight(.semibold))
            .foregroundStyle(percent > 20 ? Theme.secondary : Theme.warn)
    }
}

struct RecorderLogView: View {
    @EnvironmentObject private var recorder: RecorderSync

    var body: some View {
        ScrollViewReader { proxy in
            ScrollView {
                LazyVStack(alignment: .leading, spacing: 2) {
                    ForEach(Array(recorder.logLines.enumerated()), id: \.offset) { i, line in
                        Text(line)
                            .font(.system(size: 11, design: .monospaced))
                            .foregroundStyle(line.contains("error") || line.contains("failed") ? Theme.warnText : Theme.ink)
                            .textSelection(.enabled)
                            .id(i)
                    }
                }
                .padding(12)
                .frame(maxWidth: .infinity, alignment: .leading)
            }
            .onAppear { proxy.scrollTo(recorder.logLines.count - 1, anchor: .bottom) }
        }
        .background(Theme.ground)
        .navigationTitle("Bluetooth log")
        .navigationBarTitleDisplayMode(.inline)
        .toolbar {
            ToolbarItemGroup(placement: .topBarTrailing) {
                if FileManager.default.fileExists(atPath: RecorderSync.logURL.path) {
                    ShareLink(item: RecorderSync.logURL) { Image(systemName: "square.and.arrow.up") }
                }
                Button("Clear") { recorder.clearLog() }
            }
        }
    }
}

/// Shown on the Calls tab while the recorder syncs, and when it waits for the first-pairing choice.
struct RecorderBanner: View {
    @EnvironmentObject private var recorder: RecorderSync

    var body: some View {
        if let r = recorder.recordingNow {
            HStack(spacing: 10) {
                Circle().fill(Color.red).frame(width: 10, height: 10)
                RecordingNowLabel(recording: r)
                Spacer()
            }
            .padding(12)
            .background(Theme.surface, in: RoundedRectangle(cornerRadius: 14, style: .continuous))
        } else if recorder.waitingChoice > 0 {
            VStack(alignment: .leading, spacing: 10) {
                Label("\(recorder.waitingChoice) recording\(recorder.waitingChoice == 1 ? "" : "s") already on the recorder", systemImage: "dot.radiowaves.left.and.right")
                    .font(.system(size: 15, weight: .semibold))
                    .foregroundStyle(Theme.ink)
                Text("Import them too, or only calls recorded from now on? Each import is transcribed and summarized.")
                    .font(.system(size: 13)).foregroundStyle(Theme.secondary)
                HStack {
                    Button("Import all") { recorder.importExisting(true) }.prominent()
                    Button("Only new ones") { recorder.importExisting(false) }.buttonStyle(.bordered)
                }
            }
            .padding(14)
            .frame(maxWidth: .infinity, alignment: .leading)
            .background(Theme.accentTint, in: RoundedRectangle(cornerRadius: 14, style: .continuous))
        } else if let p = recorder.progress {
            HStack(spacing: 10) {
                ProgressView().controlSize(.small)
                VStack(alignment: .leading, spacing: 4) {
                    Text("Recorder · downloading \(p.index) of \(p.count)\(p.fraction.map { " · \(Int($0 * 100))%" } ?? "")")
                        .font(.system(size: 13, weight: .medium)).foregroundStyle(Theme.accent)
                    ProgressView(value: p.fraction ?? 0).tint(Theme.accent)
                }
            }
            .padding(12)
            .background(Theme.surface, in: RoundedRectangle(cornerRadius: 14, style: .continuous))
        }
    }
}

/// Settings row that opens the recorder screen.
struct RecorderSettingsRow: View {
    @EnvironmentObject private var recorder: RecorderSync

    var body: some View {
        NavigationLink { RecorderView() } label: {
            HStack {
                Text("Call recorder")
                Spacer()
                Text(summary).foregroundStyle(Theme.secondary)
            }
        }
    }

    private var summary: String {
        guard let p = recorder.paired else { return "Not paired" }
        if recorder.recordingNow != nil { return "Recording" }
        switch recorder.phase {
        case .connected, .syncing:
            return recorder.info.battery.map { "\(p.name) · \($0)%" } ?? p.name
        case .bluetoothOff: return "Bluetooth off"
        default: return "\(p.name) · away"
        }
    }
}

/// "Recording · 03:12 · since 14:02", with a running timer.
struct RecordingNowLabel: View {
    let recording: RecordingDetector.Live

    var body: some View {
        HStack(spacing: 6) {
            Text("Recording")
                .font(.system(size: 14, weight: .semibold))
                .foregroundStyle(Color.red)
            Text(recording.startedAt, style: .timer)
                .font(.system(size: 14, weight: .semibold).monospacedDigit())
                .foregroundStyle(Color.red)
                .fixedSize()
            Text("· since \(recording.startedAt.formatted(date: .omitted, time: .shortened))")
                .font(.system(size: 14))
                .foregroundStyle(Theme.secondary)
        }
    }
}

import SwiftUI

/// Settings › Who writes the notes: provider, key, model.
struct ProviderSection: View {
    @AppStorage(PrefKey.provider) private var providerId = Provider.claude.rawValue
    @AppStorage(PrefKey.noteLanguage) private var noteLanguage = "same"
    @AppStorage(PrefKey.summaryEffort) private var summaryEffort = "high"

    private var provider: Provider { Provider(rawValue: providerId) ?? .claude }

    var body: some View {
        Section {
            Picker("Provider", selection: $providerId) {
                ForEach(Provider.allCases) { Text($0.menuTitle).tag($0.rawValue) }
            }
            // A fresh view per provider, so one provider's draft key never lands in another's.
            ProviderFields(provider: provider).id(provider)
            if provider == .claude {
                Picker("Effort", selection: $summaryEffort) {
                    Text("Medium").tag("medium")
                    Text("High").tag("high")
                }
            }
            Picker("Notes in", selection: $noteLanguage) {
                Text("The call's language").tag("same")
                Text("English").tag("en")
            }
        } header: { Text("Who writes the notes") } footer: { Text(footer) }
    }

    private var footer: String {
        switch provider {
        case .claude:
            return "Your calls go straight from this phone to Anthropic, on your own key. Claude Max, Ultra and Team plans include monthly API credits: claim them on claude.ai and link them to your Console account. Free and Pro plans do not include any, so there you pay per use."
        case .local:
            return "The transcript goes only to your own computer. Start Ollama with OLLAMA_HOST=0.0.0.0 so the phone can reach it, and with OLLAMA_CONTEXT_LENGTH=32768 or more: with a small context, long calls are cut without warning."
        case .custom:
            return "Any service with an OpenAI-style chat completions API. The key is optional."
        default:
            return "The transcript goes straight from this phone to \(provider.name), on your own key."
        }
    }
}

private struct ProviderFields: View {
    let provider: Provider
    @AppStorage private var address: String
    @AppStorage private var model: String
    @State private var models: [String] = []
    @State private var loading = false
    @State private var problem: String?
    @State private var asking = false

    init(provider: Provider) {
        self.provider = provider
        _address = AppStorage(wrappedValue: "", provider.addressPrefKey)
        _model = AppStorage(wrappedValue: "", provider.modelPrefKey)
    }

    var body: some View {
        if provider.hasOwnAddress {
            TextField(provider.addressHint, text: $address)
                .keyboardType(.URL)
                .textInputAutocapitalization(.never)
                .autocorrectionDisabled()
        }
        if provider != .local {
            KeyRow(account: provider.rawValue, title: "API key",
                   help: provider.keyPage.map { "Create one at \($0). It stays in this phone's Keychain." } ?? "Only if the service asks for one.",
                   optional: !provider.needsKey) {
                asking = !provider.maySend
                Task { await load() }
            }
        }
        HStack {
            Text("Model")
            Spacer()
            if models.isEmpty {
                TextField(provider == .claude ? ClaudeClient.defaultModel : "model name", text: $model)
                    .multilineTextAlignment(.trailing)
                    .textInputAutocapitalization(.never)
                    .autocorrectionDisabled()
                    .foregroundStyle(Theme.secondary)
            } else {
                Picker("Model", selection: $model) {
                    if provider == .claude { Text("Default (\(ClaudeClient.defaultModel))").tag("") }
                    else if model.isEmpty { Text("Choose…").tag("") }
                    if !model.isEmpty && !models.contains(model) { Text(model).tag(model) }
                    ForEach(models, id: \.self) { Text($0).tag($0) }
                }
                .labelsHidden()
            }
        }
        Button { Task { await load() } } label: {
            HStack {
                Text(models.isEmpty ? "Check and list models" : "Refresh the list")
                if loading { Spacer(); ProgressView() }
            }
        }
        .disabled(loading)
        if let problem { Text(problem).font(.footnote).foregroundStyle(Theme.warnText) }
        if let service = provider.permissionName, !provider.address.isEmpty {
            PermissionRow(service: service, title: "Send transcripts to \(provider.company)", detail: Provider.sentToWriter, asking: $asking)
                .id(service)
        }
    }

    private func load() async {
        guard !loading else { return }
        loading = true
        problem = nil
        do { models = try await provider.availableModels() } catch {
            models = []
            problem = error.localizedDescription
        }
        loading = false
    }
}

/// Settings › Transcription: Whisper on the phone, or Soniox in the cloud.
struct TranscriptionSection: View {
    @AppStorage(PrefKey.transcriber) private var transcriber = "whisper"
    @AppStorage(PrefKey.whisperModel) private var whisperModel = WhisperModel.turbo.rawValue
    @AppStorage(PrefKey.spokenLanguage) private var spokenLanguage = "auto"
    @AppStorage(PrefKey.vocabulary) private var vocabulary = ""
    @ObservedObject private var store = WhisperStore.shared
    @State private var editingWords = false
    @State private var asking = false

    private static let codes = ["en", "he", "ar", "zh", "cs", "nl", "fr", "de", "el", "hi", "hu", "id", "it", "ja", "ko", "pl", "pt", "ro", "ru", "es", "sv", "th", "tr", "uk", "vi"]
    private static let languages = codes.map { ($0, Locale(identifier: "en").localizedString(forLanguageCode: $0) ?? $0) }.sorted { $0.1 < $1.1 }

    private var words: [String] { vocabulary.split(whereSeparator: \.isNewline).map(String.init) }
    private var model: WhisperModel { WhisperModel(rawValue: whisperModel) ?? .turbo }

    var body: some View {
        Section {
            Picker("Transcribe with", selection: $transcriber) {
                Text("Whisper, on this phone (free)").tag("whisper")
                Text("Soniox, in the cloud").tag("soniox")
            }
            if transcriber == "whisper" {
                Picker("Speech model", selection: $whisperModel) {
                    ForEach(WhisperModel.allCases) { Text($0.name).tag($0.rawValue) }
                }
                modelRow
            } else {
                KeyRow(account: Keychain.soniox, title: "Soniox key", help: "Create one at console.soniox.com. It stays in this phone's Keychain.") {
                    asking = !Permission.has(Permission.soniox)
                }
                PermissionRow(service: Permission.soniox, title: "Send audio to Soniox",
                              detail: "To transcribe a call, Callfolio sends its audio and your names and jargon. Both are deleted there once the transcript is back.",
                              asking: $asking)
            }
            Picker("Language spoken", selection: $spokenLanguage) {
                Text("Detect").tag("auto")
                ForEach(Self.languages, id: \.0) { Text($0.1).tag($0.0) }
            }
            Button { editingWords = true } label: {
                VStack(alignment: .leading, spacing: 10) {
                    HStack {
                        Text("Names and jargon").foregroundStyle(Theme.ink)
                        Spacer()
                        Text("\(words.count)").foregroundStyle(Theme.secondary)
                        Image(systemName: "chevron.right")
                            .font(.system(size: 12, weight: .semibold))
                            .foregroundStyle(Theme.secondary)
                    }
                    if !words.isEmpty {
                        FlowLayout(spacing: 6) {
                            ForEach(words.prefix(8), id: \.self) { Chip(text: $0) }
                            if words.count > 8 { Chip(text: "+\(words.count - 8)", fg: Theme.accent, bg: Theme.accentTint) }
                        }
                    }
                }
                .padding(.vertical, 4)
            }
        } header: { Text("Transcription") } footer: {
            Text(transcriber == "whisper"
                 ? "The audio never leaves this phone. Long calls take a few minutes and Callfolio has to stay open while it works. The model that writes the note uses your names and jargon to fix misheard words."
                 : "The audio is uploaded to Soniox and deleted there once the transcript is back. Faster on long calls, and it listens for your names and jargon.")
        }
        .sheet(isPresented: $editingWords) { VocabularyEditor() }
    }

    @ViewBuilder private var modelRow: some View {
        VStack(alignment: .leading, spacing: 8) {
            Text(model.detail).font(.footnote).foregroundStyle(Theme.secondary)
            if store.downloading == model {
                ProgressView(value: store.fraction) {
                    Text("Downloading · \(Int(store.fraction * 100))% of \(model.megabytes) MB").font(.footnote)
                }
                Button("Stop") { store.cancel() }.buttonStyle(.bordered)
            } else if model.isDownloaded {
                HStack {
                    Label("On this phone", systemImage: "checkmark.circle.fill")
                        .font(.footnote.weight(.semibold)).foregroundStyle(Theme.ok)
                    Spacer()
                    Button("Delete", role: .destructive) { store.delete(model) }.buttonStyle(.borderless).font(.footnote)
                }
            } else {
                Button("Download · \(model.megabytes) MB") { store.download(model) }
                    .prominent()
                    .disabled(store.downloading != nil)
            }
            if let error = store.error { Text(error).font(.footnote).foregroundStyle(Theme.warnText) }
        }
        .padding(.vertical, 2)
    }
}

/// The user's OK to send calls to one service: a question right after they add its key, and a switch to change it later.
struct PermissionRow: View {
    let title: String
    let detail: String
    @Binding var asking: Bool
    @AppStorage private var allowed: Bool

    init(service: String, title: String, detail: String, asking: Binding<Bool>) {
        self.title = title
        self.detail = detail
        _asking = asking
        _allowed = AppStorage(wrappedValue: false, Permission.key(service))
    }

    var body: some View {
        VStack(alignment: .leading, spacing: 6) {
            Toggle(title, isOn: $allowed)
            Text(allowed ? detail : "\(detail) Off: nothing is sent.").font(.caption).foregroundStyle(Theme.secondary)
            Link("Privacy policy", destination: Permission.policy).font(.caption)
        }
        .alert("\(title)?", isPresented: $asking) {
            Button("Allow") { allowed = true }
            Button("Don't Allow", role: .cancel) { allowed = false }
        } message: {
            Text("\(detail) You can change this in Settings.")
        }
    }
}

/// One API key: whether it is there, and a field to add, replace or remove it. Never shows the key itself.
struct KeyRow: View {
    let account: String
    let title: String
    let help: String
    var optional = false
    var onSaved: () -> Void = {}
    @State private var saved = false
    @State private var editing = false
    @State private var draft = ""
    @State private var failed = false

    var body: some View {
        VStack(alignment: .leading, spacing: 8) {
            HStack {
                Text(title)
                Spacer()
                if !editing {
                    if saved {
                        status("Saved", "checkmark.circle.fill", Theme.ok)
                    } else if !optional {
                        status("Missing", "exclamationmark.circle.fill", Theme.warn)
                    }
                }
                Button(editing ? "Cancel" : (saved ? "Replace" : "Add")) {
                    editing.toggle()
                    draft = ""
                    failed = false
                }
                .buttonStyle(.borderless)
            }
            if editing {
                SecureField("Paste the key", text: $draft)
                    .textContentType(.oneTimeCode) // keeps iOS from offering to save it as a password
                    .textInputAutocapitalization(.never)
                    .autocorrectionDisabled()
                    .textFieldStyle(.roundedBorder)
                Text(help).font(.caption).foregroundStyle(Theme.secondary)
                if failed {
                    Text("iOS did not store the key. Try again.").font(.caption).foregroundStyle(Theme.warnText)
                }
                HStack {
                    Button("Save") {
                        failed = !Keychain.set(draft, for: account)
                        refresh()
                        if !failed { editing = false; draft = ""; hideKeyboard(); onSaved() }
                    }
                    .prominent()
                    .disabled(draft.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
                    if saved {
                        Button("Remove", role: .destructive) {
                            Keychain.set(nil, for: account)
                            refresh()
                            editing = false
                        }
                        .buttonStyle(.bordered)
                    }
                }
            }
        }
        .padding(.vertical, 2)
        .onAppear(perform: refresh)
    }

    private func status(_ text: String, _ icon: String, _ color: Color) -> some View {
        Label(text, systemImage: icon).labelStyle(.titleAndIcon).font(.footnote.weight(.semibold)).foregroundStyle(color)
    }

    private func refresh() { saved = Keychain.has(account) }
}

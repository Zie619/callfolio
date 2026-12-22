import SwiftUI

struct SettingsView: View {
    @AppStorage(PrefKey.userName) private var userName = ""
    @AppStorage(PrefKey.keepAudioDays) private var keepAudioDays = 30
    @AppStorage(PrefKey.appearance) private var appearance = "dark"
    @State private var audioBytes: Int64 = 0

    var body: some View {
        NavigationStack {
            Form {
                Section {
                    TextField("Your name", text: $userName)
                        .submitLabel(.done)
                } header: { Text("You") } footer: {
                    Text("Tells the model which speaker is you.")
                }

                ProviderSection()
                TranscriptionSection()
                SavingSection()

                Section {
                    RecorderSettingsRow()
                } footer: {
                    Text("Callfolio downloads calls from the recorder over Bluetooth and processes them like any other call.")
                }

                Section("Appearance") {
                    Picker("Theme", selection: $appearance) {
                        Text("Dark").tag("dark")
                        Text("Light").tag("light")
                        Text("System").tag("system")
                    }
                    .pickerStyle(.segmented)
                }

                Section {
                    Stepper("Keep audio \(keepAudioDays) days", value: $keepAudioDays, in: 1...365)
                    HStack {
                        Text("Audio on this phone")
                        Spacer()
                        Text(ByteCountFormatter.string(fromByteCount: audioBytes, countStyle: .file)).foregroundStyle(Theme.secondary)
                    }
                } header: { Text("Storage") } footer: {
                    Text("After that the audio is deleted. Notes and transcripts stay.")
                }

                Section {
                    Link("Privacy policy", destination: Permission.policy)
                    Link("Help and source code", destination: Permission.project)
                    LabeledContent("Version", value: Bundle.main.object(forInfoDictionaryKey: "CFBundleShortVersionString") as? String ?? "")
                }
            }
            .scrollContentBackground(.hidden)
            .scrollDismissesKeyboard(.immediately)
            .background(Theme.ground)
            .navigationTitle("Settings")
            .toolbar {
                ToolbarItemGroup(placement: .keyboard) {
                    Spacer()
                    Button("Done") { hideKeyboard() }
                }
            }
            .onAppear { audioBytes = AudioStore.bytesUsed() }
        }
    }
}

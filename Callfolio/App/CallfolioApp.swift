import SwiftUI
import SwiftData
import UserNotifications

@main
struct CallfolioApp: App {
    let container: ModelContainer
    @StateObject private var pipeline: Pipeline
    @StateObject private var recipes: RecipeStore
    @StateObject private var recorder = RecorderSync.shared
    @Environment(\.scenePhase) private var scenePhase

    init() {
        Prefs.registerDefaults()
        do {
            container = try ModelContainer(for: Call.self)
        } catch {
            fatalError("Could not open the local database: \(error)")
        }
        // Set up here, not in a view: iOS can relaunch Callfolio in the background for a recorder event,
        // with no window, and the recorder sync needs the pipeline then too.
        let p = Pipeline()
        let r = RecipeStore()
        p.attach(context: container.mainContext, recipes: r)
        _pipeline = StateObject(wrappedValue: p)
        _recipes = StateObject(wrappedValue: r)
        RecorderSync.shared.start(pipeline: p)
        RecorderLiveStatus.shared.attach(recorder: RecorderSync.shared, pipeline: p)
    }

    var body: some Scene {
        WindowGroup {
            RootView()
                .environmentObject(pipeline)
                .environmentObject(recipes)
                .environmentObject(recorder)
                .tint(Theme.accent)
                .task {
                    #if DEBUG
                    if CommandLine.arguments.contains("--demo") { DemoData.apply(context: container.mainContext) }
                    #endif
                    AudioStore.deleteExpiredAudio(context: container.mainContext)
                    pipeline.resumeUnfinished()
                    if !DemoMode.on { _ = try? await UNUserNotificationCenter.current().requestAuthorization(options: [.alert, .sound]) }
                }
                .onOpenURL { url in
                    #if DEBUG
                    if url.scheme == "callfolio", url.host == "demo" {
                        DemoData.apply(context: container.mainContext)
                        return
                    }
                    if url.scheme == "callfolio", url.host == "demo-pair" {
                        RecorderSync.shared.pairDemo(family: .sz2)
                        return
                    }
                    if url.scheme == "callfolio", url.host == "demo-record" {
                        RecorderSync.shared.toggleDemoRecording()
                        return
                    }
                    #endif
                    // Audio shared to Callfolio ("Open in…" / share sheet) is imported like a picked file.
                    guard url.isFileURL else { return }
                    Task { _ = await pipeline.importFiles([url]) }
                }
        }
        .modelContainer(container)
        .onChange(of: scenePhase) { _, phase in
            switch phase {
            case .active:
                recorder.appBecameActive()
                // iOS lets Callfolio start the Lock Screen status only while Callfolio is open.
                RecorderLiveStatus.shared.refresh()
                pipeline.resumeUnfinished()
            case .background:
                recorder.scheduleRefresh()
            default:
                break
            }
        }
        .backgroundTask(.appRefresh(RecorderSync.refreshTaskId)) {
            await RecorderSync.shared.backgroundRefresh()
        }
    }
}

struct RootView: View {
    @AppStorage(PrefKey.appearance) private var appearance = "dark"
    /// Debug builds can start on another tab, for screenshots: --tab 2
    @State private var tab = RootView.firstTab

    private static var firstTab: Int {
        #if DEBUG
        let args = CommandLine.arguments
        if let i = args.firstIndex(of: "--tab"), i + 1 < args.count { return Int(args[i + 1]) ?? 0 }
        #endif
        return 0
    }

    var body: some View {
        TabView(selection: $tab) {
            CallsView()
                .tabItem { Label("Calls", systemImage: "waveform") }
                .tag(0)
            RecipesView()
                .tabItem { Label("Recipes", systemImage: "doc.text") }
                .tag(1)
            SettingsView()
                .tabItem { Label("Settings", systemImage: "slider.horizontal.3") }
                .tag(2)
        }
        .preferredColorScheme(Theme.colorScheme(for: appearance))
    }
}

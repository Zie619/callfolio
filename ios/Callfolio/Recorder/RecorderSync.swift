import Foundation
import CoreBluetooth
import UIKit
import UserNotifications
import BackgroundTasks

/// Keeps Callfolio in sync with the paired recorder: connects when it is in range, downloads new recordings,
/// hands them to the pipeline, and deletes recordings Callfolio already saved once they are older than the
/// retention period.
@MainActor
final class RecorderSync: ObservableObject {
    static let shared = RecorderSync()
    /// Read from Info.plist, not built from the bundle id: AltStore, SideStore and Sideloadly change the bundle id when
    /// they sign the app, and iOS only accepts the id that is in the list.
    static let refreshTaskId = (Bundle.main.object(forInfoDictionaryKey: "BGTaskSchedulerPermittedIdentifiers") as? [String])?.first
        ?? "callfolio.recorder-sync"

    struct Paired: Codable, Equatable {
        var id: UUID
        var name: String
        var family: RecorderFamily
        var bytesPerSec: Double
        /// True once Callfolio has downloaded and decoded a recording from it. Deleting waits for this.
        var verified = false
        var demo = false
    }

    enum Phase: Equatable {
        case notPaired, bluetoothOff, unauthorized, searching, connecting, connected, syncing
    }

    struct Progress: Equatable {
        var title: String
        var index: Int
        var count: Int
        var bytes: Int
        var total: Int?
        var fraction: Double? { total.flatMap { $0 > 0 ? min(1, Double(bytes) / Double($0)) : nil } }
    }

    @Published private(set) var paired: Paired?
    @Published private(set) var phase: Phase = .notPaired
    @Published private(set) var info = RecorderClient.Info()
    @Published private(set) var files: [RecorderFile] = []
    @Published private(set) var ledger = RecorderLedger()
    @Published private(set) var progress: Progress?
    @Published private(set) var lastSync: Date?
    @Published private(set) var lastError: String?
    @Published private(set) var scanResults: [ScannedRecorder] = []
    @Published private(set) var scanning = false
    @Published private(set) var bluetooth: CBManagerState = .unknown
    /// Recordings that were already on the recorder at pairing, waiting for "import all" or "only new".
    @Published var waitingChoice = 0
    @Published private(set) var logLines: [String] = []
    /// The recording the recorder is making right now, as far as Callfolio can tell: the recorder dropped Bluetooth
    /// to record (see `offlineSince`), or, on a recorder that stays connected, a file that keeps growing.
    @Published private(set) var recordingNow: RecordingDetector.Live?
    /// When the recorder dropped the connection on its own. The S100525 turns Bluetooth off while it records:
    /// it disconnects the second a recording starts and comes back a second after it stops.
    /// Kept across relaunches; cleared when the recorder is back.
    private(set) var offlineSince: Date?
    /// After the recorder is back: check that a recording really was made, for the log.
    private var confirmSince: Date?

    private var link: BLELink?
    private var fake: FakeRecorder?
    private var client: RecorderClient?
    private weak var pipeline: Pipeline?
    private var syncTask: Task<Void, Never>?
    private var watchTask: Task<Void, Never>?
    private var detector = RecordingDetector()
    private var probing = false
    private var lastLiveHint = Date.distantPast
    private var pairing: ScannedRecorder?
    private var lastProgressUpdate = Date.distantPast
    private var queuedSync = false

    private init() {
        if let data = UserDefaults.standard.data(forKey: PrefKey.recorderPaired) {
            paired = try? JSONDecoder().decode(Paired.self, from: data)
        }
        lastSync = UserDefaults.standard.object(forKey: PrefKey.recorderLastSync) as? Date
        if let paired { ledger = RecorderLedger.load(recorder: paired.id.uuidString) }
        if paired != nil, let since = UserDefaults.standard.object(forKey: PrefKey.recorderOfflineSince) as? Date {
            offlineSince = since
            recordingNow = Self.offlineRecording(since)
        }
        trimLogFile()
    }

    // MARK: - Start

    /// Called at launch (also when iOS relaunches Callfolio in the background for a Bluetooth event).
    func start(pipeline: Pipeline) {
        self.pipeline = pipeline
        guard let paired else { phase = .notPaired; return }
        if paired.demo {
            #if DEBUG
            connectDemo()
            #endif
        } else {
            ensureLink()
            reconnect()
        }
    }

    private func ensureLink() {
        guard link == nil else { return }
        let l = BLELink()
        l.log = { [weak self] in self?.log($0) }
        l.onState = { [weak self] s in self?.bluetoothChanged(s) }
        l.onScan = { [weak self] r in self?.scanned(r) }
        l.onReady = { [weak self] layout, name in self?.ready(layout: layout, name: name) }
        l.onDisconnect = { [weak self] e in self?.lost(e) }
        link = l
    }

    private func bluetoothChanged(_ s: CBManagerState) {
        bluetooth = s
        switch s {
        case .poweredOn:
            if paired != nil { reconnect() } else { phase = .notPaired }
        case .unauthorized:
            phase = .unauthorized
        case .poweredOff, .resetting, .unsupported:
            phase = paired == nil ? .notPaired : .bluetoothOff
        default:
            break
        }
    }

    private func reconnect() {
        guard let paired, !paired.demo, let link, link.state == .poweredOn else { return }
        if link.connect(id: paired.id) {
            if !link.isConnected { phase = .searching }
        } else {
            phase = .searching
            log("iOS does not know this recorder any more; scanning for it")
            startScan()
        }
    }

    // MARK: - Pairing

    func startScan() {
        ensureLink()
        scanResults = []
        scanning = true
        link?.startScan()
        if link?.state == .unauthorized { phase = .unauthorized }
    }

    func stopScan() {
        scanning = false
        link?.stopScan()
    }

    private func scanned(_ r: ScannedRecorder) {
        if let i = scanResults.firstIndex(where: { $0.id == r.id }) {
            scanResults[i] = r
        } else {
            scanResults.append(r)
        }
        // Re-pair automatically if iOS forgot the paired recorder but it shows up again.
        if let paired, pairing == nil, !paired.demo, r.name == paired.name, r.id != paired.id, phase == .searching {
            log("found \(r.name) under a new Bluetooth id")
            pair(r)
        }
    }

    func pair(_ r: ScannedRecorder) {
        stopScan()
        pairing = r
        phase = .connecting
        lastError = nil
        if link?.connect(scanned: r) != true {
            lastError = "Could not reach \(r.name). Turn it on and try again."
            pairing = nil
            phase = paired == nil ? .notPaired : .searching
        }
    }

    func forget() {
        syncTask?.cancel()
        stopWatching()
        setOffline(nil)
        link?.disconnect()
        client = nil
        fake = nil
        paired = nil
        files = []
        info = .init()
        progress = nil
        waitingChoice = 0
        UserDefaults.standard.removeObject(forKey: PrefKey.recorderPaired)
        phase = .notPaired
        log("forgot the recorder")
    }

    private func savePaired() {
        if let paired, let data = try? JSONEncoder().encode(paired) {
            UserDefaults.standard.set(data, forKey: PrefKey.recorderPaired)
        }
    }

    // MARK: - Connected

    private func ready(layout: BLELink.Layout, name: String) {
        guard let link else { return }
        if let p = pairing {
            // The name seen while scanning (the advertised name) decides the family, as in the official app.
            let (family, bps) = Self.family(name: p.name, layout: layout, log: log)
            paired = Paired(id: p.id, name: p.name, family: family, bytesPerSec: bps)
            pairing = nil
            savePaired()
            ledger = RecorderLedger.load(recorder: p.id.uuidString)
            log("paired with \(p.name) (\(family.label))")
        } else if var p = paired, (layout == .esp32) != (p.family == .esp32) {
            // Reconnects keep the paired name and family (iOS may report a different GAP name), unless the
            // Bluetooth layout contradicts the command set.
            (p.family, p.bytesPerSec) = Self.family(name: nil, layout: layout, log: log)
            paired = p
            savePaired()
        }
        guard let paired else { return }
        attach(transport: link, family: paired.family, bps: paired.bytesPerSec)
    }

    static func family(name: String?, layout: BLELink.Layout, log: (String) -> Void) -> (RecorderFamily, Double) {
        let fromLayout: RecorderFamily
        switch layout {
        case .esp32: fromLayout = .esp32
        case .aa55(let zero): fromLayout = zero ? .sz2 : .sz
        }
        if let m = RecorderNames.match(name) {
            if (layout == .esp32) == (m.family == .esp32) { return m }
            log("name says \(m.family.label) but the Bluetooth layout says \(layout == .esp32 ? "ESP32" : "55 AA"); following the layout")
        } else {
            log("unknown name \(name ?? "?"); using \(fromLayout.label) from the Bluetooth layout")
        }
        return (fromLayout, RecorderNames.bytesPerSec(name: nil, family: fromLayout))
    }

    private func attach(transport: RecorderTransport, family: RecorderFamily, bps: Double) {
        let c = RecorderClient(family: family, bytesPerSec: bps, transport: transport) { [weak self] in self?.log($0) }
        c.password = Prefs.recorderPassword
        c.onLive = { [weak self] in self?.liveHint() }
        client = c
        phase = .connected
        log("ready: \(family.label)")
        startWatching()
        if let since = offlineSince {
            // Back after recording: the recording has ended. The sync below downloads it.
            let mins = Int(Date().timeIntervalSince(since) / 60)
            log("recorder back after \(mins) min offline: recording finished")
            confirmSince = since
            setOffline(nil)
        }
        if Prefs.recorderAutoSync || ledger.entries.isEmpty { sync() }
    }

    /// True when the recorder itself closed the connection, as it does when a recording starts, rather than
    /// the link timing out (out of range or asleep) or Callfolio disconnecting.
    nonisolated static func isRecordingDisconnect(_ error: Error?) -> Bool {
        (error as? CBError)?.code == .peripheralDisconnected
    }

    static func offlineRecording(_ since: Date) -> RecordingDetector.Live {
        RecordingDetector.Live(key: "offline-\(Int(since.timeIntervalSince1970))", title: "Recording",
                               startedAt: since, lastGrowth: since)
    }

    private func setOffline(_ since: Date?) {
        offlineSince = since
        if let since {
            UserDefaults.standard.set(since, forKey: PrefKey.recorderOfflineSince)
            recordingNow = Self.offlineRecording(since)
        } else {
            UserDefaults.standard.removeObject(forKey: PrefKey.recorderOfflineSince)
            if recordingNow?.key.hasPrefix("offline-") == true { recordingNow = nil }
        }
    }

    private func lost(_ error: Error?) {
        let wasConnected = client != nil
        client?.disconnected()
        client = nil
        progress = nil
        stopWatching()
        if wasConnected, pairing == nil, paired != nil, Self.isRecordingDisconnect(error) {
            log("the recorder closed the connection: it does this when it starts recording")
            setOffline(.now)
        }
        if let e = error as? RecorderError, case .refused = e { lastError = e.localizedDescription }
        if pairing != nil {
            pairing = nil
            lastError = lastError ?? "Could not connect. Make sure the recorder is on and not connected to its own app."
            phase = paired == nil ? .notPaired : .searching
        }
        guard paired != nil else { return }
        phase = .searching
        // Wait for it to come back in range. iOS keeps the request open with no time limit.
        reconnect()
    }

    // MARK: - Sync

    var isConnected: Bool { client?.connected == true }

    /// Lists the recorder and downloads anything new. Safe to call any time; it runs once at a time.
    func sync() {
        guard client != nil else {
            if paired != nil && !(paired?.demo ?? false) { reconnect() }
            return
        }
        guard syncTask == nil else { queuedSync = true; return }
        syncTask = Task { [weak self] in
            await self?.runSync()
            self?.syncTask = nil
            if self?.queuedSync == true {
                self?.queuedSync = false
                self?.sync()
            }
        }
    }

    // MARK: - Recording check

    /// While connected and Callfolio is open, list the recorder every 4 s: keeps "On the recorder" current and, on a
    /// recorder that stays connected while recording, spots the growing file. Nothing runs in the background:
    /// the S100525 drops Bluetooth to record, and that disconnect wakes Callfolio by itself.
    private func startWatching() {
        watchTask?.cancel()
        detector.reset()
        if recordingNow?.key.hasPrefix("offline-") != true { recordingNow = nil }
        watchTask = Task { [weak self] in
            var lastFullSync = Date()
            while !Task.isCancelled {
                try? await Task.sleep(nanoseconds: 4_000_000_000)
                guard let self, !Task.isCancelled else { return }
                guard UIApplication.shared.applicationState == .active else { continue }
                await self.probe()
                // As before: with Callfolio open, a full sync every two minutes.
                if Prefs.recorderAutoSync, Date().timeIntervalSince(lastFullSync) > 120 {
                    lastFullSync = .now
                    self.sync()
                }
            }
        }
    }

    private func stopWatching() {
        watchTask?.cancel()
        watchTask = nil
        detector.reset()
        if recordingNow != nil && recordingNow?.key.hasPrefix("offline-") != true { recordingNow = nil }
    }

    /// One quiet list, compared with the last one.
    private func probe() async {
        guard let client, client.connected, syncTask == nil, !probing else { return }
        probing = true
        defer { probing = false }
        guard let listed = try? await client.list(quiet: true) else { return }
        observe(listed)
        if files != listed, syncTask == nil { files = listed }
        // A finished recording Callfolio has not seen (too short to catch growing, or recorded while away).
        if Prefs.recorderAutoSync, syncTask == nil,
           listed.contains(where: { ledger[$0.key] == nil && $0.key != detector.live?.key }) {
            sync()
        }
    }

    /// Feeds a list to the recording detector and acts on what changed.
    private func observe(_ listed: [RecorderFile]) {
        switch detector.update(listed) {
        case .started(let l):
            log("recording now: \(l.title), since \(RecorderDates.format(l.startedAt, "HH:mm:ss"))")
            recordingNow = l
        case .ended(let l):
            log("recording finished: \(l.title)")
            recordingNow = nil
            if Prefs.recorderAutoSync { sync() }
        case nil:
            if recordingNow != detector.live { recordingNow = detector.live }
        }
    }

    /// Data on the live channel: a hint that something changed. Look at the list now rather than in a few seconds.
    private func liveHint() {
        let now = Date()
        if now.timeIntervalSince(lastLiveHint) > 60 { log("live channel active") }
        guard now.timeIntervalSince(lastLiveHint) > 2 else { return }
        lastLiveHint = now
        Task { await probe() }
    }

    func appBecameActive() {
        guard paired != nil else { return }
        if client == nil { reconnect(); return }
        if Prefs.recorderAutoSync, Date().timeIntervalSince(lastSync ?? .distantPast) > 30 { sync() }
    }

    /// Background app refresh: a short window to look for new recordings. A download that starts keeps
    /// Callfolio running through its Bluetooth events.
    func backgroundRefresh() async {
        scheduleRefresh()
        guard paired != nil else { return }
        if client == nil { reconnect(); return }
        sync()
        await syncTask?.value
    }

    func scheduleRefresh() {
        guard paired != nil else { return }
        let req = BGAppRefreshTaskRequest(identifier: Self.refreshTaskId)
        req.earliestBeginDate = Date(timeIntervalSinceNow: 30 * 60)
        try? BGTaskScheduler.shared.submit(req)
    }

    private func runSync() async {
        // A recording check may be halfway through a list: let it finish (one command at a time).
        while probing { try? await Task.sleep(nanoseconds: 100_000_000) }
        guard let client, let paired else { return }
        let rid = paired.id.uuidString
        var bg: UIBackgroundTaskIdentifier = .invalid
        bg = UIApplication.shared.beginBackgroundTask(withName: "callfolio.recorder") {
            UIApplication.shared.endBackgroundTask(bg)
            bg = .invalid
        }
        defer { if bg != .invalid { UIApplication.shared.endBackgroundTask(bg) } }

        phase = .syncing
        lastError = nil
        client.password = Prefs.recorderPassword
        log("sync start")
        ledger = RecorderLedger.load(recorder: rid)
        let firstTime = ledger.entries.isEmpty

        await client.setClock()
        let i = await client.readInfo()
        if i != RecorderClient.Info() { info = i }

        var listed: [RecorderFile]
        do {
            let first = try await client.list()
            observe(first)
            // A recording still being written changes size between two lists: leave it for next time.
            try? await Task.sleep(nanoseconds: 2_500_000_000)
            let second = (try? await client.list()) ?? first
            observe(second)
            let before = Dictionary(first.map { ($0.key, $0) }, uniquingKeysWith: { a, _ in a })
            let growing = Set(second.filter { f in
                guard let b = before[f.key] else { return true }
                return b.size != f.size || b.durationSec != f.durationSec
            }.map(\.key))
            // Also skip the file the recording check saw growing: the recorder may write in blocks, so a
            // recording can look still for 2.5 s.
            let recording = growing.union(detector.live.map { [$0.key] } ?? [])
            if !recording.isEmpty { log("still recording: \(recording.count) file(s), skipped for now") }
            listed = second.filter { !recording.contains($0.key) }
            files = second
            if let since = confirmSince {
                confirmSince = nil
                let made = second.filter { ($0.recordedAt ?? .distantPast) >= since.addingTimeInterval(-90) }
                log(made.isEmpty
                    ? "no new recording since \(RecorderDates.format(since, "HH:mm:ss")): the recorder was switched off or asleep, not recording"
                    : "recorded while offline: " + made.map { "\($0.title) (\(Int($0.durationSec)) s)" }.joined(separator: ", "))
            }
        } catch {
            fail(error)
            return
        }
        log("recorder has \(files.count) recording(s)")

        if firstTime && !listed.isEmpty {
            // Already on the recorder before pairing: ask before importing (and paying for) all of them.
            ledger.see(listed, as: .skipped)
            waitingChoice = listed.count
        } else {
            let new = ledger.see(listed)
            if !new.isEmpty { log("\(new.count) new") }
        }
        ledger.save(recorder: rid)

        let queue = ledger.toDownload(listed)
        var imported = 0
        for (n, f) in queue.enumerated() {
            if Task.isCancelled || !client.connected { break }
            progress = Progress(title: f.title, index: n + 1, count: queue.count, bytes: 0, total: f.size)
            do {
                let ok = try await fetch(f, client: client, recorder: rid)
                if ok { imported += 1 }
            } catch {
                ledger[f.key]?.failures += 1
                ledger[f.key]?.note = error.localizedDescription
                fail(error, keepPhase: true)
                if case RecorderError.disconnected = error { break }
            }
            ledger.save(recorder: rid)
        }
        progress = nil

        await cleanUp(client: client, listed: files, recorder: rid)

        lastSync = .now
        UserDefaults.standard.set(lastSync, forKey: PrefKey.recorderLastSync)
        if client.connected { phase = .connected }
        log("sync done: \(imported) imported")
        if imported > 0 && UIApplication.shared.applicationState != .active {
            let content = UNMutableNotificationContent()
            content.title = imported == 1 ? "New call from the recorder" : "\(imported) new calls from the recorder"
            content.body = "Callfolio is transcribing. Open Callfolio if it pauses."
            try? await UNUserNotificationCenter.current().add(UNNotificationRequest(identifier: "recorder-\(Date().timeIntervalSince1970)", content: content, trigger: nil))
        }
    }

    /// Downloads, decodes and hands one recording to the pipeline. Returns true when a call was added.
    private func fetch(_ f: RecorderFile, client: RecorderClient, recorder rid: String) async throws -> Bool {
        let raw = RecorderLedger.rawURL(recorder: rid, key: f.key)
        let started = Date()
        let size = try await client.download(f, to: raw) { [weak self] got, total in
            guard let self else { return }
            if Date().timeIntervalSince(self.lastProgressUpdate) > 0.25 || got == total {
                self.lastProgressUpdate = Date()
                self.progress?.bytes = got
                if let total { self.progress?.total = total }
            }
        }
        let secs = Date().timeIntervalSince(started)
        log("downloaded \(f.title): \(size) B in \(String(format: "%.1f", secs)) s")

        let head = (try? FileHandle(forReadingFrom: raw).readData(ofLength: 82 * 64)) ?? Data()
        let paired = self.paired
        let format = RecorderAudio.sniff(head, family: paired?.family, bytesPerSec: paired?.bytesPerSec ?? 0)
        log("audio format: \(format.label) (first bytes \(hex(head, limit: 8)))")
        ledger[f.key]?.format = format.rawValue
        ledger[f.key]?.downloadedAt = .now
        ledger[f.key]?.size = size

        let filename = "\(UUID().uuidString).m4a"
        let dest = AudioStore.directory.appendingPathComponent(filename)
        let seconds: Double
        do {
            seconds = try await Task.detached(priority: .userInitiated) {
                try RecorderAudio.convert(raw: raw, format: format, to: dest)
            }.value
        } catch let e as RecorderAudio.Failure {
            if case .unsupported = e {
                ledger[f.key]?.state = .undecodable
                ledger[f.key]?.note = e.localizedDescription
                lastError = e.localizedDescription
                log(e.localizedDescription)
                return false
            }
            if (ledger[f.key]?.failures ?? 0) >= 2 {
                ledger[f.key]?.state = .undecodable
            }
            throw e
        }
        guard seconds > 0.5 else {
            try? FileManager.default.removeItem(at: dest)
            throw RecorderAudio.Failure.decode("no audio in it")
        }
        if f.durationSec > 10, abs(seconds - f.durationSec) / f.durationSec > 0.1 {
            log("length check: decoded \(Int(seconds)) s, the size suggests \(Int(f.durationSec)) s")
        }

        let recordedAt = f.recordedAt ?? Date().addingTimeInterval(-seconds)
        let callId = pipeline?.addRecorderCall(filename: filename, duration: seconds, recordedAt: recordedAt,
                                               originalName: "Recorder \(f.title)")
        ledger[f.key]?.state = .imported
        ledger[f.key]?.callId = callId
        ledger[f.key]?.decodedSeconds = seconds
        ledger[f.key]?.note = nil
        try? FileManager.default.removeItem(at: raw)
        if var p = self.paired, !p.verified {
            p.verified = true
            self.paired = p
            savePaired()
            log("recorder verified: list, download and decode all work")
        }
        return true
    }

    /// Deletes recordings Callfolio has saved once they are older than the retention period.
    private func cleanUp(client: RecorderClient, listed: [RecorderFile], recorder rid: String) async {
        guard Prefs.recorderCleanup, paired?.verified == true, client.connected else { return }
        let old = ledger.toDelete(listed, keepDays: Prefs.keepAudioDays)
        guard !old.isEmpty else { return }
        log("deleting \(old.count) recording(s) older than \(Prefs.keepAudioDays) days that Callfolio already saved")
        var removed = Set<String>()
        for f in old {
            do {
                try await client.delete(f)
                ledger[f.key]?.state = .deleted
                ledger[f.key]?.deletedAt = .now
                removed.insert(f.key)
            } catch {
                log("delete \(f.title): \(error.localizedDescription)")
                break
            }
        }
        ledger.save(recorder: rid)
        files.removeAll { removed.contains($0.key) }
    }

    private func fail(_ error: Error, keepPhase: Bool = false) {
        lastError = error.localizedDescription
        log("error: \(error.localizedDescription)")
        if !keepPhase { phase = client?.connected == true ? .connected : .searching }
    }

    // MARK: - User choices

    /// Answer to "import the recordings already on the recorder?".
    func importExisting(_ all: Bool) {
        guard let paired else { return }
        if all {
            for (k, e) in ledger.entries where e.state == .skipped { ledger.entries[k]?.state = .new }
            ledger.save(recorder: paired.id.uuidString)
        }
        waitingChoice = 0
        if all { sync() }
    }

    /// Import one recording that was skipped or failed.
    func importOne(_ f: RecorderFile) {
        guard let paired else { return }
        if ledger[f.key] == nil { ledger.see([f]) }
        ledger[f.key]?.state = .new
        ledger[f.key]?.failures = 0
        ledger.save(recorder: paired.id.uuidString)
        sync()
    }

    func state(of f: RecorderFile) -> RecorderLedger.State? { ledger[f.key]?.state }

    // MARK: - Demo (simulator has no Bluetooth)

    #if DEBUG
    /// Pairs with a fake recorder that serves the files in Documents/DemoRecorder (*.opus40 or *.amr).
    func pairDemo(family: RecorderFamily = .sz2) {
        paired = Paired(id: UUID(), name: family == .esp32 ? "FOCASE demo" : "S100525 demo", family: family,
                        bytesPerSec: RecorderNames.bytesPerSec(name: nil, family: family), demo: true)
        savePaired()
        ledger = RecorderLedger()
        connectDemo()
    }

    /// Demo recorder only: starts or stops a pretend recording. Like the real S100525, the demo recorder drops
    /// the connection while it records and comes back when it stops.
    func toggleDemoRecording() {
        guard let fake, let paired else { return }
        if fake.isRecording {
            fake.stopRecording()
            log("demo: recording stopped, the recorder is back")
            attach(transport: fake, family: paired.family, bps: paired.bytesPerSec)
        } else {
            let source = fake.files.first(where: { !$0.audio.isEmpty })?.audio ?? Data()
            fake.startRecording(source: source)
            log("demo: recording started, the recorder drops Bluetooth")
            lost(CBError(.peripheralDisconnected))
        }
    }

    var demoRecording: Bool { fake?.isRecording ?? false }

    private func connectDemo() {
        guard let paired else { return }
        let docs = FileManager.default.urls(for: .documentDirectory, in: .userDomainMask)[0].appendingPathComponent("DemoRecorder")
        let ext = paired.family == .esp32 ? "amr" : "opus40"
        let urls = ((try? FileManager.default.contentsOfDirectory(at: docs, includingPropertiesForKeys: nil)) ?? [])
            .filter { $0.pathExtension == ext }.sorted { $0.lastPathComponent < $1.lastPathComponent }
        let recordings = urls.enumerated().compactMap { i, u -> (Date, Data)? in
            guard let d = try? Data(contentsOf: u) else { return nil }
            return (Date().addingTimeInterval(-Double(urls.count - i) * 3_600), d)
        }
        let f = FakeRecorder.make(family: paired.family, recordings: recordings)
        f.pace = 0.002
        f.chunk = 240
        f.stallAfter = 20_000
        fake = f
        log("demo recorder with \(recordings.count) file(s) from Documents/DemoRecorder")
        attach(transport: f, family: paired.family, bps: paired.bytesPerSec)
    }
    #endif

    // MARK: - Log

    static var logURL: URL { RecorderLedger.directory.appendingPathComponent("bluetooth-log.txt") }

    func log(_ line: String) {
        let stamp = RecorderDates.format(.now, "HH:mm:ss.SSS")
        let s = "\(stamp) \(line)"
        logLines.append(s)
        if logLines.count > 1_500 { logLines.removeFirst(500) }
        if let h = try? FileHandle(forWritingTo: Self.logURL) {
            _ = try? h.seekToEnd()
            try? h.write(contentsOf: Data((s + "\n").utf8))
            try? h.close()
        } else {
            try? Data((s + "\n").utf8).write(to: Self.logURL)
        }
    }

    private func trimLogFile() {
        guard let data = try? Data(contentsOf: Self.logURL), data.count > 2_000_000 else { return }
        try? data.suffix(1_000_000).write(to: Self.logURL)
    }

    func clearLog() {
        logLines = []
        try? FileManager.default.removeItem(at: Self.logURL)
    }
}

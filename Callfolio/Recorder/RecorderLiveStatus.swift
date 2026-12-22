import ActivityKit
import Combine
import UIKit
import UserNotifications

/// Shows the recorder's status on the Lock Screen and in the Dynamic Island (a Live Activity): connected,
/// recording with a running timer, saving the call, or not connected.
///
/// iOS lets an app start a Live Activity only while it is open, and update or end it from the background.
/// iOS also ends a Live Activity after 8 hours. So Callfolio starts one whenever it is opened with a recorder paired,
/// keeps it current from the background, and when iOS has ended it, says "recording" with a notification instead.
/// Updates come from Bluetooth events (the recorder drops the connection to record and comes back after),
/// which wake Callfolio in the background; no polling.
@MainActor
final class RecorderLiveStatus {
    static let shared = RecorderLiveStatus()
    typealias State = RecorderActivityAttributes.ContentState

    /// "Recording" with no word from the recorder for this long turns grey ("still recording, or switched off?"):
    /// the recorder may have been switched off rather than recording.
    static let recordingStaleAfter: TimeInterval = 4 * 3600

    private var activity: Activity<RecorderActivityAttributes>?
    private var sent: State?
    private var bag = Set<AnyCancellable>()
    private weak var recorder: RecorderSync?
    private weak var pipeline: Pipeline?
    private var wasRecording: String?
    private var updating = false
    private var again = false

    func attach(recorder: RecorderSync, pipeline: Pipeline) {
        self.recorder = recorder
        self.pipeline = pipeline
        // Pick up the Live Activity from an earlier run of Callfolio; end any extra.
        let running = Activity<RecorderActivityAttributes>.activities.filter { $0.activityState == .active }
        activity = running.first
        for a in running.dropFirst() {
            Task { await a.end(nil, dismissalPolicy: .immediate) }
        }
        recorder.objectWillChange.map { _ in () }
            .merge(with: pipeline.objectWillChange.map { _ in () })
            .debounce(for: .milliseconds(300), scheduler: DispatchQueue.main)
            .sink { [weak self] in self?.refresh() }
            .store(in: &bag)
        refresh()
    }

    /// Brings the Live Activity in line with the recorder. Starts one if Callfolio is open and none is showing.
    func refresh() {
        guard !updating else { again = true; return }
        updating = true
        Task {
            await apply()
            updating = false
            if again {
                again = false
                refresh()
            }
        }
    }

    private func apply() async {
        guard let recorder, let pipeline else { return }
        notifyIfNeeded(recorder)
        if let a = activity, a.activityState != .active {
            // Ended by iOS after 8 hours, or swiped away. Callfolio starts a new one when it is next opened.
            activity = nil
            sent = nil
        }
        guard Prefs.recorderLiveStatus, let name = recorder.paired?.name,
              let state = Self.state(recorder: recorder, pipeline: pipeline) else {
            await endActivity()
            return
        }
        if let a = activity, a.attributes.recorderName != name { await endActivity() }

        let stale = state.mode == .recording ? state.since.map { $0.addingTimeInterval(Self.recordingStaleAfter) } : nil
        let content = ActivityContent(state: state, staleDate: stale)
        if let a = activity {
            guard state != sent else { return }
            await a.update(content)
        } else {
            guard UIApplication.shared.applicationState == .active,
                  ActivityAuthorizationInfo().areActivitiesEnabled else { return }
            do {
                activity = try Activity.request(attributes: RecorderActivityAttributes(recorderName: name),
                                                content: content, pushType: nil)
                recorder.log("Lock Screen status started")
            } catch {
                recorder.log("Lock Screen status could not start: \(error.localizedDescription)")
                return
            }
        }
        sent = state
    }

    private func endActivity() async {
        guard let a = activity else { return }
        activity = nil
        sent = nil
        await a.end(nil, dismissalPolicy: .immediate)
    }

    /// What the Lock Screen should say now. Nil: show nothing (no recorder paired).
    static func state(recorder: RecorderSync, pipeline: Pipeline) -> State? {
        guard recorder.paired != nil else { return nil }
        let battery = recorder.info.battery
        if let r = recorder.recordingNow {
            return State(mode: .recording, since: r.startedAt, battery: battery,
                         detail: "Started \(RecorderDates.format(r.startedAt, "HH:mm"))")
        }
        if let p = recorder.progress {
            // Whole tens of percent, so the Lock Screen is not redrawn for every packet.
            let pct = p.fraction.map { " · \(Int($0 * 10) * 10)%" } ?? ""
            let what = p.count > 1 ? "Downloading \(p.index) of \(p.count)" : "Downloading from the recorder"
            return State(mode: .saving, battery: battery, detail: what + pct)
        }
        if pipeline.activeId != nil {
            return State(mode: .processing, battery: battery)
        }
        switch recorder.phase {
        case .connected, .syncing: return State(mode: .ready, battery: battery, detail: "Not recording")
        case .connecting: return State(mode: .away, detail: "Connecting…")
        case .searching: return State(mode: .away, battery: nil, detail: "Callfolio reconnects when it's on and nearby")
        case .bluetoothOff: return State(mode: .away, detail: "Bluetooth is off")
        case .unauthorized: return State(mode: .away, detail: "Callfolio is not allowed to use Bluetooth")
        case .notPaired: return nil
        }
    }

    /// With no Live Activity showing (iOS ended it, or it was swiped away), a quiet notification when a
    /// recording starts while Callfolio is in the background.
    private func notifyIfNeeded(_ recorder: RecorderSync) {
        let key = recorder.recordingNow?.key
        defer { wasRecording = key }
        guard let key, key != wasRecording, Prefs.recorderLiveStatus,
              UIApplication.shared.applicationState != .active else { return }
        if let a = activity, a.activityState == .active { return }
        let c = UNMutableNotificationContent()
        c.title = "The recorder is recording"
        c.body = "Callfolio saves the call when it stops. Open Callfolio to see the timer."
        c.interruptionLevel = .active
        UNUserNotificationCenter.current().add(UNNotificationRequest(identifier: "recorder-recording-\(key)",
                                                                     content: c, trigger: nil))
    }
}

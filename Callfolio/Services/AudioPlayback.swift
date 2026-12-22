import Foundation
import AVFoundation

/// Plays a call's audio inside the call screen.
@MainActor
final class Player: NSObject, ObservableObject, AVAudioPlayerDelegate {
    @Published var isPlaying = false
    @Published var current: Double = 0
    @Published var duration: Double = 0
    @Published var isAvailable = false
    private var player: AVAudioPlayer?
    private var timer: Timer?

    func load(_ url: URL?) {
        stop()
        guard let url, let p = try? AVAudioPlayer(contentsOf: url) else { isAvailable = false; return }
        p.delegate = self
        p.prepareToPlay()
        player = p
        duration = p.duration
        current = 0
        isAvailable = true
    }

    func toggle() {
        guard let p = player else { return }
        if p.isPlaying {
            p.pause()
            isPlaying = false
            timer?.invalidate()
        } else {
            try? AVAudioSession.sharedInstance().setCategory(.playback, mode: .spokenAudio)
            try? AVAudioSession.sharedInstance().setActive(true)
            p.play()
            isPlaying = true
            timer = Timer.scheduledTimer(withTimeInterval: 0.25, repeats: true) { [weak self] _ in
                Task { @MainActor in self?.current = self?.player?.currentTime ?? 0 }
            }
        }
    }

    func seek(to seconds: Double) {
        guard let p = player else { return }
        p.currentTime = max(0, min(seconds, p.duration))
        current = p.currentTime
    }

    func skip(_ delta: Double) { seek(to: current + delta) }

    func stop() {
        player?.stop()
        timer?.invalidate()
        isPlaying = false
    }

    nonisolated func audioPlayerDidFinishPlaying(_ player: AVAudioPlayer, successfully flag: Bool) {
        Task { @MainActor in
            self.isPlaying = false
            self.timer?.invalidate()
            self.current = 0
        }
    }
}

/// Records a meeting with the phone's microphone (keeps going with the screen locked).
@MainActor
final class Recorder: ObservableObject {
    @Published var isRecording = false
    @Published var elapsed: Double = 0
    @Published var level: Double = 0
    private var recorder: AVAudioRecorder?
    private var timer: Timer?
    private(set) var startedAt = Date()
    private var filename: String?
    private var interruptionObserver: NSObjectProtocol?

    func start() async throws {
        guard await AVAudioApplication.requestRecordPermission() else {
            throw APIError.failed("Callfolio needs microphone access. Turn it on in iOS Settings › Callfolio.")
        }
        let session = AVAudioSession.sharedInstance()
        try session.setCategory(.playAndRecord, mode: .default, options: [.defaultToSpeaker])
        try session.setActive(true)

        let name = "\(UUID().uuidString).m4a"
        let url = AudioStore.directory.appendingPathComponent(name)
        let r = try AVAudioRecorder(url: url, settings: [
            AVFormatIDKey: kAudioFormatMPEG4AAC,
            AVSampleRateKey: 44_100,
            AVNumberOfChannelsKey: 1,
            AVEncoderAudioQualityKey: AVAudioQuality.high.rawValue,
        ])
        r.isMeteringEnabled = true
        guard r.record() else { throw APIError.failed("Could not start recording.") }
        recorder = r
        filename = name
        startedAt = .now
        elapsed = 0
        isRecording = true
        timer = Timer.scheduledTimer(withTimeInterval: 0.1, repeats: true) { [weak self] _ in
            Task { @MainActor in self?.tick() }
        }
        // iOS pauses the recorder during a phone call; pick it up again when the call ends.
        interruptionObserver = NotificationCenter.default.addObserver(
            forName: AVAudioSession.interruptionNotification, object: session, queue: .main
        ) { [weak self] note in
            let raw = note.userInfo?[AVAudioSessionInterruptionTypeKey] as? UInt
            guard raw == AVAudioSession.InterruptionType.ended.rawValue else { return }
            Task { @MainActor in
                guard let self, self.isRecording, let r = self.recorder else { return }
                try? AVAudioSession.sharedInstance().setActive(true)
                r.record()
            }
        }
    }

    private func tick() {
        guard let r = recorder else { return }
        r.updateMeters()
        elapsed = r.currentTime
        let db = Double(r.averagePower(forChannel: 0))
        level = max(0, min(1, (db + 50) / 50))
    }

    /// Stops and returns the saved file name and its length.
    func stop() -> (filename: String, duration: Double, startedAt: Date)? {
        guard let r = recorder, let name = filename else { return nil }
        let length = r.currentTime
        r.stop()
        cleanup()
        try? AVAudioSession.sharedInstance().setActive(false, options: .notifyOthersOnDeactivation)
        return (name, length, startedAt)
    }

    func cancel() {
        recorder?.stop()
        recorder?.deleteRecording()
        cleanup()
    }

    private func cleanup() {
        if let interruptionObserver { NotificationCenter.default.removeObserver(interruptionObserver) }
        interruptionObserver = nil
        timer?.invalidate()
        recorder = nil
        isRecording = false
        level = 0
    }
}

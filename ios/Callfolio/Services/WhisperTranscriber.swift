import Foundation
import WhisperKit
import SpeakerKit

/// Speech to text on the phone: Whisper for the words, Pyannote for who said them. Free, needs no key,
/// and the audio never leaves the device.
actor WhisperTranscriber {
    static let shared = WhisperTranscriber()

    func transcribe(_ audio: URL, model: WhisperModel, language: String?, durationSec: Double,
                    onStatus: @MainActor @Sendable @escaping (String) -> Void) async throws -> Transcript {
        guard model.isDownloaded else {
            throw APIError.missingKey("Download the \(model.name) speech model in Settings first (\(model.megabytes) MB, once).")
        }
        await onStatus("Loading the speech model")
        let whisper = try await WhisperKit(WhisperKitConfig(modelFolder: model.folder.path, tokenizerFolder: WhisperModel.root,
                                                            verbose: false, logLevel: .error, load: true, download: false))
        let samples = try AudioProcessor.loadAudioAsFloatArray(fromPath: audio.path)

        let wanted = model.fixedLanguage ?? language
        let options = DecodingOptions(language: wanted, detectLanguage: wanted == nil, skipSpecialTokens: true,
                                      wordTimestamps: true, chunkingStrategy: .vad)
        await onStatus("Transcribing on this phone")
        let results: [TranscriptionResult]
        do {
            // Whisper reads 30-second windows; the window number gives a rough percentage.
            results = try await whisper.transcribe(audioArray: samples, decodeOptions: options) { p in
                let percent = min(99, Int(Double(p.windowId + 1) * 3000 / max(durationSec, 1)))
                Task { @MainActor in onStatus("Transcribing on this phone · \(percent)%") }
                return nil
            }
        } catch {
            await whisper.unloadModels()
            throw error
        }
        // Whisper is done: free its memory before the speaker model loads.
        await whisper.unloadModels()
        try Task.checkCancellation()

        await onStatus("Working out who is speaking")
        // Speaker labels are a bonus. Without them (no network for the small first download, say) the words still count.
        let speakers = try? await diarize(samples)
        return Self.transcript(from: results, speakers: speakers ?? [])
    }

    private func diarize(_ samples: [Float]) async throws -> [Turn] {
        let kit = try await SpeakerKit(PyannoteConfig(downloadBase: WhisperModel.root.path, verbose: false, logLevel: .error))
        let result = try await kit.diarize(audioArray: samples)
        await kit.unloadModels()
        return result.segments.compactMap { s in
            s.speaker.speakerId.map { Turn(speaker: $0, start: s.startTime, end: s.endTime) }
        }
    }

    /// One stretch of one person talking, in seconds.
    struct Turn { var speaker: Int; var start: Float; var end: Float }

    static func transcript(from results: [TranscriptionResult], speakers: [Turn]) -> Transcript {
        let pieces = results.flatMap(\.segments).sorted { $0.start < $1.start }.flatMap { s -> [(String, Float, Float)] in
            if let words = s.words, !words.isEmpty { return words.map { ($0.word, $0.start, $0.end) } }
            return [(s.text, s.start, s.end)]
        }
        var t = SonioxClient.segments(from: label(pieces, speakers: speakers))
        t.provider = "whisper"
        t.language = results.first?.language
        return t
    }

    /// Gives each word the speaker it overlaps most; a word in a gap keeps the speaker before it.
    /// Speakers are numbered in the order they first talk, from 1.
    static func label(_ pieces: [(String, Float, Float)], speakers: [Turn]) -> [SpeechToken] {
        var numbers: [Int: String] = [:]
        var last: Int?
        return pieces.map { text, start, end in
            var overlap: [Int: Float] = [:]
            for turn in speakers where turn.start < end && turn.end > start {
                overlap[turn.speaker, default: 0] += min(end, turn.end) - max(start, turn.start)
            }
            // Two people at once: stay with whoever was talking, unless the other clearly wins.
            let best = overlap.max { a, b in a.value == b.value ? b.key == last : a.value < b.value }?.key ?? last ?? speakers.first?.speaker
            last = best
            let name = best.map { id -> String in
                if numbers[id] == nil { numbers[id] = String(numbers.count + 1) }
                return numbers[id]!
            }
            return SpeechToken(text: text, start_ms: Int(start * 1000), end_ms: Int(end * 1000), speaker: name)
        }
    }
}

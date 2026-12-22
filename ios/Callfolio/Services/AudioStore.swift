import Foundation
import AVFoundation
import SwiftData

/// Keeps call audio inside the app (never next to the notes) and deletes it after N days.
enum AudioStore {
    static var directory: URL {
        // Library/Application Support is private to the app (not shown in the Files app).
        let dir = FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask)[0]
            .appendingPathComponent("Audio", isDirectory: true)
        try? FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        return dir
    }

    struct Imported {
        var filename: String
        var originalName: String
        var duration: Double
        var recordedAt: Date
    }

    /// Copies an audio file into the app. Works for files from Files, iCloud Drive and share sheets.
    static func importFile(at source: URL) async throws -> Imported {
        let scoped = source.startAccessingSecurityScopedResource()
        defer { if scoped { source.stopAccessingSecurityScopedResource() } }

        let ext = source.pathExtension.isEmpty ? "m4a" : source.pathExtension.lowercased()
        let filename = "\(UUID().uuidString).\(ext)"
        let dest = directory.appendingPathComponent(filename)

        var coordError: NSError?
        var copyError: Error?
        NSFileCoordinator().coordinate(readingItemAt: source, options: .withoutChanges, error: &coordError) { url in
            do { try FileManager.default.copyItem(at: url, to: dest) } catch { copyError = error }
        }
        if let e = coordError ?? copyError { throw e }

        let values = try? source.resourceValues(forKeys: [.creationDateKey, .contentModificationDateKey])
        let recordedAt = values?.creationDate ?? values?.contentModificationDate ?? .now

        let seconds = await duration(of: dest)
        guard seconds > 0.5 else {
            try? FileManager.default.removeItem(at: dest)
            throw APIError.failed("\(source.lastPathComponent) has no audio Callfolio can play.")
        }
        return Imported(filename: filename, originalName: source.lastPathComponent, duration: seconds, recordedAt: min(recordedAt, .now))
    }

    static func duration(of url: URL) async -> Double {
        let asset = AVURLAsset(url: url)
        guard let d = try? await asset.load(.duration) else { return 0 }
        let s = CMTimeGetSeconds(d)
        return s.isFinite ? s : 0
    }

    /// Re-encodes to small mono AAC (16 kHz, 32 kbps, about 14 MB per hour) for upload.
    /// No noise reduction: it hurts speech recognition.
    static func makeUploadCopy(of source: URL) async throws -> URL {
        let out = FileManager.default.temporaryDirectory.appendingPathComponent("upload-\(UUID().uuidString).m4a")
        let asset = AVURLAsset(url: source)
        guard let track = try await asset.loadTracks(withMediaType: .audio).first else {
            throw APIError.failed("The file has no audio track.")
        }
        let reader = try AVAssetReader(asset: asset)
        let output = AVAssetReaderTrackOutput(track: track, outputSettings: [
            AVFormatIDKey: kAudioFormatLinearPCM,
            AVSampleRateKey: 16_000,
            AVNumberOfChannelsKey: 1,
            AVLinearPCMBitDepthKey: 16,
            AVLinearPCMIsFloatKey: false,
            AVLinearPCMIsBigEndianKey: false,
            AVLinearPCMIsNonInterleaved: false,
        ])
        output.alwaysCopiesSampleData = false
        reader.add(output)

        let writer = try AVAssetWriter(outputURL: out, fileType: .m4a)
        let input = AVAssetWriterInput(mediaType: .audio, outputSettings: [
            AVFormatIDKey: kAudioFormatMPEG4AAC,
            AVSampleRateKey: 16_000,
            AVNumberOfChannelsKey: 1,
            AVEncoderBitRateKey: 32_000,
        ])
        input.expectsMediaDataInRealTime = false
        writer.add(input)

        guard reader.startReading(), writer.startWriting() else {
            throw APIError.failed("Could not prepare the audio: \(reader.error?.localizedDescription ?? writer.error?.localizedDescription ?? "unknown")")
        }
        writer.startSession(atSourceTime: .zero)

        let pump = Pump(reader: reader, output: output, input: input)
        await pump.run()
        await writer.finishWriting()

        guard writer.status == .completed, reader.status != .failed else {
            try? FileManager.default.removeItem(at: out)
            throw APIError.failed("Could not prepare the audio: \(writer.error?.localizedDescription ?? reader.error?.localizedDescription ?? "unknown")")
        }
        return out
    }

    /// Feeds reader samples into the writer on a background queue.
    private final class Pump: @unchecked Sendable {
        let reader: AVAssetReader, output: AVAssetReaderTrackOutput, input: AVAssetWriterInput
        init(reader: AVAssetReader, output: AVAssetReaderTrackOutput, input: AVAssetWriterInput) {
            self.reader = reader; self.output = output; self.input = input
        }
        func run() async {
            await withCheckedContinuation { (cont: CheckedContinuation<Void, Never>) in
                var finished = false
                input.requestMediaDataWhenReady(on: DispatchQueue(label: "callfolio.audio.pump")) { [self] in
                    while input.isReadyForMoreMediaData && !finished {
                        if reader.status == .reading, let buffer = output.copyNextSampleBuffer() {
                            input.append(buffer)
                        } else {
                            finished = true
                            input.markAsFinished()
                            cont.resume()
                        }
                    }
                }
            }
        }
    }

    /// Deletes local audio older than the retention setting. Notes and transcripts stay.
    @MainActor
    /// Audio that has no transcript yet stays: it is the only copy of what was said.
    static func deleteExpiredAudio(context: ModelContext) {
        let cutoff = Calendar.current.date(byAdding: .day, value: -Prefs.keepAudioDays, to: .now) ?? .distantPast
        guard let calls = try? context.fetch(FetchDescriptor<Call>()) else { return }
        for call in calls where call.audioFilename != nil && call.transcriptData != nil && call.importedAt < cutoff && !call.status.isWorking {
            deleteAudio(of: call)
        }
        try? context.save()
    }

    @MainActor
    static func deleteAudio(of call: Call) {
        if let url = call.audioURL { try? FileManager.default.removeItem(at: url) }
        call.audioFilename = nil
    }

    static func bytesUsed() -> Int64 {
        let files = (try? FileManager.default.contentsOfDirectory(at: directory, includingPropertiesForKeys: [.fileSizeKey])) ?? []
        return files.reduce(0) { $0 + Int64((try? $1.resourceValues(forKeys: [.fileSizeKey]).fileSize) ?? 0) }
    }
}

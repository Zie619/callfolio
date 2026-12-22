import Foundation

/// Soniox speech-to-text in the cloud (https://soniox.com/docs), with speaker labels. Needs a key.
struct SonioxClient {
    let apiKey: String
    private let base = URL(string: "https://api.soniox.com/v1")!
    static let model = "stt-async-v6"

    private func request(_ path: String, method: String = "GET") -> URLRequest {
        var r = URLRequest(url: base.appendingPathComponent(path))
        r.httpMethod = method
        r.setValue("Bearer \(apiKey)", forHTTPHeaderField: "Authorization")
        return r
    }

    /// Uploads an audio file and returns its file id.
    func upload(_ fileURL: URL) async throws -> String {
        var form = Multipart()
        form.file("file", filename: fileURL.lastPathComponent, mime: "audio/mp4", data: try Data(contentsOf: fileURL))
        var r = request("files", method: "POST")
        r.setValue(form.contentType, forHTTPHeaderField: "Content-Type")
        r.httpBody = form.finished()
        let data = try await HTTP.send(r, service: "Soniox")
        guard let id = HTTP.json(data)?["id"] as? String else { throw APIError.badResponse("Soniox") }
        return id
    }

    /// Starts a transcription job and returns its id.
    func createTranscription(fileId: String, terms: [String], language: String?) async throws -> String {
        var body: [String: Any] = [
            "model": Self.model,
            "file_id": fileId,
            "enable_speaker_diarization": true,
        ]
        // English words turn up in calls in every language.
        if let language { body["language_hints"] = language == "en" ? ["en"] : [language, "en"] }
        var context: [String: Any] = [
            "general": [["key": "domain", "value": "Phone calls, meetings and voice notes"]],
        ]
        if !terms.isEmpty { context["terms"] = terms }
        body["context"] = context
        var r = request("transcriptions", method: "POST")
        r.setValue("application/json", forHTTPHeaderField: "Content-Type")
        r.httpBody = try JSONSerialization.data(withJSONObject: body)
        let data = try await HTTP.send(r, service: "Soniox")
        guard let id = HTTP.json(data)?["id"] as? String else { throw APIError.badResponse("Soniox") }
        return id
    }

    /// Polls until the job completes. Throws if Soniox reports a failure.
    func waitUntilDone(id: String, onStatus: @MainActor (String) -> Void) async throws {
        var delay: UInt64 = 2_000_000_000
        while true {
            let data = try await HTTP.send(request("transcriptions/\(id)"), service: "Soniox")
            guard let obj = HTTP.json(data), let status = obj["status"] as? String else { throw APIError.badResponse("Soniox") }
            switch status {
            case "completed": return
            case "error", "failed":
                let msg = (obj["error_message"] as? String) ?? (obj["error_type"] as? String) ?? "unknown error"
                throw APIError.failed("Soniox could not transcribe this file: \(msg)")
            case "queued": await onStatus("Waiting in the Soniox queue")
            default: await onStatus("Transcribing at Soniox")
            }
            try await Task.sleep(nanoseconds: delay)
            delay = min(delay + 1_000_000_000, 6_000_000_000)
        }
    }

    func transcript(id: String) async throws -> Transcript {
        let data = try await HTTP.send(request("transcriptions/\(id)/transcript"), service: "Soniox")
        let decoded = try JSONDecoder().decode(SonioxTranscript.self, from: data)
        return Self.segments(from: decoded.tokens)
    }

    /// Deletes the job and the uploaded audio from Soniox. Errors are ignored.
    func cleanUp(jobId: String?, fileId: String?) async {
        if let jobId { _ = try? await HTTP.send(request("transcriptions/\(jobId)", method: "DELETE"), service: "Soniox") }
        if let fileId { _ = try? await HTTP.send(request("files/\(fileId)", method: "DELETE"), service: "Soniox") }
    }

    /// Groups word tokens into turns: a new segment when the speaker changes,
    /// or after a long pause / long run at the end of a sentence.
    static func segments(from tokens: [SpeechToken]) -> Transcript {
        var segments: [TranscriptSegment] = []
        var current: TranscriptSegment?
        let hasSpeakers = tokens.contains { $0.speaker != nil }

        func flush() {
            if var c = current {
                c.text = c.text.trimmingCharacters(in: .whitespacesAndNewlines)
                if !c.text.isEmpty { segments.append(c) }
            }
            current = nil
        }

        for t in tokens {
            if let c = current {
                let speakerChanged = hasSpeakers && t.speaker != c.speaker
                let endsSentence = c.text.last.map { ".?!".contains($0) } ?? false
                let longPause = t.start_ms - c.endMs > 1500
                let longRun = c.text.count > 450
                if speakerChanged || (endsSentence && (longPause || longRun)) { flush() }
            }
            if current == nil {
                current = TranscriptSegment(id: segments.count, speaker: t.speaker, startMs: t.start_ms, endMs: t.end_ms, text: "")
            }
            current!.text += t.text
            current!.endMs = max(current!.endMs, t.end_ms)
        }
        flush()
        return Transcript(provider: "soniox", segments: segments, hasSpeakers: hasSpeakers)
    }
}

struct SonioxTranscript: Decodable {
    var tokens: [SpeechToken]
}

/// One word (or part of one) as heard, with its time and speaker.
struct SpeechToken: Decodable {
    var text: String
    var start_ms: Int
    var end_ms: Int
    var speaker: String?

    init(text: String, start_ms: Int, end_ms: Int, speaker: String?) {
        self.text = text; self.start_ms = start_ms; self.end_ms = end_ms; self.speaker = speaker
    }

    enum CodingKeys: String, CodingKey { case text, start_ms, end_ms, speaker }

    init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        text = try c.decode(String.self, forKey: .text)
        start_ms = (try? c.decode(Int.self, forKey: .start_ms)) ?? 0
        end_ms = (try? c.decode(Int.self, forKey: .end_ms)) ?? start_ms
        if let s = try? c.decode(String.self, forKey: .speaker) { speaker = s }
        else if let n = try? c.decode(Int.self, forKey: .speaker) { speaker = String(n) }
        else { speaker = nil }
    }
}

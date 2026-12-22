import Foundation

/// The chat-completions format that OpenAI, Gemini, OpenRouter, Groq, Ollama and LM Studio all accept.
struct OpenAIStyleClient: LanguageModel {
    let service: String
    let address: URL
    let apiKey: String?
    let model: String

    func answer(system: String, user: String, effort: String, schema: [String: Any],
                onProgress: @MainActor @escaping (AnswerProgress) -> Void) async throws -> [String] {
        do {
            return try await send(system: system, user: user, onProgress: onProgress, format: [
                "type": "json_schema",
                "json_schema": ["name": "answer", "strict": true, "schema": schema] as [String: Any],
            ])
        } catch APIError.http(_, let status, _) where status == 400 || status == 422 {
            // Not every model takes a schema. Ask again with the schema in words.
            let text = String(data: try JSONSerialization.data(withJSONObject: schema, options: [.sortedKeys]), encoding: .utf8) ?? ""
            return try await send(system: system + "\n\nAnswer with one JSON object and nothing else. It must match this JSON Schema:\n\(text)",
                                  user: user, onProgress: onProgress, format: nil)
        }
    }

    private func send(system: String, user: String, onProgress: @MainActor @escaping (AnswerProgress) -> Void,
                      format: [String: Any]?) async throws -> [String] {
        var r = URLRequest(url: address.appendingPathComponent("chat/completions"))
        r.httpMethod = "POST"
        if let apiKey { r.setValue("Bearer \(apiKey)", forHTTPHeaderField: "Authorization") }
        r.setValue("application/json", forHTTPHeaderField: "Content-Type")
        r.setValue("text/event-stream", forHTTPHeaderField: "Accept")
        var body: [String: Any] = [
            "model": model,
            "stream": true,
            "messages": [["role": "system", "content": system], ["role": "user", "content": user]],
        ]
        if let format { body["response_format"] = format }
        r.httpBody = try JSONSerialization.data(withJSONObject: body)

        await onProgress(.reading)
        let (bytes, resp) = try await HTTP.session.bytes(for: r)
        try await HTTP.check(resp, bytes, service: service)

        var text = "", finish: String?
        for try await line in bytes.lines {
            guard line.hasPrefix("data:") else { continue }
            let payload = line.dropFirst(5).trimmingCharacters(in: .whitespaces)
            if payload == "[DONE]" { break }
            guard let obj = HTTP.json(Data(payload.utf8)) else { continue }
            if let error = obj["error"] as? [String: Any] {
                throw APIError.http(service: service, status: 0, message: (error["message"] as? String) ?? "stream error")
            }
            guard let choice = (obj["choices"] as? [[String: Any]])?.first else { continue }
            if let t = (choice["delta"] as? [String: Any])?["content"] as? String, !t.isEmpty {
                text += t
                if text.count % 400 < t.count { await onProgress(.writing(characters: text.count)) }
            }
            if let f = choice["finish_reason"] as? String { finish = f }
        }
        if finish == "length" { throw APIError.truncated(service) }
        if finish == "content_filter" { throw APIError.refused(service, "") }
        return [Self.jsonObject(in: text), text].filter { !$0.isEmpty }
    }

    /// Smaller models wrap JSON in a code fence, a sentence or a <think> block: keep the outermost object.
    static func jsonObject(in text: String) -> String {
        var s = Substring(text)
        if let end = s.range(of: "</think>") { s = s[end.upperBound...] }
        guard let a = s.firstIndex(of: "{"), let b = s.lastIndex(of: "}"), a < b else { return "" }
        return String(s[a...b])
    }
}

import Foundation

/// Claude's Messages API over plain HTTPS (there is no official Swift SDK).
struct ClaudeClient: LanguageModel {
    let apiKey: String
    let model: String
    static let defaultModel = "claude-opus-5-5"
    static let apiVersion = "2026-10-21"

    func answer(system: String, user: String, effort: String, schema: [String: Any],
                onProgress: @MainActor @escaping (AnswerProgress) -> Void) async throws -> [String] {
        var r = URLRequest(url: URL(string: "https://api.anthropic.com/v1/messages")!)
        r.httpMethod = "POST"
        r.setValue(apiKey, forHTTPHeaderField: "x-api-key")
        r.setValue(Self.apiVersion, forHTTPHeaderField: "anthropic-version")
        r.setValue("application/json", forHTTPHeaderField: "content-type")
        r.setValue("text/event-stream", forHTTPHeaderField: "accept")

        var body: [String: Any] = [
            "model": model,
            "max_tokens": 64000,
            "stream": true,
            "system": [["type": "text", "text": system, "cache_control": ["type": "ephemeral"]]],
            "messages": [["role": "user", "content": user]],
            "output_config": [
                "effort": effort,
                "format": ["type": "json_schema", "schema": schema],
            ],
        ]
        // If a safety classifier declines, the API re-runs the request on Anthropic's recommended model.
        // Haiku has no such fallback.
        if !model.contains("haiku") {
            r.setValue("server-side-fallback-2026-07-01", forHTTPHeaderField: "anthropic-beta")
            body["fallbacks"] = "default"
        }
        r.httpBody = try JSONSerialization.data(withJSONObject: body)

        let (bytes, resp) = try await HTTP.session.bytes(for: r)
        try await HTTP.check(resp, bytes, service: "Claude")

        // Text per content block; a "fallback" block marks where another model took over.
        var blocks: [Int: String] = [:]
        var textOrder: [Int] = []
        var lastFallbackIndex = -1
        var stopReason: String?
        var stopDetail = ""
        var written = 0
        await onProgress(.reading)

        for try await line in bytes.lines {
            guard line.hasPrefix("data:") else { continue }
            let payload = line.dropFirst(5).trimmingCharacters(in: .whitespaces)
            guard let obj = HTTP.json(Data(payload.utf8)), let type = obj["type"] as? String else { continue }
            switch type {
            case "content_block_start":
                let index = obj["index"] as? Int ?? 0
                let blockType = (obj["content_block"] as? [String: Any])?["type"] as? String
                if blockType == "text" { blocks[index] = ""; textOrder.append(index) }
                if blockType == "fallback" { lastFallbackIndex = index }
                if blockType == "thinking" { await onProgress(.thinking) }
            case "content_block_delta":
                let index = obj["index"] as? Int ?? 0
                if let delta = obj["delta"] as? [String: Any], delta["type"] as? String == "text_delta",
                   let t = delta["text"] as? String {
                    blocks[index, default: ""] += t
                    written += t.count
                    if written % 400 < t.count { await onProgress(.writing(characters: written)) }
                }
            case "message_delta":
                if let d = obj["delta"] as? [String: Any] {
                    if let s = d["stop_reason"] as? String { stopReason = s }
                    if let details = d["stop_details"] as? [String: Any] {
                        stopDetail = (details["explanation"] as? String) ?? (details["category"] as? String) ?? ""
                    }
                }
            case "error":
                let msg = ((obj["error"] as? [String: Any])?["message"] as? String) ?? "stream error"
                throw APIError.http(service: "Claude", status: 0, message: msg)
            default:
                break
            }
        }

        if stopReason == "refusal" { throw APIError.refused("Claude", stopDetail) }
        if stopReason == "max_tokens" { throw APIError.truncated("Claude") }
        // The answer did not fit the schema; sending the request again can succeed.
        if stopReason == "schema_enforcement_failed" { throw APIError.badResponse("Claude") }

        // Normal case: one text block. After a mid-answer fallback, prefer what came after the switch.
        let afterFallback = textOrder.filter { $0 > lastFallbackIndex }.compactMap { blocks[$0] }.joined()
        let all = textOrder.compactMap { blocks[$0] }.joined()
        return [afterFallback, all, textOrder.last.flatMap { blocks[$0] } ?? ""].filter { !$0.isEmpty }
    }
}

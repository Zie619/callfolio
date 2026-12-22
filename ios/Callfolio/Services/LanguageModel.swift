import Foundation

/// Anything that can answer a prompt with JSON in a given shape. NoteWriter turns it into notes.
protocol LanguageModel: Sendable {
    /// One streamed request. Returns the answer's text, best candidate first.
    func answer(system: String, user: String, effort: String, schema: [String: Any],
                onProgress: @MainActor @escaping (AnswerProgress) -> Void) async throws -> [String]
}

enum AnswerProgress {
    case reading, thinking
    case writing(characters: Int)
}

/// Who writes the notes. Every provider uses the user's own key, except a model on their own computer.
enum Provider: String, CaseIterable, Identifiable {
    case claude, openai, gemini, openrouter, groq, local, custom
    var id: String { rawValue }

    /// The one chosen in Settings.
    static var current: Provider { Provider(rawValue: UserDefaults.standard.string(forKey: PrefKey.provider) ?? "") ?? .claude }

    var name: String {
        switch self {
        case .claude: return "Claude"
        case .openai: return "OpenAI"
        case .gemini: return "Gemini"
        case .openrouter: return "OpenRouter"
        case .groq: return "Groq"
        case .local: return "Local model"
        case .custom: return "Custom"
        }
    }

    var menuTitle: String {
        switch self {
        case .claude: return "Claude (Anthropic)"
        case .gemini: return "Gemini (Google)"
        case .openrouter: return "OpenRouter (many models)"
        case .local: return "On my computer (Ollama, LM Studio)"
        case .custom: return "Other (OpenAI-style API)"
        default: return name
        }
    }

    /// Where the key comes from. nil: this one has no key page.
    var keyPage: String? {
        switch self {
        case .claude: return "platform.claude.com"
        case .openai: return "platform.openai.com"
        case .gemini: return "aistudio.google.com"
        case .openrouter: return "openrouter.ai/keys"
        case .groq: return "console.groq.com"
        case .local, .custom: return nil
        }
    }

    var needsKey: Bool { self != .local && self != .custom }
    /// The user types the address: their own computer, or any other service.
    var hasOwnAddress: Bool { self == .local || self == .custom }
    var addressHint: String { self == .local ? "http://my-mac.local:11434/v1" : "https://api.example.com/v1" }

    var address: String {
        switch self {
        case .claude: return "https://api.anthropic.com/v1"
        case .openai: return "https://api.openai.com/v1"
        case .gemini: return "https://generativelanguage.googleapis.com/v1beta/openai"
        case .openrouter: return "https://openrouter.ai/api/v1"
        case .groq: return "https://api.groq.com/openai/v1"
        case .local, .custom:
            let v = UserDefaults.standard.string(forKey: addressPrefKey) ?? ""
            return v.trimmingCharacters(in: CharacterSet(charactersIn: "/ "))
        }
    }

    var addressPrefKey: String { "address.\(rawValue)" }
    var modelPrefKey: String { "model.\(rawValue)" }

    /// The model picked in Settings. Only Claude has a default; the others are picked from the provider's own list.
    var model: String {
        let v = (UserDefaults.standard.string(forKey: modelPrefKey) ?? "").trimmingCharacters(in: .whitespaces)
        return v.isEmpty && self == .claude ? ClaudeClient.defaultModel : v
    }

    var key: String? { Keychain.get(rawValue) }

    /// What is still missing before this provider can write a note, for the banner on the Calls screen.
    var missing: String? {
        if hasOwnAddress && address.isEmpty { return "the address of your model" }
        if needsKey && key == nil { return "your \(name) API key" }
        if model.isEmpty { return "a \(name) model" }
        if !maySend { return "your permission to send transcripts to \(company)" }
        return nil
    }

    func client() throws -> LanguageModel {
        if let missing { throw APIError.missingKey("Add \(missing) in Settings.") }
        if self == .claude { return ClaudeClient(apiKey: key ?? "", model: model) }
        return OpenAIStyleClient(service: name, address: try checkedAddress(), apiKey: key, model: model)
    }

    /// Calls are private: plain http is fine only for a machine on the user's own network.
    func checkedAddress() throws -> URL {
        guard let url = URL(string: address), let scheme = url.scheme?.lowercased(), let host = url.host else {
            throw APIError.failed("The model's address is not a valid URL.")
        }
        guard scheme == "https" || (scheme == "http" && Provider.isLocal(host: host)) else {
            throw APIError.failed("\(host) is not on your own network, so its address must start with https.")
        }
        return url
    }

    static func isLocal(host: String) -> Bool {
        let h = host.lowercased()
        if h == "localhost" || h == "::1" || h.hasSuffix(".local") { return true }
        let p = h.split(separator: ".", omittingEmptySubsequences: false).map { Int($0) ?? -1 }
        // A name with no dot ("my-mac") can only be on the local network.
        guard p.count == 4, p.allSatisfy({ (0...255).contains($0) }) else { return !h.contains(".") && !h.contains(":") }
        return p[0] == 10 || p[0] == 127 || (p[0] == 192 && p[1] == 168) || (p[0] == 172 && (16...31).contains(p[1]))
            || (p[0] == 169 && p[1] == 254) || (p[0] == 100 && (64...127).contains(p[1])) // Tailscale
    }

    /// The models this key can use, from the provider itself, so the app never ships a stale list.
    func availableModels() async throws -> [String] {
        var r: URLRequest
        if self == .claude {
            guard let key else { throw APIError.missingKey("Add your Claude API key first.") }
            r = URLRequest(url: URL(string: address + "/models?limit=100")!)
            r.setValue(key, forHTTPHeaderField: "x-api-key")
            r.setValue(ClaudeClient.apiVersion, forHTTPHeaderField: "anthropic-version")
        } else {
            if needsKey && key == nil { throw APIError.missingKey("Add your \(name) API key first.") }
            r = URLRequest(url: try checkedAddress().appendingPathComponent("models"))
            if let key { r.setValue("Bearer \(key)", forHTTPHeaderField: "Authorization") }
        }
        r.timeoutInterval = 20
        let data = try await HTTP.send(r, service: name)
        guard let list = HTTP.json(data)?["data"] as? [[String: Any]] else { throw APIError.badResponse(name) }
        let ids = list.compactMap { $0["id"] as? String }.map { $0.hasPrefix("models/") ? String($0.dropFirst(7)) : $0 }
        return self == .claude ? ids : ids.sorted()
    }
}

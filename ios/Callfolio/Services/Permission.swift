import Foundation

/// The user's OK to send a call to a service outside their own network. Asked once per service, off until they say
/// yes, and they can take it back in Settings. Nothing is sent without it: `NoteWriter.current()` and the upload to
/// Soniox check it.
enum Permission {
    static let soniox = "soniox"

    static func has(_ service: String) -> Bool { UserDefaults.standard.bool(forKey: key(service)) }
    static func set(_ allowed: Bool, for service: String) { UserDefaults.standard.set(allowed, forKey: key(service)) }
    static func key(_ service: String) -> String { "maySend.\(service)" }

    static let policy = URL(string: "https://github.com/Zie619/callfolio/blob/main/PRIVACY.md")!
    static let project = URL(string: "https://github.com/Zie619/callfolio")!
}

extension Provider {
    /// Who receives the transcript.
    var company: String {
        switch self {
        case .claude: return "Anthropic"
        case .gemini: return "Google"
        case .local, .custom: return URL(string: address)?.host ?? "this service"
        default: return name
        }
    }

    /// nil: it runs on the user's own network, so nothing goes to anyone else. A service at an address the user typed
    /// is asked about per host, so a new address needs a new OK.
    var permissionName: String? {
        guard hasOwnAddress else { return rawValue }
        guard let host = URL(string: address)?.host else { return "\(rawValue).none" }
        return Provider.isLocal(host: host) ? nil : "\(rawValue).\(host.lowercased())"
    }

    var maySend: Bool { permissionName.map(Permission.has) ?? true }

    static let sentToWriter = "To write a note, Callfolio sends the call's transcript, date, length and file name, your recipes, your name, and your names and jargon. The audio is not sent."
}

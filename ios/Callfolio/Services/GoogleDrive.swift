import AuthenticationServices
import CryptoKit
import UIKit

/// Saves notes to the user's Google Drive, as Google Docs or Markdown files. (iOS does not let apps pick a
/// Google Drive folder in the folder picker, so this talks to Drive directly.)
/// The only permission asked for is `drive.file`: the app can see the files it made itself and nothing else.
@MainActor
final class GoogleDrive: NSObject, ObservableObject {
    static let shared = GoogleDrive()
    static let scope = "https://www.googleapis.com/auth/drive.file"
    private static let account = "google-drive"
    private static let folderMime = "application/vnd.google-apps.folder"
    private static let docMime = "application/vnd.google-apps.document"
    private static let api = "https://www.googleapis.com/drive/v3/files"
    private static let upload = "https://www.googleapis.com/upload/drive/v3/files"

    @Published private(set) var isConnected = Keychain.has(account)
    private var access: (token: String, until: Date)?
    private var session: ASWebAuthenticationSession?

    /// From Config/Local.xcconfig. A build without one has no Google Drive option.
    static var clientId: String? {
        let v = Bundle.main.object(forInfoDictionaryKey: "GoogleClientID") as? String ?? ""
        return v.hasSuffix(".apps.googleusercontent.com") ? v : nil
    }

    // MARK: Signing in

    func connect() async throws {
        guard let clientId = Self.clientId else { throw APIError.missingKey("This build of Callfolio has no Google client ID.") }
        let verifier = Self.random(), state = Self.random()
        let scheme = Self.redirectScheme(clientId)
        let url = Self.signInURL(clientId: clientId, verifier: verifier, state: state)
        let callback: URL = try await withCheckedThrowingContinuation { c in
            let s = ASWebAuthenticationSession(url: url, callback: .customScheme(scheme)) { url, error in
                if let url { c.resume(returning: url) } else { c.resume(throwing: error ?? APIError.badResponse("Google")) }
            }
            s.presentationContextProvider = self
            session = s
            if !s.start() { c.resume(throwing: APIError.failed("The Google sign-in page could not open.")) }
        }
        session = nil
        let code = try Self.code(from: callback, state: state)
        let reply = try await token(["client_id": clientId, "code": code, "code_verifier": verifier,
                                     "grant_type": "authorization_code", "redirect_uri": scheme + ":/oauth2redirect"])
        // Google lets people untick a permission on the consent page.
        guard let refresh = reply["refresh_token"] as? String, (reply["scope"] as? String)?.contains(Self.scope) == true else {
            throw APIError.failed("Google Drive access was not allowed. Connect again and tick the Drive permission.")
        }
        guard Keychain.set(refresh, for: Self.account) else { throw APIError.failed("iOS did not store the Google sign-in. Try again.") }
        isConnected = true
    }

    func disconnect() async {
        if let refresh = Keychain.get(Self.account) {
            var r = URLRequest(url: URL(string: "https://oauth2.googleapis.com/revoke")!)
            r.httpMethod = "POST"
            r.setValue("application/x-www-form-urlencoded", forHTTPHeaderField: "Content-Type")
            r.httpBody = Self.form(["token": refresh])
            _ = try? await HTTP.send(r, service: "Google")
        }
        signedOut()
    }

    private func signedOut() {
        Keychain.set(nil, for: Self.account)
        UserDefaults.standard.removeObject(forKey: PrefKey.driveFolderId)
        access = nil
        isConnected = false
    }

    static func redirectScheme(_ clientId: String) -> String { clientId.split(separator: ".").reversed().joined(separator: ".") }

    static func signInURL(clientId: String, verifier: String, state: String) -> URL {
        var c = URLComponents(string: "https://accounts.google.com/o/oauth2/v2/auth")!
        let challenge = Data(SHA256.hash(data: Data(verifier.utf8))).base64URL
        c.queryItems = ["client_id": clientId, "redirect_uri": redirectScheme(clientId) + ":/oauth2redirect", "response_type": "code",
                        "scope": scope, "code_challenge": challenge, "code_challenge_method": "S256", "state": state]
            .sorted { $0.key < $1.key }.map { URLQueryItem(name: $0.key, value: $0.value) }
        return c.url!
    }

    static func code(from callback: URL, state: String) throws -> String {
        let items = URLComponents(url: callback, resolvingAgainstBaseURL: false)?.queryItems ?? []
        func value(_ n: String) -> String? { items.first { $0.name == n }?.value }
        guard value("state") == state, let code = value("code") else {
            throw APIError.failed("Google did not finish the sign-in. \(value("error") ?? "")")
        }
        return code
    }

    private static func random() -> String {
        var bytes = [UInt8](repeating: 0, count: 32)
        _ = SecRandomCopyBytes(kSecRandomDefault, bytes.count, &bytes)
        return Data(bytes).base64URL
    }

    private static func form(_ fields: [String: String]) -> Data {
        let ok = CharacterSet.alphanumerics.union(CharacterSet(charactersIn: "-._~"))
        return Data(fields.map { "\($0.key)=\($0.value.addingPercentEncoding(withAllowedCharacters: ok) ?? "")" }.joined(separator: "&").utf8)
    }

    private func token(_ fields: [String: String]) async throws -> [String: Any] {
        var r = URLRequest(url: URL(string: "https://oauth2.googleapis.com/token")!)
        r.httpMethod = "POST"
        r.setValue("application/x-www-form-urlencoded", forHTTPHeaderField: "Content-Type")
        r.httpBody = Self.form(fields)
        guard let reply = HTTP.json(try await HTTP.send(r, service: "Google")), let t = reply["access_token"] as? String else {
            throw APIError.badResponse("Google")
        }
        access = (t, Date().addingTimeInterval((reply["expires_in"] as? Double ?? 3600) - 60))
        return reply
    }

    private func accessToken() async throws -> String {
        if let access, access.until > .now { return access.token }
        guard let clientId = Self.clientId, let refresh = Keychain.get(Self.account) else {
            throw APIError.missingKey("Connect Google Drive in Settings first.")
        }
        do {
            _ = try await token(["client_id": clientId, "grant_type": "refresh_token", "refresh_token": refresh])
        } catch APIError.http(_, let status, _) where status == 400 || status == 401 {
            signedOut()
            throw APIError.failed("Google signed you out. Connect Google Drive again in Settings, then tap Retry.")
        }
        guard let access else { throw APIError.badResponse("Google") }
        return access.token
    }

    // MARK: Saving

    struct Saved { var id: String; var link: String? }

    /// Creates the note, or replaces the one written for this call before (`previousId`).
    func save(markdown: String, name: String, folder: String, asDoc: Bool, previousId: String?) async throws -> Saved {
        try await save(markdown: markdown, name: name, folder: folder, asDoc: asDoc, previousId: previousId, token: accessToken())
    }

    func save(markdown: String, name: String, folder: String, asDoc: Bool, previousId: String?, token: String) async throws -> Saved {
        let title = asDoc ? name : name + ".md"
        if let previousId {
            do {
                let old = try await send("PATCH", "\(Self.upload)/\(previousId)?uploadType=multipart&fields=id,webViewLink,trashed", token,
                                         metadata: ["name": title], markdown: markdown)
                if old["trashed"] as? Bool != true { return try saved(old) }
            } catch APIError.http(_, 404, _) {} // deleted in Drive: write it again
        }
        var parent = try await topFolder(token)
        for part in folder.split(separator: "/") { parent = try await self.folder(String(part), in: parent, token) }
        var metadata: [String: Any] = ["name": title, "parents": [parent]]
        if asDoc { metadata["mimeType"] = Self.docMime }
        return try saved(await send("POST", "\(Self.upload)?uploadType=multipart&fields=id,webViewLink", token, metadata: metadata, markdown: markdown))
    }

    private func saved(_ reply: [String: Any]) throws -> Saved {
        guard let id = reply["id"] as? String else { throw APIError.badResponse("Google Drive") }
        return Saved(id: id, link: reply["webViewLink"] as? String)
    }

    /// The "Callfolio" folder. Remembered by id, so it can be moved or renamed in Drive.
    private func topFolder(_ token: String) async throws -> String {
        let d = UserDefaults.standard
        if let id = d.string(forKey: PrefKey.driveFolderId) {
            do {
                if try await send("GET", "\(Self.api)/\(id)?fields=trashed", token)["trashed"] as? Bool != true { return id }
            } catch APIError.http(_, 404, _) {}
        }
        let id = try await folder("Callfolio", in: nil, token)
        d.set(id, forKey: PrefKey.driveFolderId)
        return id
    }

    private func folder(_ name: String, in parent: String?, _ token: String) async throws -> String {
        let quoted = name.replacingOccurrences(of: "\\", with: "\\\\").replacingOccurrences(of: "'", with: "\\'")
        var q = "name = '\(quoted)' and mimeType = '\(Self.folderMime)' and trashed = false"
        if let parent { q += " and '\(parent)' in parents" }
        var c = URLComponents(string: Self.api)!
        c.queryItems = [URLQueryItem(name: "q", value: q), URLQueryItem(name: "fields", value: "files(id)")]
        if let id = (try await send("GET", c.url!.absoluteString, token)["files"] as? [[String: Any]])?.first?["id"] as? String { return id }
        var metadata: [String: Any] = ["name": name, "mimeType": Self.folderMime]
        if let parent { metadata["parents"] = [parent] }
        return try saved(await send("POST", "\(Self.api)?fields=id", token, metadata: metadata)).id
    }

    private func send(_ method: String, _ url: String, _ token: String, metadata: [String: Any]? = nil, markdown: String? = nil) async throws -> [String: Any] {
        var r = URLRequest(url: URL(string: url)!)
        r.httpMethod = method
        r.setValue("Bearer \(token)", forHTTPHeaderField: "Authorization")
        if let metadata {
            let json = try JSONSerialization.data(withJSONObject: metadata)
            if let markdown {
                let b = "callfolio-\(UUID().uuidString)"
                r.setValue("multipart/related; boundary=\(b)", forHTTPHeaderField: "Content-Type")
                r.httpBody = Data("--\(b)\r\nContent-Type: application/json; charset=UTF-8\r\n\r\n".utf8) + json
                    + Data("\r\n--\(b)\r\nContent-Type: text/markdown; charset=UTF-8\r\n\r\n\(markdown)\r\n--\(b)--\r\n".utf8)
            } else {
                r.setValue("application/json; charset=UTF-8", forHTTPHeaderField: "Content-Type")
                r.httpBody = json
            }
        }
        do {
            return HTTP.json(try await HTTP.send(r, service: "Google Drive")) ?? [:]
        } catch APIError.http(_, let status, let message) where status == 401 || status == 403 {
            access = nil
            throw APIError.failed("Google Drive refused to save the note. \(message)")
        }
    }
}

extension GoogleDrive: ASWebAuthenticationPresentationContextProviding {
    func presentationAnchor(for session: ASWebAuthenticationSession) -> ASPresentationAnchor {
        let scenes = UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }
        return scenes.flatMap(\.windows).first(where: \.isKeyWindow) ?? ASPresentationAnchor()
    }
}

private extension Data {
    var base64URL: String {
        base64EncodedString().replacingOccurrences(of: "+", with: "-").replacingOccurrences(of: "/", with: "_").replacingOccurrences(of: "=", with: "")
    }
}

import Foundation

enum APIError: LocalizedError {
    case missingKey(String)
    case http(service: String, status: Int, message: String)
    case badResponse(String)
    case refused(String, String)
    case truncated(String)
    case failed(String)

    var errorDescription: String? {
        switch self {
        case .missingKey(let what): return what
        case .http(let service, let status, let message):
            switch status {
            case 401, 403: return "\(service) rejected the API key (\(status)). Check it in Settings."
            case 429: return "\(service) is rate-limiting or out of credit (429). \(message)"
            case 0: return "\(service): \(message)"
            default: return "\(service) error \(status): \(message)"
            }
        case .badResponse(let service): return "\(service) sent a response Callfolio could not read."
        case .refused(let service, let detail): return "\(service) declined to work on this call. \(detail)"
        case .truncated(let service): return "\(service)'s answer was cut off (too long). Tap Retry, or pick a model with a larger output."
        case .failed(let msg): return msg
        }
    }
}

enum HTTP {
    /// Replaced only by tests, which answer in the services' place.
    nonisolated(unsafe) static var session: URLSession = {
        let c = URLSessionConfiguration.default
        c.timeoutIntervalForRequest = 600
        c.timeoutIntervalForResource = 3600
        c.waitsForConnectivity = true
        return URLSession(configuration: c)
    }()

    static func send(_ req: URLRequest, service: String) async throws -> Data {
        let (data, resp) = try await session.data(for: req)
        guard let http = resp as? HTTPURLResponse else { throw APIError.badResponse(service) }
        guard (200..<300).contains(http.statusCode) else {
            throw APIError.http(service: service, status: http.statusCode, message: message(from: data))
        }
        return data
    }

    /// For streamed answers: throws with the service's own message when the status is an error.
    static func check(_ resp: URLResponse, _ bytes: URLSession.AsyncBytes, service: String) async throws {
        guard let http = resp as? HTTPURLResponse else { throw APIError.badResponse(service) }
        guard !(200..<300).contains(http.statusCode) else { return }
        var data = Data()
        for try await b in bytes { data.append(b) }
        throw APIError.http(service: service, status: http.statusCode, message: message(from: data))
    }

    static func json(_ data: Data) -> [String: Any]? {
        (try? JSONSerialization.jsonObject(with: data)) as? [String: Any]
    }

    /// Pulls a readable error message out of the common API error shapes.
    static func message(from data: Data) -> String {
        if let obj = json(data) {
            if let err = obj["error"] as? [String: Any], let m = err["message"] as? String { return m }
            if let m = obj["error_message"] as? String { return m }
            if let m = obj["message"] as? String { return m }
            if let m = obj["error"] as? String { return m }
        }
        let s = String(data: data.prefix(300), encoding: .utf8) ?? ""
        return s.isEmpty ? "no details" : s
    }
}

struct Multipart {
    let boundary = "callfolio-\(UUID().uuidString)"
    private(set) var body = Data()

    var contentType: String { "multipart/form-data; boundary=\(boundary)" }

    mutating func field(_ name: String, _ value: String) {
        body.append("--\(boundary)\r\nContent-Disposition: form-data; name=\"\(name)\"\r\n\r\n\(value)\r\n")
    }

    mutating func file(_ name: String, filename: String, mime: String, data: Data) {
        body.append("--\(boundary)\r\nContent-Disposition: form-data; name=\"\(name)\"; filename=\"\(filename)\"\r\nContent-Type: \(mime)\r\n\r\n")
        body.append(data)
        body.append("\r\n")
    }

    func finished() -> Data {
        var d = body
        d.append("--\(boundary)--\r\n")
        return d
    }
}

private extension Data {
    mutating func append(_ s: String) { append(Data(s.utf8)) }
}

import XCTest
@testable import Callfolio

/// What Callfolio sends to each kind of service, and how it reads the answers. A stub answers in their place.
@MainActor
final class ProviderWireTests: XCTestCase {
    private var realSession: URLSession!
    private let schema: [String: Any] = ["type": "object", "properties": ["a": ["type": "integer"]], "required": ["a"], "additionalProperties": false]

    override func setUp() async throws {
        realSession = HTTP.session
        let c = URLSessionConfiguration.ephemeral
        c.protocolClasses = [Stub.self]
        HTTP.session = URLSession(configuration: c)
        Stub.answers = []
        Stub.seen = []
    }
    override func tearDown() async throws { HTTP.session = realSession }

    // MARK: Claude

    private func claude(_ model: String = ClaudeClient.defaultModel) async throws -> [String] {
        try await ClaudeClient(apiKey: "test-key", model: model).answer(system: "S", user: "U", effort: "high", schema: schema) { _ in }
    }
    private func claudeStream(_ stop: String) -> String {
        """
        data: {"type":"content_block_start","index":0,"content_block":{"type":"thinking","thinking":""}}
        data: {"type":"content_block_start","index":1,"content_block":{"type":"text","text":""}}
        data: {"type":"content_block_delta","index":1,"delta":{"type":"text_delta","text":"{\\"a\\""}}
        data: {"type":"content_block_delta","index":1,"delta":{"type":"text_delta","text":":1}"}}
        data: {"type":"message_delta","delta":{"stop_reason":"\(stop)"}}

        """
    }

    func testClaudeRequestAndAnswer() async throws {
        Stub.answers = [(200, claudeStream("end_turn"))]
        let texts = try await claude()
        XCTAssertEqual(texts.first, "{\"a\":1}")
        let r = try XCTUnwrap(Stub.seen.first)
        XCTAssertEqual(r.url, "https://api.anthropic.com/v1/messages")
        XCTAssertEqual(r.headers["x-api-key"], "test-key")
        XCTAssertEqual(r.headers["anthropic-version"], ClaudeClient.apiVersion)
        XCTAssertEqual(r.body["fallbacks"] as? String, "default")
        let output = try XCTUnwrap(r.body["output_config"] as? [String: Any])
        XCTAssertEqual(output["effort"] as? String, "high")
        XCTAssertNotNil((output["format"] as? [String: Any])?["schema"])
    }

    func testHaikuIsAskedWithoutFallback() async throws {
        Stub.answers = [(200, claudeStream("end_turn"))]
        _ = try await claude("claude-haiku-5-5")
        XCTAssertNil(Stub.seen[0].body["fallbacks"])
        XCTAssertNil(Stub.seen[0].headers["anthropic-beta"])
    }

    func testClaudeStopReasonsAreErrors() async {
        for stop in ["refusal", "max_tokens", "schema_enforcement_failed"] {
            Stub.answers = [(200, claudeStream(stop))]
            do { _ = try await claude(); XCTFail("\(stop) was accepted") } catch {}
        }
    }

    func testBadKeySaysSo() async {
        Stub.answers = [(401, "{\"error\":{\"message\":\"invalid x-api-key\"}}")]
        do { _ = try await claude(); XCTFail("accepted") } catch { XCTAssertTrue(error.localizedDescription.contains("rejected the API key")) }
    }

    // MARK: Everyone else

    private func other() async throws -> [String] {
        try await OpenAIStyleClient(service: "Test", address: URL(string: "https://api.example.com/v1")!, apiKey: "test-key", model: "m")
            .answer(system: "S", user: "U", effort: "high", schema: schema) { _ in }
    }
    private func chatStream(_ finish: String) -> String {
        """
        data: {"choices":[{"delta":{"role":"assistant","content":""}}]}
        data: {"choices":[{"delta":{"content":"```json\\n{\\"a\\""}}]}
        data: {"choices":[{"delta":{"content":":1}\\n```"},"finish_reason":"\(finish)"}]}
        data: [DONE]

        """
    }

    func testChatCompletionsRequestAndAnswer() async throws {
        Stub.answers = [(200, chatStream("stop"))]
        let texts = try await other()
        XCTAssertEqual(texts.first, "{\"a\":1}")
        let r = Stub.seen[0]
        XCTAssertEqual(r.url, "https://api.example.com/v1/chat/completions")
        XCTAssertEqual(r.headers["Authorization"], "Bearer test-key")
        XCTAssertEqual((r.body["response_format"] as? [String: Any])?["type"] as? String, "json_schema")
    }

    func testModelWithoutSchemaSupportIsAskedInWords() async throws {
        Stub.answers = [(400, "{\"error\":{\"message\":\"response_format is not supported\"}}"), (200, chatStream("stop"))]
        let texts = try await other()
        XCTAssertEqual(texts.first, "{\"a\":1}")
        XCTAssertEqual(Stub.seen.count, 2)
        XCTAssertNil(Stub.seen[1].body["response_format"])
        let system = ((Stub.seen[1].body["messages"] as? [[String: Any]])?.first?["content"] as? String) ?? ""
        XCTAssertTrue(system.contains("JSON Schema"))
    }

    func testCutOffAnswerIsAnError() async {
        Stub.answers = [(200, chatStream("length"))]
        do { _ = try await other(); XCTFail("accepted") } catch { XCTAssertTrue(error.localizedDescription.contains("cut off")) }
    }

    // MARK: The stub

    struct Seen { var method: String; var url: String; var headers: [String: String]; var body: [String: Any]; var text: String }

    final class Stub: URLProtocol {
        nonisolated(unsafe) static var answers: [(Int, String)] = []
        nonisolated(unsafe) static var seen: [Seen] = []
        override class func canInit(with request: URLRequest) -> Bool { true }
        override class func canonicalRequest(for request: URLRequest) -> URLRequest { request }
        override func stopLoading() {}
        override func startLoading() {
            var data = request.httpBody ?? Data()
            if let s = request.httpBodyStream {
                s.open()
                var buffer = [UInt8](repeating: 0, count: 4096)
                while case let n = s.read(&buffer, maxLength: buffer.count), n > 0 { data.append(contentsOf: buffer[0..<n]) }
                s.close()
            }
            Self.seen.append(Seen(method: request.httpMethod ?? "", url: request.url?.absoluteString ?? "", headers: request.allHTTPHeaderFields ?? [:], body: HTTP.json(data) ?? [:],
                                  text: String(decoding: data, as: UTF8.self)))
            let (status, text) = Self.answers.isEmpty ? (500, "") : Self.answers.removeFirst()
            let resp = HTTPURLResponse(url: request.url!, statusCode: status, httpVersion: nil, headerFields: ["Content-Type": "text/event-stream"])!
            client?.urlProtocol(self, didReceive: resp, cacheStoragePolicy: .notAllowed)
            client?.urlProtocol(self, didLoad: Data(text.utf8))
            client?.urlProtocolDidFinishLoading(self)
        }
    }
}

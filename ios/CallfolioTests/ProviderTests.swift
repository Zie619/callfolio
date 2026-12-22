import XCTest
@testable import Callfolio

final class ProviderTests: XCTestCase {
    // MARK: Nothing secret ships in the app

    func testTheAppHasNoBuiltInKeys() throws {
        let bundle = Bundle.main // the tests run inside Callfolio.app
        XCTAssertEqual(bundle.bundleURL.lastPathComponent, "Callfolio.app")
        XCTAssertNil(bundle.url(forResource: "BundledKeys", withExtension: "plist"))
        let files = FileManager.default.enumerator(at: bundle.bundleURL, includingPropertiesForKeys: [.isRegularFileKey])
        for case let url as URL in try XCTUnwrap(files) where url.pathExtension != "xctest" && !url.path.contains(".xctest/") {
            guard let data = try? Data(contentsOf: url, options: .mappedIfSafe) else { continue }
            XCTAssertNil(data.range(of: Data("sk-ant-api".utf8)), "a key in \(url.lastPathComponent)")
        }
    }

    // MARK: Calls never travel over plain http, except at home

    func testPlainHttpOnlyOnTheLocalNetwork() {
        for host in ["localhost", "my-mac.local", "my-mac", "192.168.1.20", "10.0.0.5", "172.20.1.1", "100.101.102.103", "127.0.0.1"] {
            XCTAssertTrue(Provider.isLocal(host: host), host)
        }
        for host in ["example.com", "8.8.8.8", "172.32.0.1", "192.169.1.1", "100.128.0.1", "local.example.com", "192.168.1.1.example.com", "2001:db8::1"] {
            XCTAssertFalse(Provider.isLocal(host: host), host)
        }
    }

    func testCustomAddressMustBeHttpsOutsideTheNetwork() throws {
        let key = Provider.custom.addressPrefKey
        let before = UserDefaults.standard.string(forKey: key)
        defer { UserDefaults.standard.set(before, forKey: key) }
        UserDefaults.standard.set("http://api.example.com/v1", forKey: key)
        XCTAssertThrowsError(try Provider.custom.checkedAddress())
        UserDefaults.standard.set("https://api.example.com/v1/", forKey: key)
        XCTAssertEqual(try Provider.custom.checkedAddress().absoluteString, "https://api.example.com/v1")
        UserDefaults.standard.set("http://my-mac.local:11434/v1", forKey: key)
        XCTAssertNoThrow(try Provider.custom.checkedAddress())
    }

    // MARK: Answers of smaller models

    func testJsonIsFoundInsideAnswer() {
        XCTAssertEqual(OpenAIStyleClient.jsonObject(in: "{\"a\":1}"), "{\"a\":1}")
        XCTAssertEqual(OpenAIStyleClient.jsonObject(in: "Here it is:\n```json\n{\"a\":{\"b\":2}}\n```"), "{\"a\":{\"b\":2}}")
        XCTAssertEqual(OpenAIStyleClient.jsonObject(in: "<think>maybe {x}</think>{\"a\":1}"), "{\"a\":1}")
        XCTAssertEqual(OpenAIStyleClient.jsonObject(in: "sorry"), "")
    }

    // MARK: Whisper's words get speakers

    func testWordsGetTheSpeakerTheyOverlap() {
        let words: [(String, Float, Float)] = [(" Hi", 0, 0.4), (" Dana", 0.4, 0.9), (" Hello", 1.2, 1.6), (" there", 1.6, 1.9), (" ok", 3, 3.2)]
        let turns = [WhisperTranscriber.Turn(speaker: 7, start: 0, end: 1), .init(speaker: 2, start: 1.1, end: 2)]
        let labelled = WhisperTranscriber.label(words, speakers: turns)
        // Numbered by who talks first; the last word is in a gap and keeps the speaker before it.
        XCTAssertEqual(labelled.map(\.speaker), ["1", "1", "2", "2", "2"])
        let t = SonioxClient.segments(from: labelled)
        XCTAssertEqual(t.segments.map(\.text), ["Hi Dana", "Hello there ok"])
        XCTAssertTrue(t.hasSpeakers)
    }

    func testNoSpeakersIsFine() {
        let labelled = WhisperTranscriber.label([(" Hi", 0, 1)], speakers: [])
        XCTAssertNil(labelled[0].speaker)
        XCTAssertFalse(SonioxClient.segments(from: labelled).hasSpeakers)
    }

    // MARK: Which lines need translating

    private func transcript(_ lines: [String]) -> Transcript {
        var t = Transcript(provider: "test", segments: lines.enumerated().map { .init(id: $0, speaker: nil, startMs: 0, endMs: 1, text: $1) }, hasSpeakers: false)
        t.detectLanguage()
        return t
    }

    func testTranslationByLanguageNotOnlyByScript() {
        let he = transcript(["שלום, מה שלומך היום? רציתי לדבר איתך על הפגישה", "Send me the invoice"])
        XCTAssertEqual(he.spokenLanguage, "he")
        XCTAssertTrue(he.lineNeedsTranslation(he.segments[0].text))
        XCTAssertFalse(he.lineNeedsTranslation(he.segments[1].text))
        let es = transcript(["Hola, quería hablar contigo sobre la reunión de mañana por la tarde", "Claro, dime"])
        XCTAssertEqual(es.spokenLanguage, "es")
        XCTAssertTrue(es.lineNeedsTranslation(es.segments[1].text))
        let en = transcript(["Hello, I wanted to talk to you about the meeting tomorrow"])
        XCTAssertFalse(en.lineNeedsTranslation(en.segments[0].text))
    }

    // MARK: The note

    func testExtraPropertiesCannotCloseTheHeader() {
        let before = UserDefaults.standard.string(forKey: PrefKey.extraFrontmatter)
        defer { UserDefaults.standard.set(before, forKey: PrefKey.extraFrontmatter) }
        UserDefaults.standard.set("status: unread\n---\n\ntype: source", forKey: PrefKey.extraFrontmatter)
        XCTAssertEqual(Prefs.extraFrontmatter, ["status: unread", "type: source"])
    }

    /// Apple's guideline 5.1.2(i), and the promise in PRIVACY.md: no OK, nothing sent.
    func testNothingIsSentWithoutPermission() throws {
        let d = UserDefaults.standard
        let old = (d.string(forKey: PrefKey.provider), d.string(forKey: Provider.custom.addressPrefKey), d.string(forKey: Provider.custom.modelPrefKey))
        defer {
            d.set(old.0, forKey: PrefKey.provider)
            d.set(old.1, forKey: Provider.custom.addressPrefKey)
            d.set(old.2, forKey: Provider.custom.modelPrefKey)
            for host in ["api.example.com", "other.example.com"] { d.removeObject(forKey: Permission.key("custom.\(host)")) }
        }
        d.set("custom", forKey: PrefKey.provider)
        d.set("some-model", forKey: Provider.custom.modelPrefKey)
        d.set("https://api.example.com/v1", forKey: Provider.custom.addressPrefKey)
        XCTAssertFalse(Provider.custom.maySend)
        XCTAssertThrowsError(try NoteWriter.current()) { XCTAssertTrue($0.localizedDescription.contains("api.example.com"), $0.localizedDescription) }

        Permission.set(true, for: try XCTUnwrap(Provider.custom.permissionName))
        XCTAssertNoThrow(try NoteWriter.current())
        d.set("https://other.example.com/v1", forKey: Provider.custom.addressPrefKey)
        XCTAssertThrowsError(try NoteWriter.current(), "another address needs its own OK")

        d.set("http://192.168.1.20:11434/v1", forKey: Provider.custom.addressPrefKey)
        XCTAssertNil(Provider.custom.permissionName, "the user's own network needs no OK")
        XCTAssertNoThrow(try NoteWriter.current())
        for p in Provider.allCases where p.needsKey { XCTAssertNotNil(p.permissionName, p.name) }
    }
}

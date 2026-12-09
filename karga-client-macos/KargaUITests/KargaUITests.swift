import XCTest

/// The Karga Dev app at the window level (03-engineering-plan.md M1.1, M1.7). The live logic is proven in the
/// package (`AppModelTests`); these run the app with `KARGA_DEV_IDENTITY=memory`, an identity and a cache
/// that live for one launch, so nothing here touches the keychain or a server.
final class KargaUITests: XCTestCase {
    /// The chat fixture's device key seed (testdata/contracts, make_fixtures.py `seed()`), base64.
    private static let fixtureSeed = "IKUQU9FMebVrxUsqHS8zonluIWt5/rizd/iL+N8GH1c="

    @MainActor
    private func launch(_ environment: [String: String]) -> XCUIApplication {
        let app = XCUIApplication()
        app.launchEnvironment = environment
        app.launch()
        return app
    }

    @MainActor
    private func element(_ app: XCUIApplication, _ identifier: String) -> XCUIElement {
        app.descendants(matching: .any).matching(identifier: identifier).firstMatch
    }

    /// The live round trip (M1.8), driven step by step: only with `KARGA_LIVE_SCRIPT=<file>`, a JSON array of
    /// steps against the app as this Mac is really paired. Each step is one of: `send` (typed and sent),
    /// `wait_row` (+ `timeout`), `expect_absent`, `tap` (an identifier), `select_chat` (a sidebar title),
    /// `wait_turn_end` (the Stop button goes), `sleep`. The run launches the app cold: an "open B" in itself.
    @MainActor
    func testLiveScript() throws {
        guard let path = ProcessInfo.processInfo.environment["KARGA_LIVE_SCRIPT"] else {
            throw XCTSkip("KARGA_LIVE_SCRIPT is not set: the live round trip runs only on request")
        }
        let data = try Data(contentsOf: URL(fileURLWithPath: path))
        let steps = try XCTUnwrap(JSONSerialization.jsonObject(with: data) as? [[String: Any]], "the script is a JSON array of objects")
        let app = XCUIApplication()
        app.launch()
        XCTAssertTrue(app.windows.firstMatch.waitForExistence(timeout: 20), "no window after launch")
        for (index, step) in steps.enumerated() {
            let name = "step \(index): \(step)"
            if let text = step["send"] as? String {
                let composer = element(app, "karga.composer")
                XCTAssertTrue(composer.waitForExistence(timeout: 15), name)
                composer.click()
                // In short pieces, with a pause: one long synthesis once timed out while the view was catching up.
                var rest = Substring(text)
                while !rest.isEmpty {
                    let head = rest.prefix(48)
                    composer.typeText(String(head))
                    usleep(150_000)
                    rest = rest.dropFirst(head.count)
                }
                composer.typeText(XCUIKeyboardKey.return.rawValue)
            } else if let needle = step["wait_row"] as? String {
                let timeout = step["timeout"] as? Double ?? 60
                let appears = XCTNSPredicateExpectation(predicate: NSPredicate { _, _ in app.hasWords(needle) }, object: nil)
                XCTAssertEqual(XCTWaiter().wait(for: [appears], timeout: timeout), .completed, name)
            } else if let needle = step["expect_absent"] as? String {
                XCTAssertFalse(app.hasWords(needle), name)
            } else if let identifier = step["tap"] as? String {
                let target = element(app, identifier)
                XCTAssertTrue(target.waitForExistence(timeout: 10), name)
                target.click()
            } else if let identifier = step["wait"] as? String {
                let timeout = step["timeout"] as? Double ?? 60
                XCTAssertTrue(element(app, identifier).waitForExistence(timeout: timeout), name)
            } else if let typing = step["type"] as? [String: String], let identifier = typing["identifier"],
                      let text = typing["text"] {
                // a text field is addressed as one: a container's identifier can shadow it on macOS
                let typed = app.textFields.matching(identifier: identifier).firstMatch
                let field = typed.exists ? typed : element(app, identifier)
                XCTAssertTrue(field.waitForExistence(timeout: 15), name)
                field.click()
                usleep(300_000)
                field.typeText(text)
            } else if let title = step["select_chat"] as? String {
                let row = app.matching(wordsContain: title).firstMatch
                XCTAssertTrue(row.waitForExistence(timeout: 10), name)
                row.click()
            } else if step["wait_turn_end"] != nil {
                // the Stop button leaves when the turn ends; poll for its absence rather than watch one element go
                let ended = XCTNSPredicateExpectation(predicate: NSPredicate { _, _ in !app.hasIdentifier("karga.stop") }, object: nil)
                XCTAssertEqual(XCTWaiter().wait(for: [ended], timeout: 150), .completed, name)
            } else if let seconds = step["sleep"] as? Double {
                Thread.sleep(forTimeInterval: seconds)
            } else {
                XCTFail("unknown step: \(step)")
            }
        }
    }

    /// A SwiftUI text carries its words as the element's value, a button as its label: read both.
    @MainActor
    private static func words(of element: XCUIElement?) -> String {
        [(element?.value as? String), element?.label].compactMap { $0 }.joined(separator: " ")
    }

    @MainActor
    func testLaunchOpensOneWindow() {
        let app = XCUIApplication()
        app.launch()
        XCTAssertTrue(app.windows.firstMatch.waitForExistence(timeout: 15), "no window after launch")
    }

    @MainActor
    func testAnUnknownDeviceSeesThePairingPrompt() {
        let app = launch(["KARGA_DEV_IDENTITY": "memory"])
        XCTAssertTrue(app.windows.firstMatch.waitForExistence(timeout: 15), "no window after launch")
        XCTAssertTrue(element(app, "karga.pairing").waitForExistence(timeout: 10), "no pairing prompt")
        XCTAssertTrue(element(app, "karga.pairing.code").exists, "no code field")
        XCTAssertTrue(element(app, "karga.pairing.submit").exists, "no pair button")
        XCTAssertFalse(element(app, "karga.composer").exists, "nothing to compose before pairing")
    }

    @MainActor
    func testACodeThatIsNotACodeSaysSo() {
        let app = launch(["KARGA_DEV_IDENTITY": "memory"])
        let code = element(app, "karga.pairing.code")
        XCTAssertTrue(code.waitForExistence(timeout: 10), "no code field")
        code.click()
        code.typeText("not a code")
        element(app, "karga.pairing.submit").click()
        let failure = element(app, "karga.pairing.failure")
        XCTAssertTrue(failure.waitForExistence(timeout: 10), "no failure message")
        XCTAssertFalse(Self.words(of: failure).isEmpty, "the failure is words")
    }

    @MainActor
    func testAPairedDeviceShowsTheWindowAndSaysWhyItIsNotLive() {
        let app = launch(["KARGA_DEV_IDENTITY": "memory", "KARGA_DEV_SEED": Self.fixtureSeed, "KARGA_DEV_SERVER": "127.0.0.1:9"])
        let composer = element(app, "karga.composer")
        XCTAssertTrue(composer.waitForExistence(timeout: 15), "no composer")
        XCTAssertTrue(element(app, "karga.sidebar").exists, "no chat list")
        XCTAssertTrue(element(app, "karga.transcript").exists, "no transcript")
        XCTAssertTrue(element(app, "karga.server").exists, "the server is shown in the sidebar")
        XCTAssertFalse(element(app, "karga.send").isEnabled, "nothing to send before the chat is live")
        // nothing listens on the discard port: the status line says so in words, never colour alone
        let status = element(app, "karga.status")
        XCTAssertTrue(status.waitForExistence(timeout: 10), "no status line")
        expectation(for: NSPredicate { object, _ in Self.words(of: object as? XCUIElement).localizedCaseInsensitiveContains("Connecting") },
                    evaluatedWith: status)
        waitForExpectations(timeout: 30)
    }
}

private extension XCUIApplication {
    func hasIdentifier(_ identifier: String) -> Bool {
        descendants(matching: .any).matching(identifier: identifier).firstMatch.exists
    }

    /// Whether any element shows these words. A SwiftUI text carries them as its value; a string-format
    /// predicate on `value` does not see them on macOS, so they are read here.
    func hasWords(_ needle: String) -> Bool {
        matching(wordsContain: needle).firstMatch.exists
    }

    /// Evaluated on the snapshot, never by resolving each element: a SwiftUI row that is redrawn while it is
    /// resolved breaks the whole scan ("Failed to resolve remote element").
    func matching(wordsContain needle: String) -> XCUIElementQuery {
        let wanted = needle.lowercased()
        return descendants(matching: .any).matching(NSPredicate { object, _ in
            guard let snapshot = object as? XCUIElementSnapshot else { return false }
            let value = snapshot.value as? String ?? ""
            return value.lowercased().contains(wanted) || snapshot.label.lowercased().contains(wanted)
        })
    }
}

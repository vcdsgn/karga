import XCTest

/// The Karga Dev app at the window level (03-engineering-plan.md M1.1, M1.7). The live logic is proven in the
/// package (`AppModelTests`); these run the app with `KARGA_DEV_IDENTITY=memory`, an identity and a cache
/// that live for one launch, so nothing here touches the keychain or a server.
final class KargaUITests: XCTestCase {
    /// The chat fixture's device key seed (testdata/contracts, make_fixtures.py `seed()`), base64.
    private static let fixtureSeed = "IKUQU9FMebVrxUsqHS8zonluIWt5/rizd/iL+N8GH1c="

    private func launch(_ environment: [String: String]) -> XCUIApplication {
        let app = XCUIApplication()
        app.launchEnvironment = environment
        app.launch()
        return app
    }

    private func element(_ app: XCUIApplication, _ identifier: String) -> XCUIElement {
        app.descendants(matching: .any).matching(identifier: identifier).firstMatch
    }

    /// A SwiftUI text carries its words as the element's value, a button as its label: read both.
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

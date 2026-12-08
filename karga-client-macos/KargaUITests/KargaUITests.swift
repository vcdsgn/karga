import XCTest

/// M1.1: the Karga Dev app launches and opens one window. Later milestones drive the bare UI from here.
///
/// `swift test` in `KargaKit/` runs the package's unit and contract tests; this target is the device-level
/// check that the app itself comes up (03-engineering-plan.md M1.1).
final class KargaUITests: XCTestCase {
    @MainActor
    func testLaunchOpensOneWindow() {
        let app = XCUIApplication()
        app.launch()
        XCTAssertTrue(app.windows.firstMatch.waitForExistence(timeout: 15), "no window after launch")
    }
}

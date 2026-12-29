import KargaKit
import XCTest

/// The Karga Dev app at the window level. The live logic is proven in the
/// package (`AppModelTests`); these run the app with `KARGA_DEV_IDENTITY=memory`, an identity and a cache
/// that live for one launch, so nothing here touches the keychain or a server. `KargaKit` is linked for the
/// cache's own types: a test writes the snapshot the app then opens cold.
final class KargaUITests: XCTestCase {
    /// The chat fixture's device key seed (testdata/contracts, make_fixtures.py `seed()`), base64.
    private static let fixtureSeed = "IKUQU9FMebVrxUsqHS8zonluIWt5/rizd/iL+N8GH1c="

    /// No window of an earlier run or build is restored: a test starts from the window it asks for.
    private static let freshWindow = ["-ApplePersistenceIgnoreState", "YES"]

    @MainActor
    private func launch(_ environment: [String: String]) -> XCUIApplication {
        let app = XCUIApplication()
        app.launchArguments = Self.freshWindow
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
        let app = launch(["KARGA_DEV_IDENTITY": "memory"])
        XCTAssertTrue(app.windows.firstMatch.waitForExistence(timeout: 15), "no window after launch")
    }

    @MainActor
    func testAnUnknownDeviceSeesThePairingPrompt() {
        let app = launch(["KARGA_DEV_IDENTITY": "memory"])
        XCTAssertTrue(app.windows.firstMatch.waitForExistence(timeout: 15), "no window after launch")
        XCTAssertTrue(element(app, "karga.pairing").waitForExistence(timeout: 10), "no welcome")
        element(app, "karga.pairing.start").click()
        XCTAssertTrue(element(app, "karga.pairing.code").waitForExistence(timeout: 5), "no code field")
        XCTAssertTrue(element(app, "karga.pairing.submit").exists, "no pair button")
        XCTAssertFalse(element(app, "karga.composer").exists, "nothing to compose before pairing")
    }

    @MainActor
    func testNewChatByKeyboardOpensAnEmptyChat() {
        let app = launch(["KARGA_DEV_IDENTITY": "memory", "KARGA_DEV_SEED": Self.fixtureSeed, "KARGA_DEV_SERVER": "127.0.0.1:9"])
        let button = element(app, "karga.newchat")
        XCTAssertTrue(button.waitForExistence(timeout: 15), "no New chat button")
        XCTAssertFalse(element(app, "karga.home").exists)
        app.typeKey("n", modifierFlags: .command)
        XCTAssertTrue(element(app, "karga.home").waitForExistence(timeout: 5), "⌘N opens a new chat")
        XCTAssertTrue(button.isEnabled)
    }

    /// The window beside M40.01 and M45.04, and the sidebar's search. The pictures are kept with the test's result.
    @MainActor
    func testTheWindowAsDrawn() throws {
        let now = Date().timeIntervalSince1970
        let titles: [(String, Double)] = [("Nightly backup check", 0), ("First-run copy", 1), ("Keyboard shortcuts", 2),
                                          ("Image viewer review", 260_000), ("Accessibility pass", 270_000), ("Storage cleanup plan", 280_000)]
        let rows: [[String: Any]] = titles.enumerated().map { index, chat in
            ["id": index == 0 ? "fixture-session-0001" : "chat-\(index)", "title": chat.0, "source": "karga", "started_at": now - chat.1]
        }
        let chats = String(decoding: try JSONSerialization.data(withJSONObject: rows), as: UTF8.self)
        var transcript = Transcript()
        transcript.rows = [
            TranscriptRow(rowId: 1, role: "user", text: "Check why last night’s backup failed and how much space we can free."),
            TranscriptRow(rowId: 2, role: "assistant", text: "The backup stopped at 03:14 because /srv/backup ran out of space. restic left 18 GB of partial uploads behind."),
        ]
        let snapshot = SessionSnapshot(sessionId: "fixture-session-0001", title: "Nightly backup check", transcript: transcript, resumeHandle: "fixture-session-0001")
        for look in ["Dark", "Light"] {
            let app = launch(["KARGA_DEV_IDENTITY": "memory", "KARGA_DEV_SEED": Self.fixtureSeed, "KARGA_DEV_SERVER": "127.0.0.1:9", "KARGA_DEV_CHATS": chats,
                              "KARGA_DEV_SNAPSHOT": String(decoding: try SessionStoreJSON.encoder.encode(snapshot), as: UTF8.self), "KARGA_DEV_LOOK": look])
            XCTAssertTrue(element(app, "karga.transcript").waitForExistence(timeout: 15))
            XCTAssertGreaterThan(app.staticTexts.matching(NSPredicate(format: "value BEGINSWITH 'Check why last'")).firstMatch.frame.height, 30,
                                 "a long message stands on two lines, whole")
            XCTAssertTrue(app.hasWords("Previous 7 days"))
            keep(app, "chat-\(look)")
            app.typeKey("n", modifierFlags: .command)
            XCTAssertTrue(element(app, "karga.home").waitForExistence(timeout: 5), "an empty chat shows the home")
            keep(app, "home-\(look)")
            let search = app.textFields["karga.search"]
            search.click()
            search.typeText("access")
            XCTAssertTrue(app.hasWords("Accessibility pass"))
            XCTAssertFalse(app.hasWords("First-run copy"))
            app.terminate()
        }
    }

    private static let reply = """
    The backup stopped at 03:14 because `/srv/backup` ran out of space. **restic** left 18 GB behind, see [the log](https://example.com/log).

    ## What you can free
    - 18 GB of partial uploads
      - all from failed runs
    - 8 GB of old snapshots

    | Folder | Size | Note |
    | --- | --- | --- |
    | /srv/backup/tmp | 18 GB | Left by last week’s failed runs, safe to remove once no backup is running |
    | /srv/backup/old | 8 GB | Older than the policy |

    ```bash
    restic snapshots --latest 3
    df -h /srv/backup
    ```
    """

    /// A stored chat with everything a reply can hold, and the cards that wait (M10, M11, M12, M13, M28, M34).
    @MainActor
    func testAChatWithEverythingAsDrawn() throws {
        let rows: [JSONValue] = [
            ["role": "user", "row_id": 1, "text": "Check why last night’s backup failed."],
            ["role": "assistant", "row_id": 2, "text": "", "reasoning": "Look at the log first, then at the disk."],
            ["role": "tool", "name": "read_file", "tool_call_id": "c1", "args": ["path": "/var/log/restic/nightly.log"], "content": "no space left"],
            ["role": "tool", "name": "terminal", "tool_call_id": "c2", "args": ["command": "df -h /srv/backup"], "content": #"{"output":"100%","exit_code":1}"#],
            ["role": "assistant", "row_id": 5, "text": .string(Self.reply)],
            ["role": "user", "row_id": 6, "text": "[System note: Background process ended]\nexit 0"],
            ["role": "user", "row_id": 7, "text": "Clean it up."],
            ["role": "assistant", "row_id": 8, "text": "x", "display_kind": "failed_turn",
             "display_metadata": ["error": "Rate limited\nDetails: 429 Too Many Requests\nThen /retry."]],
        ]
        var transcript = Transcript()
        transcript.replaceConfirmed(with: try rows.map { try $0.decoding(as: TranscriptMessage.self) }, whole: true)
        let approval = OpenRequestEntry(id: "srq-1", method: "approval", params: ["request_id": "r1", "command": "rm -rf /srv/backup/tmp/*", "choices": ["once", "session", "always", "deny"],
                                                                                "description": "Frees about 18 GB of partial uploads."])
        let clarify = OpenRequestEntry(id: "srq-2", method: "clarify", params: ["questions": [
            ["qid": "a", "question": "Which backups should I keep?", "choices": ["The last 7 daily", "Only the newest"]],
                                                                                              ["qid": "b", "question": "Anything else?"]]])
        let sudo = OpenRequestEntry(id: "srq-3", method: "sudo", params: ["command": "apt upgrade"])
        for (name, requests) in [("reply", []), ("approval", [approval]), ("questions", [clarify, sudo])] {
            let snapshot = SessionSnapshot(sessionId: "fixture-session-0001", title: "Nightly backup check", transcript: transcript, openRequests: requests, resumeHandle: "fixture-session-0001")
            let app = launch(["KARGA_DEV_IDENTITY": "memory", "KARGA_DEV_SEED": Self.fixtureSeed, "KARGA_DEV_SERVER": "127.0.0.1:9", "KARGA_DEV_LOOK": "Dark",
                              "KARGA_DEV_SNAPSHOT": String(decoding: try SessionStoreJSON.encoder.encode(snapshot), as: UTF8.self)])
            XCTAssertTrue(element(app, "karga.transcript").waitForExistence(timeout: 15))
            switch name {
            case "reply":
                XCTAssertTrue(element(app, "karga.failed").waitForExistence(timeout: 5), "a failed turn says so")
                XCTAssertFalse(app.hasWords("/retry"), "the step written for a terminal is left out")
                keep(app, "failed-Dark")
                element(app, "karga.transcript").scroll(byDeltaX: 0, deltaY: 600)
                app.buttons.matching(identifier: "karga.tool").firstMatch.click()
                XCTAssertTrue(app.hasWords("no space left"), "a tool row opens on what came back")
            case "approval":
                app.buttons["More options"].click()
                app.buttons.matching(NSPredicate(format: "label BEGINSWITH 'Always allow'")).firstMatch.click()
                element(app, "karga.approve.once").click()
                XCTAssertTrue(app.hasWords("permanent allowlist"), "Always allow asks first")
            default:
                XCTAssertTrue(app.secureTextFields["karga.value.field"].exists, "a password has a field of its own")
                app.buttons.matching(NSPredicate(format: "label BEGINSWITH 'Only the newest'")).firstMatch.click()
                app.buttons["Next"].click()
                XCTAssertTrue(app.hasWords("Anything else?"), "the second question follows the first")
            }
            keep(app, "\(name)-Dark")
            app.terminate()
        }
    }

    /// The app on a live server: the package's own fake gateway, in this test's process (#17, BL-50).
    @MainActor
    func testALiveTurnThatWaitsAndFails() throws {
        let gateway = FakeGateway()
        let chat = "fixture-session-0001"
        let runs = Flag()
        let failed = Flag()
        gateway.script.hello = [.text(#"{"jsonrpc":"2.0","method":"event","params":{"type":"gateway.ready","payload":{"replay_epoch":"e"}}}"#)]
        gateway.script.rpcHandler = { method, _ in
            switch method {
            case GatewayMethods.sessionMostRecent: return ["session_id": .string(chat), "source": "karga", "title": "Live chat"]
            case GatewayMethods.sessionList: return ["sessions": [["id": .string(chat), "title": "Live chat", "source": "karga"]]]
            case GatewayMethods.sessionResume:
                // the turn is another device's: the window reads its rows as it starts
                let question: JSONValue = ["role": "user", "row_id": 1, "text": "Check the backup"]
                let boundary: JSONValue = ["role": "assistant", "row_id": 2, "text": "Not processed.", "display_kind": "failed_turn", "display_metadata": ["error": "Rate limited"]]
                let running = runs.isSet && !failed.isSet
                return ["session_id": .string(chat), "running": .bool(running), "open_requests": [], "messages": .array(failed.isSet ? [question, boundary] : [question]),
                        "inflight": running ? ["user": "Check the backup", "assistant": "", "streaming": true] : .null]
            case GatewayMethods.sessionEventsSince: return ["count": 0, "epoch": "e", "latest_seq": 0, "truncated": false, "events": []]
            default: return nil
            }
        }
        do { try gateway.start() } catch { throw XCTSkip("this Xcode gives its test runner no right to listen (ENABLE_INCOMING_NETWORK_CONNECTIONS)") }
        defer { gateway.stop() }
        var seq = 0
        func push(_ type: String, _ payload: JSONValue) {
            seq += 1
            gateway.push(#"{"jsonrpc":"2.0","method":"event","params":{"type":"\#(type)","session_id":"\#(chat)","seq":\#(seq),"payload":\#(payload.text)}}"#)
        }
        let app = launch(["KARGA_DEV_IDENTITY": "memory", "KARGA_DEV_SEED": Self.fixtureSeed, "KARGA_DEV_SERVER": "\(gateway.address.host):\(gateway.address.port)"])
        XCTAssertTrue(app.staticTexts["karga.server.state"].waitForExistence(timeout: 15))
        let connected = XCTNSPredicateExpectation(predicate: NSPredicate { _, _ in app.hasWords("Hermes · Connected") }, object: nil)
        XCTAssertEqual(XCTWaiter().wait(for: [connected], timeout: 15), .completed)
        runs.set()
        push("message.start", ["turn_id": "t"])
        push("thinking.delta", ["text": "⏳ Rate limited — retrying in 30s (attempt 2/5)"])
        let wait = element(app, "karga.wait")
        XCTAssertTrue(wait.waitForExistence(timeout: 5), "the wait for the provider is told")
        XCTAssertTrue(Self.words(of: wait).contains("attempt 2/5"))
        XCTAssertTrue(element(app, "karga.stop").exists, "a turn that runs can be stopped")
        // typed meanwhile: it waits under the reply, and Edit gives it back with its two lines
        let composer = element(app, "karga.composer")
        composer.click()
        composer.typeText("And the logs")
        composer.typeKey(.return, modifierFlags: .shift)
        composer.typeText("of today")
        XCTAssertEqual(composer.value as? String, "And the logs\nof today", "Shift-Return breaks the line")
        composer.typeKey(.return, modifierFlags: [])
        XCTAssertTrue(element(app, "karga.waiting").waitForExistence(timeout: 5), "the message waits")
        XCTAssertFalse(gateway.clientFrames.contains { $0.contains("prompt.submit") })
        let queued = XCTAttachment(screenshot: app.windows.firstMatch.screenshot())
        queued.name = "queued"
        queued.lifetime = .keepAlways
        add(queued)
        app.buttons["Edit"].firstMatch.click()
        XCTAssertTrue(element(app, "karga.waiting").waitForNonExistence(timeout: 5))
        XCTAssertEqual(composer.value as? String, "And the logs\nof today")
        composer.click()
        composer.typeKey("a", modifierFlags: .command)
        composer.typeKey(.delete, modifierFlags: [])
        failed.set()
        push("message.complete", ["text": "", "status": "error", "error": "Rate limited\nDetails: 429\nThen /retry."])
        XCTAssertTrue(element(app, "karga.failed").waitForExistence(timeout: 5), "the turn is not an empty reply")
        XCTAssertFalse(wait.exists)
        app.buttons["Retry"].click()
        let sent = XCTNSPredicateExpectation(predicate: NSPredicate { _, _ in
            gateway.clientFrames.contains { $0.contains("prompt.submit") && $0.contains("Check the backup") }
        }, object: nil)
        XCTAssertEqual(XCTWaiter().wait(for: [sent], timeout: 5), .completed, "Retry asks the same again")
    }

    @MainActor
    private func keep(_ app: XCUIApplication, _ name: String) {
        let picture = XCTAttachment(screenshot: app.windows.firstMatch.screenshot())
        picture.name = name
        picture.lifetime = .keepAlways
        add(picture)
    }

    @MainActor
    func testACodeThatIsNotACodeSaysSo() {
        let app = launch(["KARGA_DEV_IDENTITY": "memory"])
        let start = element(app, "karga.pairing.start")
        XCTAssertTrue(start.waitForExistence(timeout: 10), "no welcome")
        start.click()
        let code = element(app, "karga.pairing.code")
        XCTAssertTrue(code.waitForExistence(timeout: 10), "no code field")
        code.click()
        code.typeText("not a code")
        XCTAssertFalse(element(app, "karga.pairing.submit").isEnabled, "nothing to go on with")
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

    // MARK: a cold open lands on the end (F4, the M2.0 device round)

    /// Sixty rows of three lines, far taller than the window. A turn in flight comes from its wire shape, as
    /// `session.resume` carries it.
    private static func longTranscript(turnInFlight: Bool) throws -> Transcript {
        var transcript = Transcript()
        transcript.rows = (1...60).map { index in
            let text = "This is row \(index) of sixty, each one long enough to run to a third line in the window: "
                + String(repeating: "the quick brown fox jumps over the lazy dog. ", count: 4)
            return TranscriptRow(rowId: Int64(index), role: index % 2 == 1 ? "user" : "assistant", text: text)
        }
        if turnInFlight {
            let wire = #"{"user":"the newest question","assistant":"A reply that is still being written, "#
                + #"one piece at a time, while this device was closed.","streaming":true,"status":"running"}"#
            transcript.inflight = try JSONDecoder().decode(InflightTurn.self, from: Data(wire.utf8))
        }
        return transcript
    }

    /// Opens the app cold on a transcript a device was live on until it closed: the snapshot goes in the app's
    /// environment as `session.json`'s text (`KARGA_DEV_SNAPSHOT`), and nothing listens on the server's port.
    @MainActor
    private func launchCold(on transcript: Transcript) throws -> XCUIApplication {
        let snapshot = SessionSnapshot(sessionId: "fixture-session-0001", title: "A long chat", transcript: transcript)
        let text = String(decoding: try SessionStoreJSON.encoder.encode(snapshot), as: UTF8.self)
        return launch(["KARGA_DEV_IDENTITY": "memory", "KARGA_DEV_SEED": Self.fixtureSeed,
                       "KARGA_DEV_SERVER": "127.0.0.1:9", "KARGA_DEV_SNAPSHOT": text])
    }

    /// The sidebar's menu (M17.04): pin, rename and delete, each written to the server and shown once it has said so.
    @MainActor
    func testAChatIsPinnedRenamedAndDeletedFromItsMenu() throws {
        let gateway = FakeGateway()
        gateway.script.hello = [.text(#"{"jsonrpc":"2.0","method":"event","params":{"type":"gateway.ready","payload":{"replay_epoch":"e","session_authority":true}}}"#)]
        let store = ChatStore()
        gateway.script.rpcHandler = { store.answer($0, $1) }
        do { try gateway.start() } catch { throw XCTSkip("this Xcode gives its test runner no right to listen (ENABLE_INCOMING_NETWORK_CONNECTIONS)") }
        defer { gateway.stop() }
        let app = launch(["KARGA_DEV_IDENTITY": "memory", "KARGA_DEV_SEED": Self.fixtureSeed, "KARGA_DEV_SERVER": "\(gateway.address.host):\(gateway.address.port)"])
        let row = app.outlines.staticTexts["Second chat"].firstMatch
        XCTAssertTrue(row.waitForExistence(timeout: 15))
        XCTAssertFalse(app.staticTexts["Pinned"].exists)
        row.rightClick()
        let menu = XCTAttachment(screenshot: app.windows.firstMatch.screenshot())
        menu.name = "chat-menu"
        menu.lifetime = .keepAlways
        add(menu)
        app.outlines.menuItems["Pin"].firstMatch.click()
        XCTAssertTrue(app.staticTexts["Pinned"].waitForExistence(timeout: 5))
        row.rightClick()
        app.outlines.menuItems["Rename…"].firstMatch.click()
        let field = app.sheets.textFields.firstMatch
        XCTAssertTrue(field.waitForExistence(timeout: 5))
        XCTAssertFalse(app.sheets.buttons["Save"].isEnabled, "nothing to save yet")
        field.click()
        field.typeKey("a", modifierFlags: .command)
        field.typeText("A better name")
        app.sheets.buttons["Save"].click()
        let renamed = app.outlines.staticTexts["A better name"].firstMatch
        // the menu bar has the same for the chat on screen, and Find Chats takes the keyboard to the field
        app.menuBars.menuBarItems["Chat"].click()
        XCTAssertFalse(app.menuBars.menuItems["Stop Reply"].isEnabled)
        app.menuBars.menuItems["Rename…"].click()
        XCTAssertTrue(app.sheets.textFields.firstMatch.waitForExistence(timeout: 5))
        XCTAssertEqual(app.sheets.textFields.firstMatch.value as? String, "First chat")
        app.sheets.buttons["Cancel"].click()
        app.typeKey("f", modifierFlags: [.command, .shift])
        app.typeText("better")
        XCTAssertTrue(app.outlines.staticTexts["First chat"].firstMatch.waitForNonExistence(timeout: 5))
        app.typeKey(.escape, modifierFlags: [])
        app.typeKey("/", modifierFlags: .command)
        XCTAssertTrue(app.windows["Keyboard Shortcuts"].waitForExistence(timeout: 5))
        app.windows["Keyboard Shortcuts"].buttons[XCUIIdentifierCloseWindow].click()
        XCTAssertTrue(renamed.waitForExistence(timeout: 5))
        renamed.rightClick()
        app.outlines.menuItems["Delete…"].firstMatch.click()
        XCTAssertTrue(app.sheets.buttons["Delete"].waitForExistence(timeout: 5))
        let question = XCTAttachment(screenshot: app.windows.firstMatch.screenshot())
        question.name = "delete"
        question.lifetime = .keepAlways
        add(question)
        app.sheets.buttons["Delete"].click()
        XCTAssertTrue(renamed.waitForNonExistence(timeout: 5))
        XCTAssertTrue(app.outlines.staticTexts["First chat"].firstMatch.exists)
    }

    /// From Welcome to a paired window and back (M01, M27.03): the link, the server to check, the join, and Unpair.
    @MainActor
    func testAMacPairsAndUnpairs() throws {
        let gateway = FakeGateway()
        gateway.script.hello = [.text(#"{"jsonrpc":"2.0","method":"event","params":{"type":"gateway.ready","payload":{"replay_epoch":"e","session_authority":true}}}"#)]
        gateway.script.pairResponse = (200, #"{"ok":true,"fingerprint":"0123456789abcdef"}"#)
        let store = ChatStore()
        gateway.script.rpcHandler = { store.answer($0, $1) }
        do { try gateway.start() } catch { throw XCTSkip("this Xcode gives its test runner no right to listen (ENABLE_INCOMING_NETWORK_CONNECTIONS)") }
        defer { gateway.stop() }
        let app = launch(["KARGA_DEV_IDENTITY": "memory", "KARGA_DEV_LOOK": "Dark"])
        XCTAssertTrue(element(app, "karga.pairing.start").waitForExistence(timeout: 10))
        keep(app, "welcome-Dark")
        element(app, "karga.pairing.start").click()
        let code = element(app, "karga.pairing.code")
        XCTAssertTrue(code.waitForExistence(timeout: 5))
        code.click()
        code.typeText("karga-pair://\(gateway.address.host):\(gateway.address.port)/test-mac/wbLGVyXu07FAP5KzaSdbLEM0VSR9pLgpSYqcEPFodr4?v=1")
        keep(app, "link-Dark")
        element(app, "karga.pairing.submit").click()
        XCTAssertTrue(element(app, "karga.pairing.join").waitForExistence(timeout: 5))
        XCTAssertFalse(gateway.requests.contains { $0.path.hasPrefix("/v1/pair") }, "nothing is sent before the person says so")
        element(app, "karga.pairing.join").click()
        XCTAssertTrue(element(app, "karga.pairing.done").waitForExistence(timeout: 10))
        keep(app, "paired-Dark")
        element(app, "karga.pairing.done").click()
        XCTAssertTrue(app.outlines.staticTexts["First chat"].firstMatch.waitForExistence(timeout: 10))
        element(app, "karga.settings").click()
        let unpair = element(app, "karga.unpair")
        XCTAssertTrue(unpair.waitForExistence(timeout: 5))
        let settings = XCTAttachment(screenshot: app.windows.containing(.any, identifier: "karga.unpair").firstMatch.screenshot())
        settings.name = "settings-Dark"
        settings.lifetime = .keepAlways
        add(settings)
        unpair.click()
        app.sheets.buttons["Unpair"].click()
        XCTAssertTrue(element(app, "karga.pairing.start").waitForExistence(timeout: 10), "back at Welcome")
        XCTAssertTrue(gateway.requests.contains { $0.method == "DELETE" && $0.path == "/v1/devices/self" }, "the server forgets this Mac too")
    }

    /// The transcript's rows, oldest first. A row is one element named for its speaker, and its text is not on the
    /// element: a row is told by its place, and the turn in flight is the last row while there is one.
    @MainActor
    private static func rows(_ app: XCUIApplication) -> [XCUIElement] {
        let speakers = NSPredicate(format: "label BEGINSWITH 'You' OR label BEGINSWITH 'Hermes'")
        let transcript = app.descendants(matching: .any).matching(identifier: "karga.transcript").firstMatch
        return transcript.children(matching: .any).matching(speakers).allElementsBoundByIndex
    }

    /// The transcript runs on past the window, and its end — the newest row, or the turn in flight — is whole in
    /// view. Read again on every try, on the snapshot: a row redrawn while it is resolved breaks the scan.
    @MainActor
    private func assertTheEndIsInView(_ app: XCUIApplication, file: StaticString = #filePath, line: UInt = #line) {
        let transcript = element(app, "karga.transcript")
        XCTAssertTrue(transcript.waitForExistence(timeout: 15), "no transcript", file: file, line: line)
        let landed = XCTNSPredicateExpectation(predicate: NSPredicate { _, _ in
            let viewport = transcript.frame
            guard let oldest = Self.rows(app).first, let newest = Self.rows(app).last else { return false }
            return newest.frame.minY - oldest.frame.minY > viewport.height
                && newest.frame.minY >= viewport.minY - 1 && newest.frame.maxY <= viewport.maxY + 1
        }, object: nil)
        let result = XCTWaiter().wait(for: [landed], timeout: 15)
        if result != .completed {
            let newest = Self.rows(app).last
            XCTFail("the end of the transcript is not in view: newest row \(newest?.frame ?? .zero)"
                + " · transcript \(transcript.frame)", file: file, line: line)
        }
    }

    @MainActor
    func testAColdOpenLandsOnTheNewestRowOfALongChat() throws {
        let app = try launchCold(on: Self.longTranscript(turnInFlight: false))
        assertTheEndIsInView(app)
    }

    @MainActor
    func testAColdOpenLandsOnATurnInFlight() throws {
        let app = try launchCold(on: Self.longTranscript(turnInFlight: true))
        assertTheEndIsInView(app)
    }

    /// A draft that runs to more lines takes height from the transcript, and nothing else changes: no row, no turn.
    /// The window was on the end, and stays on it.
    @MainActor
    func testTheEndStaysInViewWhileTheComposerGrows() throws {
        let app = try launchCold(on: Self.longTranscript(turnInFlight: false))
        assertTheEndIsInView(app)
        let transcript = element(app, "karga.transcript")
        let composer = element(app, "karga.composer")
        let before = transcript.frame.height
        let window = app.windows.firstMatch.frame
        composer.click()
        composer.typeText(String(repeating: "a draft long enough to run over several lines of the composer ", count: 5))
        let grew = XCTNSPredicateExpectation(predicate: NSPredicate { _, _ in transcript.frame.height < before - 20 },
                                             object: nil)
        let result = XCTWaiter().wait(for: [grew], timeout: 15)
        XCTAssertEqual(result, .completed, "the composer did not grow: window \(window) → \(app.windows.firstMatch.frame), transcript \(before) → \(transcript.frame.height), composer \(composer.frame), "
            + "\((composer.value as? String ?? "").count) letters in it, note \(element(app, "karga.status").exists ? "\(element(app, "karga.status").frame)" : "none")")
        assertTheEndIsInView(app)
    }
}

/// Set on the test's thread, read on the gateway's.
private final class Flag: @unchecked Sendable {
    private let lock = NSLock()
    private var value = false
    var isSet: Bool { lock.withLock { value } }
    func set() { lock.withLock { value = true } }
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

/// Two stored chats on Hermes 1.0's wire that take the sidebar's writes.
private final class ChatStore: @unchecked Sendable {
    private let lock = NSLock()
    private var chats: [(id: String, title: String, pinned: Bool)] = [("one", "First chat", false), ("two", "Second chat", false)]

    func answer(_ method: String, _ params: JSONValue) -> JSONValue? {
        lock.withLock {
            let id = params["session_id"]?.stringValue ?? "one"
            switch method {
            case GatewayMethods.sessionList:
                let rows = chats.map { chat -> JSONValue in
                    ["id": .string(chat.id), "session_id": .string(chat.id), "source": "local", "title": .string(chat.title), "pinned": .bool(chat.pinned),
                     "last_active_at": chat.id == "one" ? 2 : 1]
                }
                return ["sessions": params["scope"] == "stored" ? .array(rows) : []]
            case GatewayMethods.sessionResume:
                return ["session_id": .string(id), "stored_session_id": .string(id), "revision": 1, "execution_generation": 1, "running": false, "messages": [], "open_requests": []]
            case GatewayMethods.sessionEventsSince:
                return ["count": 0, "epoch": "e", "latest_seq": 0, "truncated": false, "events": []]
            case GatewayMethods.sessionMutate:
                guard let index = chats.firstIndex(where: { $0.id == id }), let operation = params["operation"] else { return nil }
                var out: JSONValue = ["session_id": .string(id), "operation": operation, "revision": 2]
                switch operation.stringValue {
                case "rename":
                    chats[index].title = params["payload"]?["title"]?.stringValue ?? ""
                    out["title"] = .string(chats[index].title)
                case "sidebar": chats[index].pinned = params["payload"]?["pinned"]?.boolValue ?? false
                default:
                    chats.remove(at: index)
                    out["deleted_ids"] = [.string(id)]
                }
                return out
            default:
                return nil
            }
        }
    }
}

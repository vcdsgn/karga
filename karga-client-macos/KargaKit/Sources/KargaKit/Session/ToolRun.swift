import Foundation

/// One tool call as the chat shows it: a row, and what opens under it (M10; Android's F10.01 and F10.03).
public struct ToolRun: Sendable, Hashable, Codable {
    public enum State: String, Sendable, Hashable, Codable {
        case running, done, failed
        /// The turn ended before the call did.
        case stopped
    }

    public var callID: String
    public var name: String
    public var state: State
    /// The gateway's own short form of the call.
    public var preview: String?
    public var args: JSONValue?
    /// What came back, cut to a size a window can hold; `nil` when the chat keeps none.
    public var output: String?
    public var exitCode: Int64?
    public var duration: Double?

    public init(callID: String, name: String, state: State = .running, preview: String? = nil, args: JSONValue? = nil) {
        self.callID = callID
        self.name = name
        self.state = state
        self.preview = preview
        self.args = args
    }

    /// A row of a stored transcript.
    init(message: TranscriptMessage, callID: String) {
        self.init(callID: callID, name: message.name ?? "", state: .done, preview: message.context, args: message.args)
        read(result: message.content ?? message.text.map(JSONValue.string), text: nil)
    }

    mutating func complete(_ payload: ToolCompletePayload) {
        state = .done
        if let name = payload.name, !name.isEmpty { self.name = name }
        args = payload.args ?? args
        duration = payload.durationS
        read(result: payload.result, text: payload.resultText)
    }

    // MARK: words

    public var isCommand: Bool {
        ["terminal", "shell", "bash"].contains(where: name.contains)
    }

    /// The command, the file, the address: what the call is about, on one line.
    public var target: String {
        for value in [preview, argument(["command", "cmd", "code", "query", "path", "url"]), firstArgument] {
            let line = value?.split(whereSeparator: \.isNewline).first.map { $0.trimmingCharacters(in: .whitespaces) } ?? ""
            if !line.isEmpty { return line }
        }
        return ""
    }

    /// "Ran df -h", "Read /etc/hosts"; a tool without a verb of its own is named.
    public var title: String {
        let isRunning = state == .running
        let verb: String? = if isCommand { isRunning ? "Running" : "Ran" }
            else if name == "read_file" { isRunning ? "Reading" : "Read" }
            else if name == "write_file" { isRunning ? "Writing" : "Wrote" }
            else if name == "patch" { isRunning ? "Editing" : "Edited" }
            else if name.contains("search") { isRunning ? "Searching" : "Searched" }
            else { nil }
        let words = name.replacingOccurrences(of: "_", with: " ").replacingOccurrences(of: "-", with: " ").trimmingCharacters(in: .whitespaces)
        let named = words.isEmpty ? "Tool" : words.prefix(1).uppercased() + words.dropFirst()
        if target.isEmpty { return named }
        return verb.map { "\($0) \(target)" } ?? "\(named) · \(target)"
    }

    /// The row's last word.
    public var meta: String {
        switch state {
        case .running: "Running…"
        case .stopped: "Stopped"
        case .failed: exitCode.map { "Exit \($0)" } ?? "Failed"
        case .done: duration.map(Self.time) ?? ""
        }
    }

    /// What the call was given: the command, else one `name: value` a line.
    public var input: String {
        if isCommand || name == "execute_code", let command = argument(["command", "cmd", "code"]) { return Self.bounded(command) }
        guard case .object(let fields)? = args, !fields.isEmpty else { return Self.bounded(preview ?? "") }
        if fields.count == 1, let only = fields.first { return Self.bounded(Self.words(only.value)) }
        return Self.bounded(fields.keys.sorted().map { "\($0): \(Self.words(fields[$0] ?? .null))" }.joined(separator: "\n"))
    }

    private func argument(_ keys: [String]) -> String? {
        keys.lazy.compactMap { args?[$0]?.stringValue }.first { !$0.isEmpty }
    }

    private var firstArgument: String? {
        guard case .object(let fields)? = args else { return nil }
        return fields.keys.sorted().lazy.compactMap { fields[$0].map(Self.words) }.first { !$0.isEmpty }
    }

    private static func words(_ value: JSONValue) -> String {
        value.stringValue ?? value.text
    }

    /// "1.4 s", "45 s", "2 m 3 s".
    static func time(_ seconds: Double) -> String {
        if seconds < 10 { return String(format: "%.1f s", locale: Locale(identifier: "en_US_POSIX"), seconds) }
        let whole = Int(seconds.rounded())
        if whole < 60 { return "\(whole) s" }
        return whole % 60 == 0 ? "\(whole / 60) m" : "\(whole / 60) m \(whole % 60) s"
    }

    // MARK: results

    /// A result is an object, often as a string of JSON, or plain text.
    private mutating func read(result: JSONValue?, text: String?) {
        var record = result
        if let string = result?.stringValue {
            let isObject = string.utf8.count < 1 << 20 && string.drop(while: \.isWhitespace).first == "{"
            record = isObject ? JSONValue.parseLenient(string) ?? result : result
        }
        guard case .object? = record, let record else {
            let words = result.flatMap { $0.isNull ? nil : $0.flattenedText.isEmpty ? $0.stringValue : $0.flattenedText } ?? text
            output = words.flatMap { $0.isEmpty ? nil : Self.bounded($0) }
            return
        }
        exitCode = record["exit_code"]?.intValue
        let error = record["error"].flatMap { $0.stringValue ?? $0["message"]?.stringValue }.flatMap { $0.isEmpty ? nil : $0 }
        if let exitCode { state = exitCode == 0 ? .done : .failed } else if error != nil { state = .failed }
        let streams = ["output", "stdout", "stderr"].compactMap { record[$0]?.stringValue }
        let said = (streams + [error].compactMap(\.self)).filter { !$0.allSatisfy(\.isWhitespace) }
        // an output that is there and blank is "No output"; an object with none is shown as it is
        output = streams.isEmpty && error == nil ? Self.bounded(record.text) : Self.bounded(said.joined(separator: "\n"))
    }

    /// The first and the last 8,000 characters, and how many are left out between them.
    static func bounded(_ text: String) -> String {
        let clean = text.contains("\u{1B}") ? text.replacingOccurrences(of: "\u{1B}\\[[0-9;?]*[ -/]*[@-~]", with: "", options: .regularExpression) : text
        let whole = clean.trimmingCharacters(in: .newlines)
        guard whole.utf8.count > 16_000 else { return whole }
        let count = whole.count
        guard count > 16_000 else { return whole }
        return "\(whole.prefix(8_000))\n… \((count - 16_000).formatted(.number.locale(Locale(identifier: "en_US")))) characters left out …\n\(whole.suffix(8_000))"
    }
}

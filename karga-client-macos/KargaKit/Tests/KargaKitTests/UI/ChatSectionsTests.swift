import Foundation
import Testing

@testable import KargaKit

struct ChatSectionsTests {
    private var calendar: Calendar {
        var calendar = Calendar(identifier: .gregorian)
        calendar.timeZone = TimeZone(secondsFromGMT: 0) ?? .current
        return calendar
    }

    private let now = Date(timeIntervalSince1970: 1_700_006_400) // 2023-11-15 00:00 UTC

    private func chat(_ id: String, _ title: String?, secondsAgo: Double?) throws -> SessionListRow {
        var row: JSONValue = ["id": .string(id), "source": "karga"]
        if let title { row["title"] = .string(title) }
        if let secondsAgo { row["started_at"] = JSONValue.double(now.timeIntervalSince1970 - secondsAgo) }
        return try row.decoding(as: SessionListRow.self)
    }

    @Test
    func aDayIsTheCalendarsNotTwentyFourHours() throws {
        let day = 86_400.0
        let chats = try [chat("a", "A", secondsAgo: 0), chat("b", "B", secondsAgo: 1), chat("c", "C", secondsAgo: 7 * day),
                         chat("d", "D", secondsAgo: 7 * day + 1), chat("e", "E", secondsAgo: 31 * day), chat("f", nil, secondsAgo: nil)]
        let sections = ChatSection.sections(of: chats, now: now, calendar: calendar)
        #expect(sections.map(\.day) == [.today, .yesterday, .previous7Days, .previous30Days, .older])
        #expect(sections.map { $0.chats.map(\.id) } == [["a"], ["b"], ["c"], ["d"], ["e", "f"]])
    }

    @Test
    func searchIgnoresCaseAndAccentsAndLeavesNoEmptyDay() throws {
        let chats = try [chat("a", "Café notes", secondsAgo: 0), chat("b", "Backup", secondsAgo: 90_000), chat("c", nil, secondsAgo: 0)]
        let sections = ChatSection.sections(of: chats, matching: "  CAFE ", now: now, calendar: calendar)
        #expect(sections.map { $0.chats.map(\.id) } == [["a"]])
        #expect(ChatSection.sections(of: chats, matching: "nothing", now: now, calendar: calendar).isEmpty)
    }
}

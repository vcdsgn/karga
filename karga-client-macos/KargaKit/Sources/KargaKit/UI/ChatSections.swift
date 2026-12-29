import Foundation

/// The sidebar's list: the chats by the day they were last used, newest first, narrowed by what is typed in Search (M17.02, M17.03).
public struct ChatSection: Sendable, Hashable, Identifiable {
    public enum Day: Int, Sendable, Hashable, CaseIterable {
        case pinned, today, yesterday, previous7Days, previous30Days, older

        public var title: String {
            switch self {
            case .pinned: "Pinned"
            case .today: "Today"
            case .yesterday: "Yesterday"
            case .previous7Days: "Previous 7 days"
            case .previous30Days: "Previous 30 days"
            case .older: "Older"
            }
        }
    }

    public let day: Day
    public let chats: [SessionListRow]
    public var id: Day { day }

    /// A pinned chat stands once, under Pinned, whatever its day. The server's order is kept inside a day. A chat without a time is among the older ones.
    public static func sections(of chats: [SessionListRow], matching query: String = "", now: Date = Date(), calendar: Calendar = .current) -> [ChatSection] {
        let wanted = query.trimmingCharacters(in: .whitespacesAndNewlines)
        let shown = wanted.isEmpty ? chats : chats.filter { ($0.name ?? "").localizedStandardContains(wanted) }
        let byDay = Dictionary(grouping: shown) { $0.pinned == true ? .pinned : day(of: $0.usedAt, now: now, calendar: calendar) }
        return Day.allCases.compactMap { day in byDay[day].map { ChatSection(day: day, chats: $0) } }
    }

    private static func day(of time: Double?, now: Date, calendar: Calendar) -> Day {
        guard let time else { return .older }
        let from = calendar.startOfDay(for: Date(timeIntervalSince1970: time))
        let days = calendar.dateComponents([.day], from: from, to: calendar.startOfDay(for: now)).day ?? .max
        return switch days {
        case ...0: .today
        case 1: .yesterday
        case ...7: .previous7Days
        case ...30: .previous30Days
        default: .older
        }
    }
}

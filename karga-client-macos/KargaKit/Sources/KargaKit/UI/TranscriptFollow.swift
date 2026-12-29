import Foundation

/// The reader's place in the transcript (04-design-brief.md: "the transcript never moves under the reader. At the
/// bottom, it follows; scrolled up, it stays"; Android's Flow 31, F31.01). At the end the window moves with it — a
/// new row, the next piece of a reply — and above the end nothing moves it.
public struct TranscriptFollow: Sendable, Hashable {
    /// Whether the window is on the end and moves with it.
    public private(set) var follows: Bool

    /// A window that has not been scrolled yet is on the end: a cold open lands on the newest row and the turn in
    /// flight (F4).
    public init(follows: Bool = true) {
        self.follows = follows
    }

    /// The window's geometry over the transcript changed. `moved` says whether the viewport moved over the content:
    /// the reader scrolled, the window changed, or a smaller content pulled it back. Content that grows, or is
    /// replaced in place, is not a move. `atEnd` says whether the end is in view.
    public mutating func changed(moved: Bool, atEnd: Bool) {
        follows = moved ? atEnd : follows
    }
}

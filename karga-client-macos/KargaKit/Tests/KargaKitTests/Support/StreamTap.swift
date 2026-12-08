import Foundation

/// One reader of an `AsyncStream`, for tests: the next element under a deadline, or everything up to a
/// condition. A timed-out read cancels the iterator's wait without consuming an element.
final class StreamTap<Element: Sendable>: @unchecked Sendable {
    private var iterator: AsyncStream<Element>.Iterator

    init(_ stream: AsyncStream<Element>) {
        iterator = stream.makeAsyncIterator()
    }

    func next(timeout: TimeInterval = 5) async -> Element? {
        await withTaskGroup(of: Element?.self) { group in
            group.addTask { await self.iterator.next() }
            group.addTask { try? await Task.sleep(for: .seconds(timeout)); return Element?.none }
            let first = await group.next() ?? nil
            group.cancelAll()
            return first
        }
    }

    /// Elements until `stop` matches, or until nothing arrives within the remaining time.
    func collect(until stop: @escaping @Sendable (Element) -> Bool, timeout: TimeInterval = 5) async -> [Element] {
        var elements: [Element] = []
        let deadline = Date().addingTimeInterval(timeout)
        while Date() < deadline {
            guard let element = await next(timeout: max(0.05, deadline.timeIntervalSinceNow)) else { break }
            elements.append(element)
            if stop(element) { break }
        }
        return elements
    }

    /// Elements until `count` are read or the deadline passes.
    func collect(count wanted: Int, timeout: TimeInterval = 5) async -> [Element] {
        var elements: [Element] = []
        let deadline = Date().addingTimeInterval(timeout)
        while elements.count < wanted, Date() < deadline {
            guard let element = await next(timeout: max(0.05, deadline.timeIntervalSinceNow)) else { break }
            elements.append(element)
        }
        return elements
    }
}

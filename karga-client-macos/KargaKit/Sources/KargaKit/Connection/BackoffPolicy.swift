import Foundation

/// Exponential backoff with jitter (Android's `BackoffPolicy.kt`, the rules of `BackoffPolicyTest.kt`): the
/// nominal delay doubles from 500 ms to a cap of 30 s, and the actual delay sits within ±50 % of the nominal,
/// never below 1 ms and never above the cap. A background loop may raise the cap (120 s on Android).
public struct BackoffPolicy: Sendable {
    public static let defaultBase: TimeInterval = 0.5
    public static let defaultMax: TimeInterval = 30
    public static let defaultFactor = 2.0
    public static let defaultJitterRatio = 0.5
    public static let minimum: TimeInterval = 0.001

    public let base: TimeInterval
    public let max: TimeInterval
    public let factor: Double
    public let jitterRatio: Double
    private var generator: SeededGenerator

    /// `seed` makes the jittered sequence reproducible; `nil` draws from the system generator.
    public init(base: TimeInterval = BackoffPolicy.defaultBase, max: TimeInterval = BackoffPolicy.defaultMax,
                factor: Double = BackoffPolicy.defaultFactor, jitterRatio: Double = BackoffPolicy.defaultJitterRatio, seed: UInt64? = nil) {
        self.base = base
        self.max = max
        self.factor = factor
        self.jitterRatio = jitterRatio
        self.generator = SeededGenerator(seed: seed ?? UInt64.random(in: 1...UInt64.max))
    }

    /// The delay without jitter for a 1-based attempt: `min(max, base · factor^(attempt-1))`.
    public func nominal(attempt: Int, max: TimeInterval? = nil) -> TimeInterval {
        precondition(attempt >= 1, "attempt is 1-based")
        let exponential = base * pow(factor, Double(attempt - 1))
        return Swift.min(max ?? self.max, Swift.max(base, exponential))
    }

    /// The delay to wait before a 1-based retry: the nominal, jittered by ±`jitterRatio`, kept within
    /// `[minimum, max]`.
    public mutating func next(attempt: Int, max: TimeInterval? = nil) -> TimeInterval {
        let nominal = self.nominal(attempt: attempt, max: max)
        guard jitterRatio > 0 else { return nominal }
        let spread = Int64(nominal * jitterRatio * 1000)
        let jitter = spread > 0 ? Double(Int64.random(in: -spread...spread, using: &generator)) / 1000 : 0
        return Swift.min(max ?? self.max, Swift.max(BackoffPolicy.minimum, nominal + jitter))
    }

    public mutating func sequence(count: Int) -> [TimeInterval] {
        (1...count).map { next(attempt: $0) }
    }
}

/// SplitMix64: a small, seedable generator so a test can demand the identical jittered sequence twice.
public struct SeededGenerator: RandomNumberGenerator, Sendable {
    private var state: UInt64

    public init(seed: UInt64) {
        state = seed
    }

    public mutating func next() -> UInt64 {
        state &+= 0x9E37_79B9_7F4A_7C15
        var mixed = state
        mixed = (mixed ^ (mixed >> 30)) &* 0xBF58_476D1CE_4E5B
        mixed = (mixed ^ (mixed >> 27)) &* 0x94D0_49BB1_331_11EB
        return mixed ^ (mixed >> 31)
    }
}

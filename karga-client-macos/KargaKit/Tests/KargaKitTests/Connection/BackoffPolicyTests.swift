import Foundation
import Testing

@testable import KargaKit

/// Android's `BackoffPolicyTest.kt`, rule for rule.
struct BackoffPolicyTests {
    @Test
    func nominalSequenceIsExponentialAndCapped() {
        var policy = BackoffPolicy(jitterRatio: 0)
        #expect(policy.sequence(count: 8) == [0.5, 1, 2, 4, 8, 16, 30, 30])
        #expect(policy.nominal(attempt: 1) == 0.5)
        #expect(policy.nominal(attempt: 40) == 30)
    }

    @Test
    func sameSeedProducesTheIdenticalJitteredSequence() {
        var first = BackoffPolicy(jitterRatio: 0.5, seed: 42)
        var second = BackoffPolicy(jitterRatio: 0.5, seed: 42)
        let expected = first.sequence(count: 10)
        #expect(expected == second.sequence(count: 10))
    }

    @Test
    func differentSeedsDiverge() {
        var first = BackoffPolicy(jitterRatio: 0.5, seed: 1)
        var second = BackoffPolicy(jitterRatio: 0.5, seed: 2)
        #expect(first.sequence(count: 10) != second.sequence(count: 10), "jitter should make sequences differ")
    }

    @Test
    func jitterStaysWithinPlusMinusHalfOfNominalAndNeverExceedsTheCap() {
        for seed in UInt64(1)...40 {
            var policy = BackoffPolicy(jitterRatio: 0.5, seed: seed)
            for attempt in 1...12 {
                let nominal = policy.nominal(attempt: attempt)
                let delay = policy.next(attempt: attempt)
                #expect(delay >= nominal / 2 - 0.001 && delay <= nominal + nominal / 2 + 0.001, "seed \(seed), attempt \(attempt): \(delay) within ±50% of \(nominal)")
                #expect(delay <= 30, "capped")
            }
        }
    }

    @Test
    func delaysAreNeverZeroOrNegative() {
        var policy = BackoffPolicy(jitterRatio: 0.5)
        for delay in policy.sequence(count: 200) {
            #expect(delay >= 0.001)
        }
    }

    @Test
    func capOverrideRaisesTheCeilingForTheBackgroundLoop() {
        var policy = BackoffPolicy(jitterRatio: 0.5, seed: 7)
        #expect(policy.nominal(attempt: 8, max: 120) == 64)
        #expect(policy.nominal(attempt: 9, max: 120) == 120, "128 s nominal, capped at the background ceiling")
        #expect(policy.nominal(attempt: 9) == 30, "the foreground cap stays")
        #expect(policy.next(attempt: 9) <= 30)
        let raised = policy.next(attempt: 9, max: 120)
        #expect(raised >= 60 && raised <= 120)
    }

    @Test
    func theFirstRetryIsHalfASecondAndTheDefaultCapThirtySeconds() {
        var policy = BackoffPolicy(jitterRatio: 0)
        #expect(policy.next(attempt: 1) == BackoffPolicy.defaultBase)
        #expect(policy.max == BackoffPolicy.defaultMax)
        #expect(policy.factor == 2)
        #expect(BackoffPolicy.defaultJitterRatio == 0.5)
    }
}

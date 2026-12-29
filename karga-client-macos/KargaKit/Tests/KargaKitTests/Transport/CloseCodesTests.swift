import Foundation
import Testing

@testable import KargaKit

/// Android's `CloseCodes` verdicts: only the dashboard's own refusals halt; everything else retries, at once
/// for a lost upstream, with backoff otherwise.
struct CloseCodesTests {
    private static func verdict(_ action: CloseCodes.Action, _ detail: String, _ trouble: ConnectionTrouble = .unreachable) -> CloseCodes.Verdict {
        CloseCodes.Verdict(action, detail, trouble)
    }

    @Test
    func aCloseIsClassifiedByItsCode() {
        #expect(CloseCodes.onClosed(code: 1011, reason: "busy") == Self.verdict(.retryNow, "upstream unavailable (busy)", .hermesDown))
        #expect(CloseCodes.onClosed(code: 4401, reason: "") == Self.verdict(.halt, "dashboard auth rejected (4401)", .hermesDown))
        #expect(CloseCodes.onClosed(code: 4403, reason: "chat off") == Self.verdict(.halt, "dashboard chat disabled (4403)", .hermesDown))
        #expect(CloseCodes.onClosed(code: 1000, reason: "") == Self.verdict(.retryBackoff, "closed 1000 ()"))
        #expect(CloseCodes.onClosed(code: 1001, reason: "idle") == Self.verdict(.retryBackoff, "closed 1001 (idle)"))
        #expect(CloseCodes.onClosed(code: 4000, reason: "x") == Self.verdict(.retryBackoff, "closed 4000 (x)"))
    }

    @Test
    func aFailureIsClassifiedByItsCause() {
        #expect(CloseCodes.onFailure(.deviceKeyUnavailable) == Self.verdict(.halt, "device key unavailable"))
        #expect(CloseCodes.onFailure(.handshake(.pairingRejected)) == Self.verdict(.halt, "device not paired", .unpaired))
        #expect(CloseCodes.onFailure(.upgradeFailed(status: 401)) == Self.verdict(.halt, "auth rejected (401)", .unpaired))
        #expect(CloseCodes.onFailure(.handshake(.fetchFailed(status: 401))) == Self.verdict(.halt, "auth rejected (401)", .unpaired))
        #expect(CloseCodes.onFailure(.handshake(.rateLimited)) == Self.verdict(.retryBackoff, "rate limited (429)"))
        #expect(CloseCodes.onFailure(.upgradeFailed(status: 429)) == Self.verdict(.retryBackoff, "rate limited (429)"))
        #expect(CloseCodes.onFailure(.handshake(.fetchFailed(status: 429))) == Self.verdict(.retryBackoff, "rate limited (429)"))
        #expect(CloseCodes.onFailure(.handshake(.fetchFailed(status: 500))) == Self.verdict(.retryBackoff, "challenge fetch failed: HTTP 500"))
        #expect(CloseCodes.onFailure(.handshake(.malformedChallengeBody(keys: ["x"]))) == Self.verdict(.retryBackoff, "malformed challenge body (keys: x)"))
        #expect(CloseCodes.onFailure(.upgradeFailed(status: 500)) == Self.verdict(.retryBackoff, "websocket upgrade failed: HTTP 500"))
        #expect(CloseCodes.onFailure(.socket(detail: "connection lost")) == Self.verdict(.retryBackoff, "connection lost"))
        #expect(CloseCodes.onFailure(.cancelled) == Self.verdict(.retryBackoff, "cancelled"))
    }

    @Test
    func onlyTheDashboardSRefusalsHalt() {
        let failures: [TransportFailure] = [
            .deviceKeyUnavailable, .handshake(.pairingRejected), .handshake(.rateLimited), .handshake(.fetchFailed(status: 401)),
            .handshake(.fetchFailed(status: 403)), .handshake(.fetchFailed(status: 500)), .handshake(.malformedChallengeBody(keys: [])),
            .handshake(.emptyChallengeBody), .upgradeFailed(status: 401), .upgradeFailed(status: 403), .upgradeFailed(status: 429),
            .upgradeFailed(status: 500), .socket(detail: "connection lost"), .socket(detail: "timeout"), .cancelled,
        ]
        let halts = failures.filter { CloseCodes.onFailure($0).action == .halt }
        #expect(halts == [.deviceKeyUnavailable, .handshake(.pairingRejected), .handshake(.fetchFailed(status: 401)), .upgradeFailed(status: 401)])
    }

    @Test
    func authRejectionIsRecognisedOnEitherPath() {
        #expect(CloseCodes.isAuthReject(.handshake(.pairingRejected)))
        #expect(CloseCodes.isAuthReject(.upgradeFailed(status: 401)))
        #expect(!CloseCodes.isAuthReject(.upgradeFailed(status: 429)))
        #expect(!CloseCodes.isAuthReject(.socket(detail: "x")))
        #expect(!CloseCodes.isAuthReject(nil))
    }

    @Test
    func aFailureSLogLineIsACategoryNeverAReply() {
        let failure = TransportFailure.handshake(.malformedChallengeBody(keys: ["nonce", "unexpected"]))
        #expect(failure.logDescription == "malformed challenge body (keys: nonce,unexpected)")
        #expect(failure.localizedDescription == "malformed challenge body (keys: nonce,unexpected)")
        #expect(TransportFailure.upgradeFailed(status: 429).httpStatus == 429)
        #expect(TransportFailure.handshake(.fetchFailed(status: 503)).httpStatus == 503)
        #expect(TransportFailure.socket(detail: "timeout").httpStatus == nil)
        #expect(TransportFailure.handshake(.rateLimited).handshakeError == .rateLimited)
    }
}

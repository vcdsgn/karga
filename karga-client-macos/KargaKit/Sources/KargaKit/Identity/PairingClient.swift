import Foundation

/// A pairing server's reply, as the transport hands it back: the status and at most the first 4096 bytes of the body.
public struct PairingHTTPResponse: Sendable, Hashable {
    public var status: Int
    public var body: String

    public init(status: Int, body: String) {
        self.status = status
        self.body = body
    }
}

public protocol PairingTransport: Sendable {
    func post(url: URL, jsonBody: String) async throws -> PairingHTTPResponse
}

public enum PairingRefusal: String, Sendable, Hashable {
    case badRequest
    case signatureRejected
    case noSession
    case expired
    case rateLimited
    case alreadyPaired
}

/// The one answer a join gives: paired (the device's fingerprint at that server), refused with the documented
/// category, or failed. A failure never carries the server's text: the user sees what to do, not what went wrong.
public enum PairingResult: Sendable, Hashable {
    case paired(fingerprint: String)
    case refused(PairingRefusal)
    case failed

    public var fingerprint: String? {
        if case .paired(let fingerprint) = self { return fingerprint }
        return nil
    }

    public var refusal: PairingRefusal? {
        if case .refused(let refusal) = self { return refusal }
        return nil
    }

    public var isPaired: Bool {
        fingerprint != nil
    }
}

/// `POST /v1/pair` (karga-pair v1), the twin of Android's `PairingClient.kt`.
public struct PairingClient: Sendable {
    /// Signed over the UTF-8 bytes of this text followed by the exact `nonce_b64` text (43 characters).
    public static let domain = "karga-pair-v1"
    public static let version = 1
    public static let joinPath = "/v1/pair"
    public static let maxResponseBytes = 4096

    private let transport: any PairingTransport

    public init(transport: any PairingTransport = URLSessionPairingTransport()) {
        self.transport = transport
    }

    /// The join body for an offer: `{v, name, pubkey_b64, nonce_b64, sig_b64}`, compact JSON.
    public func joinBody(offer: PairingOffer, signer: any DeviceKeySigner) throws -> String {
        let signed = Data(Self.domain.utf8) + Data(offer.nonce.utf8)
        let signature = try signer.sign(signed)
        let body: JSONValue = [
            "v": .int(Int64(Self.version)),
            "name": .string(offer.deviceName),
            "pubkey_b64": .string(signer.publicKeyBase64),
            "nonce_b64": .string(offer.nonce),
            "sig_b64": .string(signature.base64EncodedString()),
        ]
        return body.text
    }

    /// Joins. A transport that throws, a reply that is not a documented one, a success body that does not read:
    /// all are `.failed`.
    public func join(offer: PairingOffer, signer: any DeviceKeySigner) async -> PairingResult {
        let url = URL(string: "http://\(offer.host):\(offer.port)\(Self.joinPath)")
        guard let url, let body = try? joinBody(offer: offer, signer: signer),
              let response = try? await transport.post(url: url, jsonBody: body) else {
            return .failed
        }
        return Self.interpret(response)
    }

    static func interpret(_ response: PairingHTTPResponse) -> PairingResult {
        switch response.status {
        case 200: return parseSuccess(response.body)
        case 400: return .refused(.badRequest)
        case 401: return .refused(.signatureRejected)
        case 404: return .refused(.noSession)
        case 409: return .refused(.alreadyPaired)
        case 410: return .refused(.expired)
        case 429: return .refused(.rateLimited)
        default: return .failed
        }
    }

    private static func parseSuccess(_ body: String) -> PairingResult {
        guard let json = JSONValue.parseLenient(body), let ok = json["ok"], ok == .bool(true) || ok == .string("true"),
              let fingerprint = json["fingerprint"]?.stringValue, isFingerprint(fingerprint) else {
            return .failed
        }
        return .paired(fingerprint: fingerprint)
    }

    /// 16 lowercase hex characters.
    public static func isFingerprint(_ text: String) -> Bool {
        text.count == 16 && text.allSatisfy { $0.isASCII && $0.isHexDigit && !$0.isUppercase }
    }
}

public extension PairingResult {
    /// Android's wording, which the Mac reuses (02-continuity-spec.md); "phone" became "device".
    var userMessage: String {
        switch self {
        case .paired:
            "Paired"
        case .refused(.badRequest):
            "This pairing request was refused. Create a new code and try again."
        case .refused(.signatureRejected):
            "This device could not prove its key. Try again."
        case .refused(.noSession):
            "This code was already used or is not active. Create a new code."
        case .refused(.expired):
            "This code expired. Create a new code."
        case .refused(.rateLimited):
            "Too many attempts. Wait a moment and try again."
        case .refused(.alreadyPaired):
            "This device is already paired with this server."
        case .failed:
            "Could not reach the server. Check the tailnet connection and try again."
        }
    }
}

/// `URLSession`, one POST, a 15 second limit, the body cut at 4096 bytes like Android's `peekBody`.
public struct URLSessionPairingTransport: PairingTransport, Sendable {
    private let session: URLSession

    public init(session: URLSession? = nil) {
        if let session {
            self.session = session
        } else {
            let configuration = URLSessionConfiguration.ephemeral
            configuration.timeoutIntervalForRequest = 15
            configuration.timeoutIntervalForResource = 30
            self.session = URLSession(configuration: configuration)
        }
    }

    public func post(url: URL, jsonBody: String) async throws -> PairingHTTPResponse {
        var request = URLRequest(url: url)
        request.httpMethod = "POST"
        request.setValue("application/json", forHTTPHeaderField: "Content-Type")
        request.httpBody = Data(jsonBody.utf8)
        let (data, response) = try await session.data(for: request)
        let status = (response as? HTTPURLResponse)?.statusCode ?? 0
        return PairingHTTPResponse(status: status, body: String(decoding: data.prefix(PairingClient.maxResponseBytes), as: UTF8.self))
    }
}

import CryptoKit
import Foundation

/// What the pairing join and the gateway handshake need of the device's key: the public key as the wire spells
/// it, and pure Ed25519 signatures. Nothing in here ever prints the private key.
public protocol DeviceKeySigner: Sendable {
    /// The 32-byte public key, standard base64, 44 characters: the `X-Karga-Device` header and `pubkey_b64`.
    var publicKeyBase64: String { get }

    /// Signs exactly these bytes. The domain is the caller's: `karga-pair-v1` for a join, `karga-hs1` for the handshake.
    func sign(_ data: Data) throws -> Data
}

/// Ed25519 over Curve25519 (CryptoKit), the twin of Android's `SoftwareDeviceKey`.
///
/// CryptoKit signs with a random nonce, so two signatures over the same bytes differ; Android's JCA and Python's
/// `cryptography` are deterministic and reproduce each other's bytes. Verification is the same everywhere, so
/// the Mac proves a signature vector by verifying it and never by comparing bytes.
public struct SoftwareDeviceKey: DeviceKeySigner, Sendable, Hashable {
    public let privateKey: Curve25519.Signing.PrivateKey // gitleaks:allow

    /// A new key.
    public init() {
        privateKey = Curve25519.Signing.PrivateKey()
    }

    /// The key for a 32-byte seed.
    public init(rawRepresentation seed: Data) throws {
        privateKey = try Curve25519.Signing.PrivateKey(rawRepresentation: seed)
    }

    /// The 32 bytes to keep in the identity store. Never log them.
    public var rawRepresentation: Data {
        privateKey.rawRepresentation
    }

    public var publicKeyBase64: String {
        privateKey.publicKey.rawRepresentation.base64EncodedString()
    }

    /// The id the server prints for this device: the first 16 hex characters of the public key.
    public var deviceID: String {
        privateKey.publicKey.rawRepresentation.prefix(8).map { String(format: "%02x", $0) }.joined()
    }

    public func sign(_ data: Data) throws -> Data {
        try privateKey.signature(for: data)
    }

    /// Whether a signature verifies under this key's public half.
    public func isValidSignature(_ signature: Data, for data: Data) -> Bool {
        privateKey.publicKey.isValidSignature(signature, for: data)
    }

    public static func == (lhs: SoftwareDeviceKey, rhs: SoftwareDeviceKey) -> Bool {
        lhs.rawRepresentation == rhs.rawRepresentation
    }

    public func hash(into hasher: inout Hasher) {
        hasher.combine(rawRepresentation)
    }
}

extension SoftwareDeviceKey: CustomStringConvertible, CustomDebugStringConvertible {
    /// The public half identifies the key; the private half never appears in a description.
    public var description: String {
        "SoftwareDeviceKey(device: \(deviceID))"
    }

    public var debugDescription: String {
        description
    }
}

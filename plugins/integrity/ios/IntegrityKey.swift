//
//  IntegrityKey.swift — lecodes-plugins/integrity
//
//  This installation's App Attest key (DCAppAttestService): made and attested by register(), used
//  by sign(). No engine, no session — the "integrity" service is one caller (IntegrityService), a
//  host that attests on its own account is another (the LeCodes viewer links this module and never
//  registers the service: a project it runs must not sign in the viewer's name).
//
//  The key lives in the Secure Enclave; what is kept here is its id, in UserDefaults — it is no
//  secret, and it must go with the installation as the key does (a keychain item would outlive a
//  reinstall and name a key that is gone).
//
//  attestKey() takes a key once: a registration that did not reach the server cannot be made again
//  for the same key. So register() always makes a new key and replaces the one kept.
//
//  The environment is the build's: a build run from Xcode attests in App Attest's development
//  environment, TestFlight and the App Store in production (the entitlement
//  com.apple.developer.devicecheck.appattest-environment = production moves a development build
//  there too). The server tells them apart.
//

import CryptoKit
import DeviceCheck
import Foundation

public final class IntegrityKey {

    public enum Failure: Error {
        /// The device cannot attest, or Apple's servers cannot be reached now.
        case unavailable
        /// No key, or the system dropped the one kept.
        case unregistered
        /// The platform refused.
        case failed(String)
    }

    public struct Registration {
        public let keyId: String
        /// The attestation object, base64.
        public let proof: String
    }

    public struct Signature {
        public let keyId: String
        /// The assertion object, base64.
        public let signature: String
    }

    public static let shared = IntegrityKey()

    private let defaults: UserDefaults
    private let store: String

    /// `store`: the UserDefaults key the key's id is kept under — one per use, so that a host's own
    /// key and an app's are two keys.
    public init(store: String = "lecodes.integrity.keyId", defaults: UserDefaults = .standard) {
        self.store = store
        self.defaults = defaults
    }

    /// Whether this device can attest: false in the simulator and on a few iPads.
    public var isSupported: Bool { DCAppAttestService.shared.isSupported }

    /// The id of the key kept, nil when there is none.
    public var keyId: String? { defaults.string(forKey: store) }

    /// Make a key and have Apple attest it for `challenge`. Answers on a queue of the system's.
    public func register(challenge: String, _ done: @escaping (Result<Registration, Failure>) -> Void) {
        let service = DCAppAttestService.shared
        guard service.isSupported else { return done(.failure(.unavailable)) }
        service.generateKey { keyId, error in
            guard let keyId else { return done(.failure(Self.failure(error))) }
            let hash = Data(SHA256.hash(data: Data(challenge.utf8)))
            service.attestKey(keyId, clientDataHash: hash) { attestation, error in
                guard let attestation else { return done(.failure(Self.failure(error))) }
                self.defaults.set(keyId, forKey: self.store)
                done(.success(Registration(keyId: keyId, proof: attestation.base64EncodedString())))
            }
        }
    }

    /// Sign `payload` with the key kept. Answers on a queue of the system's.
    public func sign(_ payload: String, _ done: @escaping (Result<Signature, Failure>) -> Void) {
        let service = DCAppAttestService.shared
        guard service.isSupported, let keyId else { return done(.failure(.unregistered)) }
        let hash = Data(SHA256.hash(data: Data(payload.utf8)))
        service.generateAssertion(keyId, clientDataHash: hash) { assertion, error in
            guard let assertion else {
                let failure = Self.failure(error)
                // The system no longer has the key (a restore from a backup, a reinstall that kept
                // the defaults): nothing will ever sign with this id.
                if case .unregistered = failure { self.defaults.removeObject(forKey: self.store) }
                return done(.failure(failure))
            }
            done(.success(Signature(keyId: keyId, signature: assertion.base64EncodedString())))
        }
    }

    /// Forget the key kept: the next sign() says `unregistered`.
    public func forget() {
        defaults.removeObject(forKey: store)
    }

    private static func failure(_ error: Error?) -> Failure {
        guard let error = error as? DCError else { return .failed(String(describing: error)) }
        switch error.code {
        case .serverUnavailable: return .unavailable
        case .featureUnsupported: return .unavailable
        case .invalidKey: return .unregistered
        default: return .failed("DCError \(error.code.rawValue)")
        }
    }
}

//
//  IntegrityService.swift — lecodes-plugins/integrity
//
//  The "integrity" service over IntegrityKey (this installation's App Attest key). The channel (the
//  calls, IntegrityRegistration, the codes) is Integrity.gen.swift, generated from contract.d.ts.
//
//  The key is the installation's, not the session's: a session that closes leaves it, and a call
//  that Apple answers after the session closed still keeps the key it made.
//

import Foundation
import LeCodes

public final class IntegrityService: IntegrityPlugin {

    private let key: IntegrityKey

    public init(key: IntegrityKey = .shared) {
        self.key = key
    }

    public func keyId(_ reply: Reply<String?, IntegrityCode>) {
        reply.resolve(key.isSupported ? key.keyId : nil)
    }

    public func register(_ challenge: String, _ options: IntegrityOptions?, _ reply: Reply<IntegrityRegistration, IntegrityCode>) {
        guard !challenge.isEmpty else { return reply.fail("Integrity.register: a challenge is required — the text the server issued") }
        key.register(challenge: challenge) { result in
            switch result {
            case .success(let made):
                reply.resolve(IntegrityRegistration(platform: .ios, keyId: made.keyId, proof: made.proof, publicKey: nil))
            case .failure(let failure):
                reply.reject(Self.code(failure, during: "register"))
            }
        }
    }

    public func sign(_ payload: String, _ reply: Reply<IntegritySignature, IntegrityCode>) {
        key.sign(payload) { result in
            switch result {
            case .success(let signed):
                reply.resolve(IntegritySignature(keyId: signed.keyId, signature: signed.signature))
            case .failure(let failure):
                // sign() reaches no server: a device that cannot attest has no key.
                let code = Self.code(failure, during: "sign")
                reply.reject(code == .unavailable ? .unregistered : code)
            }
        }
    }

    private static func code(_ failure: IntegrityKey.Failure, during call: String) -> IntegrityCode {
        switch failure {
        case .unavailable: return .unavailable
        case .unregistered: return call == "register" ? .failed : .unregistered
        case .failed(let why):
            NSLog("[integrity] %@ failed: %@", call, why)
            return .failed
        }
    }
}

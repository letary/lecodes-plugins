//
//  IntegrityService.kt — lecodes-plugins/integrity
//
//  One session of the "integrity" service: the contract's IntegrityPlugin (Integrity.gen.kt reads
//  the calls off the wire) over IntegrityKey — the installation's Keystore key and the Play
//  Integrity token that vouches for it. The key is the installation's, not the session's: closing
//  the session leaves it.
//

package io.letary.lecodes.plugins.integrity

import android.content.Context
import io.letary.lecodes.services.Reply

/** One session of the app's `Integrity`. */
class IntegrityService(context: Context) : IntegrityPlugin {
    private val key = IntegrityKey(context)

    override fun keyId(reply: Reply<String?, IntegrityCode>) {
        reply.resolve(key.keyId)
    }

    override fun register(challenge: String, options: IntegrityOptions?, reply: Reply<IntegrityRegistration, IntegrityCode>) {
        if (challenge.isEmpty()) return reply.fail("Integrity.register: a challenge is required — the text the server issued")
        val project = options?.cloudProjectNumber?.let {
            it.toLongOrNull() ?: return reply.fail("Integrity.register: cloudProjectNumber is the project's number, in digits")
        }
        key.register(challenge, project) { made, failure ->
            if (made != null) {
                reply.resolve(IntegrityRegistration(IntegrityPlatform.ANDROID, made.keyId, made.proof, made.publicKey))
            } else {
                reply.reject(if (failure == IntegrityKey.Failure.UNAVAILABLE) IntegrityCode.UNAVAILABLE else IntegrityCode.FAILED)
            }
        }
    }

    override fun sign(payload: String, reply: Reply<IntegritySignature, IntegrityCode>) {
        val (signed, failure) = key.sign(payload)
        if (signed != null) return reply.resolve(IntegritySignature(signed.keyId, signed.signature))
        reply.reject(if (failure == IntegrityKey.Failure.UNREGISTERED) IntegrityCode.UNREGISTERED else IntegrityCode.FAILED)
    }
}

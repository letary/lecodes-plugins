//
//  IntegrityKey.kt — lecodes-plugins/integrity
//
//  This installation's key: an EC P-256 key of the Android Keystore that a Play Integrity token
//  vouches for. No engine, no session — the "integrity" service is one caller (IntegrityService), a
//  host that attests on its own account is another (the LeCodes viewer uses this class and never
//  registers the service: a project it runs must not sign in the viewer's name).
//
//  Play Integrity vouches for a REQUEST, not for a key. So the registration's token is asked with
//  a nonce that names the key — base64url of SHA-256(challenge ‖ the key's SPKI) — and Google's
//  verdict on the app and the device covers the key, once. From then on the key signs: a 4-byte
//  counter (big-endian) and SHA-256(payload), SHA256withECDSA; what is returned is the counter
//  followed by the signature. The counter is kept beside the key's id and only grows, so a server
//  takes each signature once (the lecodes-integrity package reads all of this).
//
//  register() always makes a new key (alias and counter start over): a registration that did not
//  reach the server is simply made again.
//
//  The Keystore key goes with the app's data, and so do the id and the counter (SharedPreferences).
//

package io.letary.lecodes.plugins.integrity

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import android.util.Log
import com.google.android.play.core.integrity.IntegrityManagerFactory
import com.google.android.play.core.integrity.IntegrityServiceException
import com.google.android.play.core.integrity.IntegrityTokenRequest
import com.google.android.play.core.integrity.model.IntegrityErrorCode
import java.nio.ByteBuffer
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.Signature
import java.security.spec.ECGenParameterSpec

/**
 * `store`: the name the key is kept under (its Keystore alias, its preferences) — one per use, so
 * that a host's own key and an app's are two keys.
 */
class IntegrityKey(context: Context, private val store: String = "lecodes.integrity") {

    enum class Failure { UNAVAILABLE, UNREGISTERED, FAILED }

    class Registration(val keyId: String, val proof: String, val publicKey: String)

    class Signed(val keyId: String, val signature: String)

    private val context = context.applicationContext
    private val prefs get() = context.getSharedPreferences(store, Context.MODE_PRIVATE)

    /** The id of the key kept, null when there is none. */
    val keyId: String? get() = prefs.getString("keyId", null)

    /**
     * Make a key and ask Play Integrity for a token that names it and `challenge`. `done` is called
     * on the main thread with the registration, or with why there is none.
     */
    fun register(challenge: String, cloudProjectNumber: Long?, done: (Registration?, Failure?) -> Unit) {
        val spki: ByteArray
        try {
            val keys = KeyStore.getInstance(KEYSTORE).apply { load(null) }
            if (keys.containsAlias(store)) keys.deleteEntry(store)
            prefs.edit().clear().commit()
            val generator = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, KEYSTORE)
            generator.initialize(
                KeyGenParameterSpec.Builder(store, KeyProperties.PURPOSE_SIGN)
                    .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
                    .setDigests(KeyProperties.DIGEST_SHA256)
                    .build()
            )
            spki = generator.generateKeyPair().public.encoded
        } catch (e: Exception) {
            Log.w(TAG, "no Keystore key: $e")
            return done(null, Failure.FAILED)
        }

        val nonce = Base64.encodeToString(
            sha256(challenge.toByteArray(Charsets.UTF_8), spki),
            Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING,
        )
        val request = IntegrityTokenRequest.builder().setNonce(nonce)
        if (cloudProjectNumber != null) request.setCloudProjectNumber(cloudProjectNumber)
        try {
            IntegrityManagerFactory.create(context).requestIntegrityToken(request.build())
                .addOnSuccessListener { response ->
                    val keyId = Base64.encodeToString(sha256(spki), Base64.NO_WRAP)
                    // The key counts as the installation's only now: a token that never came leaves none.
                    prefs.edit().putString("keyId", keyId).putInt("counter", 0).commit()
                    done(Registration(keyId, response.token(), Base64.encodeToString(spki, Base64.NO_WRAP)), null)
                }
                .addOnFailureListener { e ->
                    Log.w(TAG, "no Play Integrity token: $e")
                    done(null, failureOf(e))
                }
        } catch (e: Exception) {
            Log.w(TAG, "Play Integrity could not be asked: $e")
            done(null, Failure.UNAVAILABLE)
        }
    }

    /** Sign `payload` with the key kept. Synchronous, no network: a few milliseconds in the Keystore. */
    @Synchronized
    fun sign(payload: String): Pair<Signed?, Failure?> {
        val keyId = keyId ?: return null to Failure.UNREGISTERED
        try {
            val keys = KeyStore.getInstance(KEYSTORE).apply { load(null) }
            val key = keys.getKey(store, null) as? PrivateKey
            if (key == null) {
                prefs.edit().clear().commit()   // the system dropped the key: its id names nothing
                return null to Failure.UNREGISTERED
            }
            // The counter is spent before it is used: a crash between the two skips a number, never repeats one.
            val counter = prefs.getInt("counter", 0) + 1
            if (!prefs.edit().putInt("counter", counter).commit()) return null to Failure.FAILED
            val head = ByteBuffer.allocate(4).putInt(counter).array()
            val signature = Signature.getInstance("SHA256withECDSA").run {
                initSign(key)
                update(head)
                update(sha256(payload.toByteArray(Charsets.UTF_8)))
                sign()
            }
            return Signed(keyId, Base64.encodeToString(head + signature, Base64.NO_WRAP)) to null
        } catch (e: Exception) {
            Log.w(TAG, "the key could not sign: $e")
            return null to Failure.FAILED
        }
    }

    /** Forget the key kept: the next sign() says UNREGISTERED. */
    fun forget() {
        try { KeyStore.getInstance(KEYSTORE).apply { load(null) }.deleteEntry(store) } catch (e: Exception) { }
        prefs.edit().clear().commit()
    }

    private fun failureOf(e: Exception): Failure {
        val code = (e as? IntegrityServiceException)?.errorCode ?: return Failure.FAILED
        return when (code) {
            // Nothing to ask (no Google Play, an old one), or nobody answering now: try later.
            IntegrityErrorCode.API_NOT_AVAILABLE, IntegrityErrorCode.PLAY_STORE_NOT_FOUND,
            IntegrityErrorCode.PLAY_STORE_VERSION_OUTDATED, IntegrityErrorCode.PLAY_SERVICES_NOT_FOUND,
            IntegrityErrorCode.PLAY_SERVICES_VERSION_OUTDATED, IntegrityErrorCode.CANNOT_BIND_TO_SERVICE,
            IntegrityErrorCode.NETWORK_ERROR, IntegrityErrorCode.TOO_MANY_REQUESTS,
            IntegrityErrorCode.GOOGLE_SERVER_UNAVAILABLE, IntegrityErrorCode.CLIENT_TRANSIENT_ERROR,
            IntegrityErrorCode.INTERNAL_ERROR -> Failure.UNAVAILABLE
            else -> Failure.FAILED
        }
    }

    private fun sha256(vararg parts: ByteArray): ByteArray {
        val digest = MessageDigest.getInstance("SHA-256")
        parts.forEach { digest.update(it) }
        return digest.digest()
    }

    private companion object {
        const val KEYSTORE = "AndroidKeyStore"
        const val TAG = "integrity"
    }
}

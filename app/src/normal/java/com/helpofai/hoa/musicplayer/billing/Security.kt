package com.helpofai.hoa.musicplayer.billing

import android.util.Base64
import android.util.Log
import java.security.InvalidKeyException
import java.security.KeyFactory
import java.security.NoSuchAlgorithmException
import java.security.PublicKey
import java.security.Signature
import java.security.SignatureException
import java.security.spec.InvalidKeySpecException
import java.security.spec.X509EncodedKeySpec

/**
 * Verifies Google Play purchase signatures locally using the app's RSA public key
 * (`BuildConfig.GOOGLE_PLAY_LICENSING_KEY`).
 *
 * Note: For maximum security against tampered APKs, pair or replace this with
 * server-side verification using the Google Play Developer API.
 */
internal object Security {

    private const val TAG = "BillingSecurity"
    private const val KEY_FACTORY_ALGORITHM = "RSA"
    private const val SIGNATURE_ALGORITHM = "SHA1withRSA"

    /**
     * Verifies that [signedData] was signed by Google Play using the private key
     * matching [base64PublicKey] and matches [signature].
     */
    fun verifyPurchase(
        base64PublicKey: String,
        signedData: String,
        signature: String
    ): Boolean {
        if (signedData.isBlank() || base64PublicKey.isBlank() || signature.isBlank()) {
            Log.e(TAG, "Purchase verification failed: missing data, key, or signature")
            return false
        }

        return try {
            val publicKey = generatePublicKey(base64PublicKey)
            verify(publicKey, signedData, signature)
        } catch (e: Exception) {
            Log.e(TAG, "Purchase verification error: ${e.message}")
            false
        }
    }

    @Throws(IllegalArgumentException::class, NoSuchAlgorithmException::class, InvalidKeySpecException::class)
    private fun generatePublicKey(encodedPublicKey: String): PublicKey {
        val decodedKey = Base64.decode(encodedPublicKey, Base64.DEFAULT)
        val keyFactory = KeyFactory.getInstance(KEY_FACTORY_ALGORITHM)
        return keyFactory.generatePublic(X509EncodedKeySpec(decodedKey))
    }

    @Throws(
        IllegalArgumentException::class,
        NoSuchAlgorithmException::class,
        InvalidKeyException::class,
        SignatureException::class
    )
    private fun verify(publicKey: PublicKey, signedData: String, signature: String): Boolean {
        val signatureBytes = Base64.decode(signature, Base64.DEFAULT)
        val sig = Signature.getInstance(SIGNATURE_ALGORITHM)
        sig.initVerify(publicKey)
        sig.update(signedData.toByteArray(Charsets.UTF_8))
        val isValid = sig.verify(signatureBytes)
        if (!isValid) {
            Log.e(TAG, "Signature verification failed")
        }
        return isValid
    }
}

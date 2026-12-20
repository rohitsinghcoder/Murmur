package com.murmur.app

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.GeneralSecurityException
import java.security.KeyStore
import javax.crypto.AEADBadTagException
import javax.crypto.BadPaddingException
import javax.crypto.Cipher
import javax.crypto.IllegalBlockSizeException
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Hardware-backed Android Keystore AES-256-GCM helper for storing API keys at rest.
 * Falls back cleanly if the Keystore is unavailable on a given ROM so settings never crash.
 */
object SecurePrefs {
    internal sealed class DecryptResult {
        data class Ok(val plain: String) : DecryptResult()
        /** Corrupt format, invalid Base64, or AEAD tag mismatch for this ciphertext. */
        data object Invalid : DecryptResult()
        /** Temporary Keystore/IPC failure; eligible for later worker retry. */
        data object TransientError : DecryptResult()
    }

    private const val PROVIDER = "AndroidKeyStore"
    private const val ALIAS = "murmur_api_key_v1"
    private const val TRANSFORMATION = "AES/GCM/NoPadding"
    private const val TAG_BITS = 128
    private const val PREFIX = "enc:v1:"

    @Volatile
    private var cachedSecretKey: SecretKey? = null

    private fun secretKey(): SecretKey {
        cachedSecretKey?.let { return it }
        synchronized(this) {
            cachedSecretKey?.let { return it }
            val ks = KeyStore.getInstance(PROVIDER).apply { load(null) }
            (ks.getKey(ALIAS, null) as? SecretKey)?.let {
                cachedSecretKey = it
                return it
            }
            val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, PROVIDER)
            gen.init(
                KeyGenParameterSpec.Builder(
                    ALIAS,
                    KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
                )
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .build()
            )
            return gen.generateKey().also { cachedSecretKey = it }
        }
    }

    /** Zero-IPC ciphertext format check used by UI/startup paths to avoid main-thread Keystore Binder calls. */
    fun hasValidCiphertextFormat(stored: String?): Boolean {
        if (stored.isNullOrEmpty() || !stored.startsWith(PREFIX)) return false
        val colon = stored.indexOf(':', PREFIX.length)
        return colon > PREFIX.length && colon < stored.length - 1
    }

    fun encrypt(plain: String): String? {
        if (plain.isEmpty()) return ""
        return try {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, secretKey())
            val iv = Base64.encodeToString(cipher.iv, Base64.NO_WRAP)
            val ct = Base64.encodeToString(cipher.doFinal(plain.toByteArray(Charsets.UTF_8)), Base64.NO_WRAP)
            "$PREFIX$iv:$ct"
        } catch (_: Throwable) {
            cachedSecretKey = null
            null
        }
    }

    internal fun decryptDetailed(stored: String): DecryptResult {
        if (stored.isEmpty()) return DecryptResult.Ok("")
        if (!hasValidCiphertextFormat(stored)) return DecryptResult.Invalid
        val parts = stored.removePrefix(PREFIX).split(':', limit = 2)
        if (parts.size != 2) return DecryptResult.Invalid
        val iv: ByteArray
        val ct: ByteArray
        try {
            iv = Base64.decode(parts[0], Base64.NO_WRAP)
            ct = Base64.decode(parts[1], Base64.NO_WRAP)
        } catch (_: IllegalArgumentException) {
            return DecryptResult.Invalid
        }
        if (iv.isEmpty() || ct.isEmpty()) return DecryptResult.Invalid
        return try {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, secretKey(), GCMParameterSpec(TAG_BITS, iv))
            DecryptResult.Ok(String(cipher.doFinal(ct), Charsets.UTF_8))
        } catch (_: AEADBadTagException) {
            DecryptResult.Invalid
        } catch (_: BadPaddingException) {
            DecryptResult.Invalid
        } catch (_: IllegalBlockSizeException) {
            DecryptResult.Invalid
        } catch (_: IllegalArgumentException) {
            DecryptResult.Invalid
        } catch (_: GeneralSecurityException) {
            // Clear cached Keystore handle so a subsequent retry re-fetches from AndroidKeyStore.
            cachedSecretKey = null
            DecryptResult.TransientError
        } catch (_: Throwable) {
            cachedSecretKey = null
            DecryptResult.TransientError
        }
    }

    fun decrypt(stored: String): String? =
        (decryptDetailed(stored) as? DecryptResult.Ok)?.plain
}

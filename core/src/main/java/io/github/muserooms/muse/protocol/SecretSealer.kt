package io.github.muserooms.muse.protocol

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyStore
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Seals the secrets [GadgetStateStore] writes (the SDK token and the pairing's device tokens)
 * and opens them again. Not part of the official SDK, which keeps them in plain files: pass one
 * to the store to keep them encrypted at rest.
 */
interface SecretSealer {
    fun seal(plain: ByteArray): ByteArray

    /**
     * Throws when [sealed] cannot be opened. Throw [AEADBadTagException], [IllegalArgumentException],
     * or a [java.security.InvalidKeyException] or [java.security.UnrecoverableKeyException] when it
     * can never be opened (made by another key, changed, or the key is gone): the store then treats
     * the secret as gone. Any other exception is taken as a failure that may pass.
     */
    fun open(sealed: ByteArray): ByteArray

    companion object {
        /** True when [e] from [open] means the data can never be opened, not a passing failure. */
        fun cannotOpen(e: Throwable): Boolean = e is AEADBadTagException || e is IllegalArgumentException ||
            e is java.security.InvalidKeyException || e is java.security.UnrecoverableKeyException
    }
}

/**
 * AES-256-GCM with a key that never leaves Android Keystore (in hardware where the device has
 * it). The key belongs to the app: other apps, and a copy of the files, cannot open the secrets.
 * Output is the 12-byte IV followed by the ciphertext and its tag.
 */
class AndroidKeystoreSealer(private val alias: String = "muse-gadget-secrets") : SecretSealer {
    @Volatile private var cached: SecretKey? = null

    private fun key(): SecretKey = cached ?: synchronized(this) {
        cached ?: run {
            val ks = KeyStore.getInstance(KEYSTORE).apply { load(null) }
            (ks.getKey(alias, null) as? SecretKey) ?: KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE).run {
                init(
                    KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                        .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                        .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                        .setKeySize(256)
                        .build(),
                )
                generateKey()
            }
        }.also { cached = it }
    }

    override fun seal(plain: ByteArray): ByteArray {
        val c = Cipher.getInstance(TRANSFORMATION)
        c.init(Cipher.ENCRYPT_MODE, key())
        return c.iv + c.doFinal(plain)
    }

    override fun open(sealed: ByteArray): ByteArray {
        require(sealed.size > IV_BYTES) { "sealed data is too short" }
        val c = Cipher.getInstance(TRANSFORMATION)
        c.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(TAG_BITS, sealed, 0, IV_BYTES))
        return c.doFinal(sealed, IV_BYTES, sealed.size - IV_BYTES)
    }

    private companion object {
        const val KEYSTORE = "AndroidKeyStore"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val IV_BYTES = 12
        const val TAG_BITS = 128
    }
}

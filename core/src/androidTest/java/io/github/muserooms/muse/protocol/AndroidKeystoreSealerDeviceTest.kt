package io.github.muserooms.muse.protocol

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import android.security.keystore.KeyInfo
import android.util.Log
import java.security.KeyStore
import javax.crypto.SecretKey
import javax.crypto.SecretKeyFactory
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AndroidKeystoreSealerDeviceTest {
    private val alias = "muse-gadget-secrets-test"

    @After fun dropKey() {
        KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.deleteEntry(alias)
    }

    @Test fun sealsAndOpensWithAKeyInKeystore() {
        val plain = "mgst_secret".toByteArray()
        val sealed = AndroidKeystoreSealer(alias).seal(plain)
        assertFalse(String(sealed, Charsets.ISO_8859_1).contains("mgst_secret"))
        // A new instance finds the same key in Keystore.
        assertArrayEquals(plain, AndroidKeystoreSealer(alias).open(sealed))
    }

    /**
     * Reports whether the device keeps the key in secure hardware (a TEE or a secure element).
     * It does not fail on a device with a software Keystore: there the sealing still stops a copy of
     * the files, but not someone with root on the device. Read the result in logcat (tag MuseKeystore).
     */
    @Test fun reportsWhereTheKeyIsKept() {
        AndroidKeystoreSealer(alias).seal("x".toByteArray())
        val key = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.getKey(alias, null) as SecretKey
        val info = SecretKeyFactory.getInstance(key.algorithm, "AndroidKeyStore").getKeySpec(key, KeyInfo::class.java) as KeyInfo
        @Suppress("DEPRECATION")
        val hardware = info.isInsideSecureHardware
        Log.i("MuseKeystore", "key inside secure hardware: $hardware")
        InstrumentationRegistry.getInstrumentation().sendStatus(0, android.os.Bundle().apply { putString("stream", "key inside secure hardware: $hardware\n") })
    }

    @Test fun refusesChangedBytes() {
        val sealed = AndroidKeystoreSealer(alias).seal("x".toByteArray())
        sealed[sealed.size - 1] = (sealed[sealed.size - 1].toInt() xor 1).toByte()
        try {
            AndroidKeystoreSealer(alias).open(sealed)
            fail("opened changed bytes")
        } catch (_: Exception) {
        }
    }

    @Test fun aStoreKeepsItsTokenSealedOnTheDevice() {
        val dir = File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir, "sealed-store-test").apply { deleteRecursively() }
        try {
            val token = "mgst_" + "a".repeat(42) + "A"
            GadgetStateStore(dir, sealer = AndroidKeystoreSealer(alias)).saveSdkToken(token)
            assertFalse(File(dir, "sdk_token").readText().contains(token))
            assertEquals(token, GadgetStateStore(dir, sealer = AndroidKeystoreSealer(alias)).loadSdkToken())
        } finally {
            dir.deleteRecursively()
        }
    }
}

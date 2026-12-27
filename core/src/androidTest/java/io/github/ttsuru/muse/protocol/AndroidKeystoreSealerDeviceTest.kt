package io.github.ttsuru.muse.protocol

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.security.KeyStore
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

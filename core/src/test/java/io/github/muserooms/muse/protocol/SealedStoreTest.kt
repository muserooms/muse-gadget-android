package io.github.muserooms.muse.protocol

import java.io.File
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SealedStoreTest {
    @get:Rule val temp = TemporaryFolder()

    /** AES-GCM with a fixed key: the same shape as AndroidKeystoreSealer, which needs a device. */
    private class TestSealer(keyByte: Int = 7) : SecretSealer {
        private val key = SecretKeySpec(ByteArray(32) { keyByte.toByte() }, "AES")
        override fun seal(plain: ByteArray): ByteArray {
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.ENCRYPT_MODE, key)
            return c.iv + c.doFinal(plain)
        }
        override fun open(sealed: ByteArray): ByteArray {
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, sealed, 0, 12))
            return c.doFinal(sealed, 12, sealed.size - 12)
        }
    }

    /** A Keystore that fails for a while: [failures] calls to seal or open throw before it works. */
    private class FlakySealer(var failures: Int) : SecretSealer {
        private val inner = TestSealer()
        private fun flake() { if (failures > 0) { failures--; throw java.security.ProviderException("keystore busy") } }
        override fun seal(plain: ByteArray): ByteArray { flake(); return inner.seal(plain) }
        override fun open(sealed: ByteArray): ByteArray { flake(); return inner.open(sealed) }
    }

    private val token = "mgst_" + "a".repeat(42) + "A"
    private val pairing = SavedPairing("access-secret", "refresh-secret", "device", "user", "", "", "", 0, "", "gadget-123456")

    private fun File.text(name: String) = File(this, name).readText()

    @Test fun secretsAreWrittenSealedAndReadBack() {
        val dir = temp.newFolder()
        GadgetStateStore(dir, sealer = TestSealer()).apply { saveSdkToken(token); saveNewPairing(pairing) }
        for (name in listOf("sdk_token", "pairing.json")) {
            val raw = dir.text(name)
            assertTrue(raw.startsWith(GadgetStateStore.SEALED_PREFIX))
            assertFalse(raw.contains("secret") || raw.contains(token))
        }
        val again = GadgetStateStore(dir, sealer = TestSealer())
        assertEquals(token, again.loadSdkToken())
        assertEquals(pairing, again.loadPairing())
    }

    @Test fun plainFilesAreSealedWhenTheStoreOpens() {
        val dir = temp.newFolder()
        GadgetStateStore(dir).apply { saveSdkToken(token); saveNewPairing(pairing) }
        assertTrue(dir.text("pairing.json").contains("refresh-secret"))
        val sealed = GadgetStateStore(dir, sealer = TestSealer())
        assertTrue(dir.text("sdk_token").startsWith(GadgetStateStore.SEALED_PREFIX))
        assertFalse(dir.text("pairing.json").contains("refresh-secret"))
        assertEquals(token, sealed.loadSdkToken())
        assertEquals(pairing, sealed.loadPairing())
    }

    @Test fun aStoreWithoutTheKeyCannotReadThemAndMayPairAgain() {
        val dir = temp.newFolder()
        GadgetStateStore(dir, sealer = TestSealer()).apply { saveSdkToken(token); saveNewPairing(pairing) }
        for (other in listOf(GadgetStateStore(dir), GadgetStateStore(dir, sealer = TestSealer(keyByte = 9)))) {
            assertNull(other.loadPairing())
            assertEquals(SavedPairingState.INVALID, other.pairingState().state)
            assertNull(other.loadSdkToken())
            other.preparePairing(force = false).let { (_, t, _) -> assertNull(t) }
        }
    }

    @Test fun aChangedFileIsNotTrusted() {
        val dir = temp.newFolder()
        GadgetStateStore(dir, sealer = TestSealer()).saveNewPairing(pairing)
        val f = File(dir, "pairing.json")
        val raw = f.readText()
        f.writeText(raw.dropLast(4) + (if (raw.last() == 'A') "BBBB" else "AAAA"))
        assertEquals(SavedPairingState.INVALID, GadgetStateStore(dir, sealer = TestSealer()).pairingState().state)
    }

    @Test fun aRotatedPairingStaysSealed() {
        val dir = temp.newFolder()
        val store = GadgetStateStore(dir, sealer = TestSealer())
        store.saveNewPairing(pairing)
        val (ok, _) = store.rotate(pairing) { TokenRefreshAnswer("new-access-secret", "new-refresh-secret", 200) }
        assertTrue(ok)
        assertFalse(dir.text("pairing.json").contains("new-refresh-secret"))
        assertEquals("new-refresh-secret", GadgetStateStore(dir, sealer = TestSealer()).loadPairing()?.refreshToken)
    }

    @Test fun aPassingKeystoreFailureIsNotTakenAsAMissingPairing() {
        val dir = temp.newFolder()
        GadgetStateStore(dir, sealer = TestSealer()).apply { saveSdkToken(token); saveNewPairing(pairing) }
        val store = GadgetStateStore(dir, sealer = FlakySealer(failures = 100))
        assertEquals(SavedPairingState.UNCLEAR, store.pairingState().state)
        assertThrows(java.security.ProviderException::class.java) { store.loadSdkToken() }
        assertThrows(AlreadyPairedException::class.java) { store.preparePairing(force = false) }
        val later = GadgetStateStore(dir, sealer = FlakySealer(failures = 0))
        assertEquals(pairing, later.loadPairing())
        assertEquals(token, later.loadSdkToken())
    }

    @Test fun aFailedSealKeepsTheEarlierOwnersPairingAndData() {
        val dir = temp.newFolder()
        val data = temp.newFolder()
        val sealer = FlakySealer(failures = 0)
        val store = GadgetStateStore(dir, ownerData = listOf(data), sealer = sealer)
        store.saveNewPairing(pairing)
        data.mkdirs()
        File(data, "scene.json").writeText("{}")
        sealer.failures = 100
        assertThrows(java.security.ProviderException::class.java) {
            store.saveNewPairing(pairing.copy(pairingId = "gadget-654321", refreshToken = "other-refresh"))
        }
        sealer.failures = 0
        assertTrue(File(data, "scene.json").isFile)
        assertEquals(pairing, store.loadPairing())
    }

    @Test fun rotatedTokensAreSavedWhenSealingFailsForAMoment() {
        val dir = temp.newFolder()
        val sealer = FlakySealer(failures = 0)
        val store = GadgetStateStore(dir, sealer = sealer)
        store.saveNewPairing(pairing)
        val (ok, _) = store.rotate(pairing) {
            sealer.failures = 2
            TokenRefreshAnswer("new-access-secret", "new-refresh-secret", 200)
        }
        assertTrue(ok)
        assertEquals("new-refresh-secret", GadgetStateStore(dir, sealer = TestSealer()).loadPairing()?.refreshToken)
    }

    @Test fun leftoverTemporaryCopiesAreRemoved() {
        val dir = temp.newFolder()
        val left = listOf(".pairing.json.1234.tmp", ".sdk_token.5678.tmp").map { File(dir, it).apply { writeText("plain secret") } }
        val other = File(dir, ".identity.json.9.tmp").apply { writeText("{}") }
        GadgetStateStore(dir, sealer = TestSealer())
        assertTrue(left.none { it.exists() })
        assertTrue(other.exists())
    }
}

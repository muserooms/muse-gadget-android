package io.github.muserooms.muse.protocol

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class OwnerDataTest {
    @get:Rule val temp = TemporaryFolder()
    private val pairing = SavedPairing("access", "refresh", "device", "user", "", "", "", 0, "", "gadget-123456")

    private class Owned(root: File) {
        val folder = File(root, "room").apply { mkdirs(); resolve("scene.png").writeText("x") }
        val file = File(root, "notices.json").apply { writeText("{}") }
        var gone = 0
        fun present() = folder.exists() || file.exists()
        fun refill() {
            folder.mkdirs()
            folder.resolve("scene.png").writeText("x")
            file.writeText("{}")
        }
    }

    private fun store(root: File, owned: Owned) =
        GadgetStateStore(File(root, "musegadget"), listOf(owned.folder, owned.file)) { owned.gone++ }

    @Test fun everyWayThePairingGoesWipesTheOwnersThings() {
        val root = temp.newFolder()
        val owned = Owned(root)
        val store = store(root, owned)

        store.saveNewPairing(pairing)
        assertFalse("a new pairing starts without the earlier owner's things", owned.present())
        assertEquals(1, owned.gone)

        owned.refill()
        store.loadPairing()
        store.markRejected(SavedPairing("a", "b", "device", "other", "", "", "", 0, "", "gadget-123456", pairingId = "other"))
        assertTrue("reads and unrelated marks keep them", owned.present())

        store.unpair()
        assertFalse(owned.present())
        assertEquals(2, owned.gone)

        owned.refill()
        store.saveNewPairing(pairing)
        owned.refill()
        assertTrue(store.reject(pairing))
        assertFalse(owned.present())
        assertEquals(4, owned.gone)

        // The store's own identity and SDK token survive.
        assertTrue(File(root, "musegadget").isDirectory)
    }

    @Test fun aRejectionOfAnotherPairingKeepsTheCurrentOwnersThings() {
        val root = temp.newFolder()
        val owned = Owned(root)
        val store = store(root, owned)
        store.saveNewPairing(pairing)
        owned.refill()
        assertFalse(store.reject(pairing.copy(pairingId = "older")))
        assertTrue(owned.present())
    }

    @Test fun aFailingCallbackDoesNotStopTheUnpair() {
        val root = temp.newFolder()
        val store = GadgetStateStore(File(root, "musegadget"), emptyList()) { error("app bug") }
        store.saveNewPairing(pairing)
        store.unpair()
        assertNull(store.loadPairing())
    }

    @Test fun ownerDataCannotHoldTheStore() {
        val root = temp.newFolder()
        assertThrows(IllegalArgumentException::class.java) {
            GadgetStateStore(File(root, "musegadget"), listOf(root))
        }
        assertThrows(IllegalArgumentException::class.java) {
            GadgetStateStore(File(root, "musegadget"), listOf(File(root, "musegadget")))
        }
    }
}

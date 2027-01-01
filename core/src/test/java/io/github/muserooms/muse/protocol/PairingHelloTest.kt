package io.github.muserooms.muse.protocol

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** The first message of the phone that sets this device up: only one this device can answer safely starts a pairing. */
class PairingHelloTest {
    private val session = PairingSession("gadget-000001", "hatch-link:02:00:00:00:00:01", "02:00:00:00:00:01", "1.0.0", sdkToken = null)
    private val pub = PairingV5.encodeUncompressedP256PublicKey(PairingV5.generateP256KeyPair().public)

    private fun hello(change: JSONObject.() -> Unit = {}) = JSONObject()
        .put("action", "pairing_client_hello")
        .put("version", PairingV5.PAIRING_VERSION)
        .put("pairing_auth", PairingV5.AUTH_COMMUNITY)
        .put("pairing_policy", PairingV5.POLICY_APP)
        .put("mobile_pub", PairingV5.b64UrlEncode(pub))
        .put("mobile_nonce", PairingV5.b64UrlEncode(ByteArray(PairingV5.NONCE_BYTES)))
        .apply(change)

    private fun assertRefused(what: String, change: JSONObject.() -> Unit) {
        val error = assertThrows(what, PairingException::class.java) { session.handleHello(hello(change)) }
        assertEquals(what, PairingV5.ERROR_INVALID_HELLO, error.message)
    }

    /** Keys are agreed on, so the device could write in secret now. */
    private fun started() = session.encryptJson("{}") != null

    @Test fun aProperHelloStartsAPairing() {
        assertFalse(started())
        assertEquals("pairing_ready", session.handleHello(hello()).getString("type"))
        assertTrue(started())
    }

    @Test fun anotherKindOfPairingIsRefused() {
        assertRefused("an older version") { put("version", PairingV5.PAIRING_VERSION - 1) }
        assertRefused("no version") { remove("version") }
        assertRefused("a version that is no number") { put("version", "${PairingV5.PAIRING_VERSION}") }
        assertRefused("a yes for a version") { put("version", true) }
        assertRefused("another way to sign in") { put("pairing_auth", "other") }
        assertRefused("another policy") { put("pairing_policy", "other") }
        assertFalse(started())
    }

    @Test fun aKeyThatCannotBeUsedIsRefused() {
        fun key(change: ByteArray.() -> ByteArray) = PairingV5.b64UrlEncode(pub.copyOf().change())
        assertRefused("no key") { remove("mobile_pub") }
        assertRefused("not a key at all") { put("mobile_pub", "???") }
        assertRefused("one too short") { put("mobile_pub", key { copyOf(64) }) }
        assertRefused("one of another form") { put("mobile_pub", key { also { it[0] = 2 } }) }
        // Worked out with such a point, the secret would say something about the device's own key.
        assertRefused("a point that is not on the curve") { put("mobile_pub", key { also { it[64] = (it[64] + 1).toByte() } }) }
        assertRefused("no nonce") { remove("mobile_nonce") }
        for (size in listOf(0, PairingV5.NONCE_BYTES - 1, PairingV5.NONCE_BYTES + 1)) {
            assertRefused("a nonce of $size bytes") { put("mobile_nonce", PairingV5.b64UrlEncode(ByteArray(size))) }
        }
        assertFalse(started())
    }

    @Test fun aBadKeyEndsThePairingBefore() {
        session.handleHello(hello())
        assertTrue(started())
        assertRefused("no key") { remove("mobile_pub") }
        assertFalse(started())
    }
}

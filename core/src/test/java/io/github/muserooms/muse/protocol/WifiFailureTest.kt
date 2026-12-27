package io.github.muserooms.muse.protocol

import java.security.MessageDigest
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Test

/**
 * The phone's side of BLE pairing v5, driven against a real [BleSetupController]: hello, the encrypted
 * client_finished, then provision_v2. Every status the device sends back is decrypted and checked.
 */
class WifiFailureTest {
    private class Phone {
        private val keys = PairingV5.keyPairFromScalar(ByteArray(32).also { it[31] = 7 })
        private val nonce = ByteArray(16) { (it + 1).toByte() }
        private var rxKey = ByteArray(0)
        private var txKey = ByteArray(0)
        private var session = ""
        private var txCounter = 0L
        private var rxCounter = 0L

        fun hello(): JSONObject = JSONObject()
            .put("action", "pairing_client_hello")
            .put("version", 5)
            .put("pairing_auth", "none")
            .put("pairing_policy", "confirm_app")
            .put("mobile_pub", PairingV5.b64UrlEncode(PairingV5.encodeUncompressedP256PublicKey(keys.public)))
            .put("mobile_nonce", PairingV5.b64UrlEncode(nonce))

        fun ready(answer: JSONObject) {
            val devicePub = PairingV5.b64UrlDecode(answer.getString("device_pub"))
            val deviceNonce = PairingV5.b64UrlDecode(answer.getString("device_nonce"))
            val transcriptHash = PairingV5.b64UrlDecode(answer.getString("transcript_hash"))
            val secret = PairingV5.computeP256Ecdh(keys.private, devicePub)
            val derived = PairingV5.deriveSessionKeys(secret, nonce, deviceNonce, transcriptHash)
            txKey = derived.mobileTxKey
            rxKey = derived.mobileRxKey
            session = answer.getString("session_id")
            assertEquals(PairingV5.b64UrlEncode(derived.sessionId), session)
            assertEquals(MessageDigest.getInstance("SHA-256").digestLength, transcriptHash.size)
        }

        fun seal(message: JSONObject): JSONObject {
            val counter = txCounter++
            val (ct, tag) = PairingV5.aesGcmEncrypt(
                txKey,
                PairingV5.recordNonce(PairingV5.DIRECTION_TO_DEVICE, counter),
                message.toString().toByteArray(),
                PairingV5.recordAad(session, PairingV5.DIRECTION_TO_DEVICE, counter),
            )
            return JSONObject()
                .put("action", "pairing_encrypted")
                .put("session_id", session)
                .put("counter", counter.toString())
                .put("ciphertext", PairingV5.b64UrlEncode(ct))
                .put("tag", PairingV5.b64UrlEncode(tag))
        }

        fun open(envelope: JSONObject): JSONObject {
            assertEquals("pairing_encrypted", envelope.getString("type"))
            val counter = envelope.getString("counter").toLong()
            assertEquals(rxCounter++, counter)
            val plain = PairingV5.aesGcmDecrypt(
                rxKey,
                PairingV5.recordNonce(PairingV5.DIRECTION_FROM_DEVICE, counter),
                PairingV5.b64UrlDecode(envelope.getString("ciphertext")),
                PairingV5.b64UrlDecode(envelope.getString("tag")),
                PairingV5.recordAad(session, PairingV5.DIRECTION_FROM_DEVICE, counter),
            )
            return JSONObject(plain.decodeToString())
        }
    }

    private class Run(mode: ProvisioningMode, wifi: WifiSetup?, online: Boolean = true) {
        val sent = LinkedBlockingQueue<JSONObject>()
        val phone = Phone()
        private val transport = object : BleSetupTransport {
            override fun mtu() = 185
            override fun sendPackets(packets: List<ByteArray>) {
                val assembler = BleFraming.ChunkAssembler()
                packets.mapNotNull { assembler.feed(it) }.forEach { sent.add(JSONObject(it.decodeToString())) }
            }
            override fun disconnect(delayMs: Long) = Unit
        }
        private val network = object : BleSetupNetwork {
            override fun isOnlineNow() = online
            override fun cachedOnline() = online
            override fun currentSsid(): String? = null
        }
        val controller = BleSetupController(
            PairingSession("gadget-000001", "hatch-link:02:00:00:00:00:01", "02:00:00:00:00:01", "1.0.0", sdkToken = null),
            GadgetIdentity("02:00:00:00:00:01"), "1.0.0", transport, network,
            mode = mode,
            wifiSetup = wifi,
            provision = { _, commit -> commit { true } },
            onComplete = {},
        )

        fun write(message: JSONObject) = BleFraming.encodeChunks(message.toString().toByteArray(), 185).forEach(controller::onWrite)
        fun next(): JSONObject = sent.poll(5, TimeUnit.SECONDS).also { assertNotNull("no answer from the device", it) }!!

        /** Pairs, confirms, and sends provision_v2; returns the decrypted statuses until a final one. */
        fun provision(command: JSONObject): List<JSONObject> {
            write(phone.hello())
            phone.ready(next())
            write(phone.seal(JSONObject().put("action", "pairing_client_finished")))
            assertEquals("pairing_confirmed", phone.open(next()).getString("status"))
            write(phone.seal(command.put("action", "provision_v2")))
            val statuses = mutableListOf<JSONObject>()
            while (true) {
                val status = phone.open(next())
                statuses += status
                if (status.getString("status") !in setOf("wifi_connecting", "wifi_connected")) return statuses
            }
        }
    }

    private fun credentials(ssid: String, password: String, auth: String? = null) = JSONObject()
        .put("ssid", ssid)
        .put("password", password)
        .put("access_token", "synthetic-access")
        .put("refresh_token", "synthetic-refresh")
        .put("token_type", "device")
        .apply { if (auth != null) put("auth", auth) }

    @Test fun aWrongPasswordIsReportedAsTheReason() {
        val wifi = object : WifiSetup {
            override fun connect(ssid: String, password: String, auth: String?) = false
            override fun failureReason() = WifiFailure.WRONG_PASSWORD
        }
        val run = Run(ProvisioningMode.CONFIGURE_WIFI, wifi)
        try {
            val last = run.provision(credentials("test network", "nope", "psk")).last()
            assertEquals("wifi_failed", last.getString("status"))
            assertEquals("wrong_password", last.getString("reason"))
        } finally {
            run.controller.close()
        }
    }

    @Test fun aMismatchedSecurityIsUnsupportedWithoutTryingToJoin() {
        var tried = false
        val run = Run(ProvisioningMode.CONFIGURE_WIFI, WifiSetup { _, _, _ -> tried = true; true })
        try {
            // "open" with a password can never join.
            val last = run.provision(credentials("test network", "secret", "open")).last()
            assertEquals("wifi_failed", last.getString("status"))
            assertEquals("unsupported_security", last.getString("reason"))
            assertFalse(tried)
        } finally {
            run.controller.close()
        }
    }

    @Test fun aJoinedNetworkWithoutMuseIsMuseUnreachable() {
        val run = Run(ProvisioningMode.CONFIGURE_WIFI, WifiSetup { _, _, _ -> true }, online = false)
        try {
            val last = run.provision(credentials("captive portal", "secret", "psk")).last()
            assertEquals("wifi_failed", last.getString("status"))
            assertEquals("muse_unreachable", last.getString("reason"))
        } finally {
            run.controller.close()
        }
    }

    @Test fun anUnknownFailureCarriesNoReason() {
        val run = Run(ProvisioningMode.CONFIGURE_WIFI, WifiSetup { _, _, _ -> false })
        try {
            val last = run.provision(credentials("test network", "secret", "psk")).last()
            assertEquals("wifi_failed", last.getString("status"))
            assertFalse(last.has("reason"))
        } finally {
            run.controller.close()
        }
    }
}

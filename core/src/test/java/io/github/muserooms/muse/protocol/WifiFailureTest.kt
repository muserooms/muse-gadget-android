package io.github.muserooms.muse.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/** What the Muse app is told when the network cannot be joined. */
class WifiFailureTest {
    @Test fun aWrongPasswordIsReportedAsTheReason() {
        val wifi = object : WifiSetup {
            override fun connect(ssid: String, password: String, auth: String?) = false
            override fun failureReason() = WifiFailure.WRONG_PASSWORD
        }
        val run = SetupRun(ProvisioningMode.CONFIGURE_WIFI, wifi)
        try {
            val last = run.provision(credentials("test network", "nope", "psk")).last()
            assertEquals("wifi_failed", last.getString("status"))
            assertEquals("wrong_password", last.getString("reason"))
        } finally {
            run.close()
        }
    }

    @Test fun aMismatchedSecurityIsUnsupportedWithoutTryingToJoin() {
        var tried = false
        val run = SetupRun(ProvisioningMode.CONFIGURE_WIFI, WifiSetup { _, _, _ -> tried = true; true })
        try {
            // "open" with a password can never join.
            val last = run.provision(credentials("test network", "secret", "open")).last()
            assertEquals("wifi_failed", last.getString("status"))
            assertEquals("unsupported_security", last.getString("reason"))
            assertFalse(tried)
        } finally {
            run.close()
        }
    }

    @Test fun aJoinedNetworkWithoutMuseIsMuseUnreachable() {
        val run = SetupRun(ProvisioningMode.CONFIGURE_WIFI, WifiSetup { _, _, _ -> true }, online = false)
        try {
            val last = run.provision(credentials("captive portal", "secret", "psk")).last()
            assertEquals("wifi_failed", last.getString("status"))
            assertEquals("muse_unreachable", last.getString("reason"))
        } finally {
            run.close()
        }
    }

    @Test fun anUnknownFailureCarriesNoReason() {
        val run = SetupRun(ProvisioningMode.CONFIGURE_WIFI, WifiSetup { _, _, _ -> false })
        try {
            val last = run.provision(credentials("test network", "secret", "psk")).last()
            assertEquals("wifi_failed", last.getString("status"))
            assertFalse(last.has("reason"))
        } finally {
            run.close()
        }
    }
}

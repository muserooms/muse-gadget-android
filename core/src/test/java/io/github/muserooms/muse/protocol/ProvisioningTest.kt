package io.github.muserooms.muse.protocol

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** From the tokens the Muse app sends over BLE to a paired device, and what stops it on the way. */
class ProvisioningTest {
    private fun tokens() = credentials("", "")
    private fun statuses(answers: List<JSONObject>) = answers.map { it.getString("status") }

    @Test fun theConnectionInUseIsCheckedAndThenTheTokensAreSaved() {
        var saved: BleProvisionCredentials? = null
        SetupRun(ProvisioningMode.CURRENT_CONNECTION, save = { c, commit -> commit { saved = c; true } }).use { run ->
            val sent = credentials("Use current connection", "").put("username", "sample").put("preferred_vm_id", "vm-1")
            assertEquals(listOf("wifi_connecting", "wifi_connected", "auth_ok"), statuses(run.provision(sent)))
            assertTrue(run.done.await(5, TimeUnit.SECONDS))
            assertEquals(BleProvisionCredentials("synthetic-access", "synthetic-refresh", "sample", "", "", "", "vm-1", tokenOnly = false), saved)
            assertFalse(run.hungUp)
        }
    }

    @Test fun withTokensOnlyNobodyAsksForANetwork() {
        SetupRun(ProvisioningMode.TOKENS_ONLY, online = false).use { run ->
            assertEquals(listOf("auth_ok"), statuses(run.provision(tokens())))
        }
        SetupRun(ProvisioningMode.TOKENS_ONLY).use { run ->
            assertEquals(listOf("error_missing_credentials"), statuses(run.provision(credentials("home", "secret"))))
        }
    }

    @Test fun withoutANetworkNothingIsSaved() {
        SetupRun(ProvisioningMode.CURRENT_CONNECTION, online = false, save = { _, _ -> error("saved") }).use { run ->
            val answers = run.provision(tokens())
            assertEquals(listOf("wifi_connecting", "wifi_failed"), statuses(answers))
            assertFalse("only a network the app chose has a reason", answers.last().has("reason"))
        }
    }

    @Test fun whatIsMissingOrPointsElsewhereIsRefused() {
        val wrong = mapOf(
            tokens().put("access_token", " ") to "error_missing_credentials",
            tokens().apply { remove("refresh_token") } to "error_missing_credentials",
            tokens().put("token_type", "user") to "error_missing_credentials",
            tokens().put("api_url", "https://example.com") to "error_invalid_host",
            tokens().put("api_url_v2", "https://example.com") to "error_invalid_host",
            tokens().put("noise_host", "example.com") to "error_invalid_host",
        )
        for ((command, status) in wrong) SetupRun(ProvisioningMode.CURRENT_CONNECTION, save = { _, _ -> error("saved") }).use { run ->
            assertEquals("$command", listOf(status), statuses(run.provision(command)))
        }
        SetupRun(ProvisioningMode.CONFIGURE_WIFI, WifiSetup { _, _, _ -> error("joined") }).use { run ->
            assertEquals("no network to join", listOf("error_missing_credentials"), statuses(run.provision(tokens())))
        }
    }

    @Test fun aVmIdThatCannotBeOneIsLeftOut() {
        for (id in listOf("with space", "v".repeat(65), "名前")) {
            var saved: BleProvisionCredentials? = null
            SetupRun(ProvisioningMode.TOKENS_ONLY, save = { c, commit -> commit { saved = c; true } }).use { run ->
                assertEquals(listOf("auth_ok"), statuses(run.provision(tokens().put("preferred_vm_id", id))))
            }
            assertEquals("", saved?.preferredVmId)
        }
    }

    @Test fun tokensBeforeThePhoneConfirmedAreRefused() {
        SetupRun(ProvisioningMode.TOKENS_ONLY, save = { _, _ -> error("saved") }).use { run ->
            run.greet()
            run.send(tokens())
            assertEquals("error_pairing_confirm_required", run.phone.open(run.next()).getString("status"))
        }
    }

    @Test fun oneAtATime() {
        val begun = CountDownLatch(1)
        val goOn = CountDownLatch(1)
        SetupRun(ProvisioningMode.TOKENS_ONLY, save = { _, commit -> begun.countDown(); goOn.await(5, TimeUnit.SECONDS); commit { true } }).use { run ->
            run.greet()
            run.confirm()
            run.send(tokens())
            assertTrue(begun.await(5, TimeUnit.SECONDS))
            run.send(tokens())
            assertEquals("error_operation_in_progress", run.phone.open(run.next()).getString("status"))
            goOn.countDown()
            assertEquals("auth_ok", run.phone.open(run.next()).getString("status"))
        }
    }

    @Test fun afterAFailureTheAppMayTryAgain() {
        SetupRun(ProvisioningMode.CURRENT_CONNECTION, online = false).use { run ->
            assertEquals("wifi_failed", statuses(run.provision(tokens())).last())
            // The app hears of the failure a moment before the device is free again.
            val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            var second = statuses(run.answersTo(tokens()))
            while (second == listOf("error_operation_in_progress") && System.nanoTime() < until) second = statuses(run.answersTo(tokens()))
            assertEquals(listOf("wifi_connecting", "wifi_failed"), second)
        }
    }

    @Test fun whatMuseRefusesIsToldAndThePhoneIsLetGo() {
        SetupRun(ProvisioningMode.TOKENS_ONLY, save = { _, _ -> throw ProvisionFailedException("auth_failed") }).use { run ->
            assertEquals(listOf("auth_failed"), statuses(run.provision(tokens())))
            val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (!run.hungUp && System.nanoTime() < until) Thread.sleep(5)
            assertTrue(run.hungUp)
            assertEquals("the setup is not over", 1L, run.done.count)
        }
    }

    @Test fun aNetworkThatThrowsIsAFailureWithoutAReason() {
        SetupRun(ProvisioningMode.CONFIGURE_WIFI, WifiSetup { _, _, _ -> error("no Wi-Fi") }).use { run ->
            val last = run.provision(credentials("test network", "secret", "psk")).last()
            assertEquals("wifi_failed", last.getString("status"))
            assertNull(last.opt("reason"))
        }
    }
}

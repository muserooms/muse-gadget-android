package io.github.muserooms.muse.protocol

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException

class CrashReportsTest {
    @get:Rule val temp = TemporaryFolder()
    private val pairing = SavedPairing("access", "refresh", "device", "user", "", "", "", 0, "", "gadget-123456")

    @Test fun crashIsRedactedAndClearsOnlyAfterSuccessfulSend() = runBlocking {
        val dir = temp.newFolder()
        val store = GadgetStateStore(dir)
        store.saveNewPairing(pairing)
        try {
            store.crashReports.trackService { error("private detail") }
        } catch (_: IllegalStateException) {}
        assertFalse(dir.resolve("error_report.json").readText().contains("private detail"))
        val reports = GadgetStateStore(dir).crashReports
        try {
            reports.sendPending { throw IOException() }
        } catch (_: IOException) {}
        reports.recordCrash()
        var calls = 0
        reports.sendPending {
            calls++
            assertEquals("link.error_report", it.getString("method"))
            assertEquals(2, it.getJSONObject("report").getInt("consecutive_count"))
            assertTrue(it.toString().toByteArray().size < 512)
            reports.recordCrash()
        }
        reports.sendPending { calls++; assertEquals(3, it.getJSONObject("report").getInt("consecutive_count")) }
        reports.sendPending { fail() }
        assertEquals(2, calls)
        reports.recordNormalExit()
        reports.recordCrash()
        reports.sendPending { assertEquals(1, it.getJSONObject("report").getInt("consecutive_count")) }
    }

    @Test fun unpairAndReplacementClearPendingCrash() = runBlocking {
        val store = GadgetStateStore(temp.newFolder())
        store.saveNewPairing(pairing)
        store.crashReports.recordCrash()
        store.saveNewPairing(pairing)
        store.crashReports.sendPending { fail() }
        store.crashReports.recordCrash()
        store.unpair()
        store.crashReports.sendPending { fail() }
    }

    @Test fun previousServiceNeedsSameBootBeforeReportingUncleanExit() = runBlocking {
        for (boot in listOf("old", "current", null)) {
            val store = GadgetStateStore(temp.newFolder())
            store.saveNewPairing(pairing)
            store.dir.resolve("error_report.json").writeText(
                """{"run":"interrupted","boot":"current","count":1,"version":"0.1"}"""
            )
            var sent = 0
            store.crashReports.trackService(boot) {
                store.crashReports.sendPending {
                    val report = it.getJSONObject("report")
                    assertEquals("unclean_exit", report.getString("reason"))
                    assertEquals(2, report.getInt("consecutive_count"))
                    assertEquals("0.1", report.getString("version"))
                    assertFalse(report.has("boot"))
                    sent++
                }
            }
            assertEquals(if (boot == "current") 1 else 0, sent)
            store.crashReports.trackService(boot) { store.crashReports.sendPending { fail() } }
        }
    }

    @Test fun ownerChangeDuringRunDoesNotReportOldFaultOnNewPairing() = runBlocking {
        val store = GadgetStateStore(temp.newFolder())
        store.saveNewPairing(pairing)
        val reports = store.crashReports
        runCatching {
            reports.trackService("boot") {
                store.saveNewPairing(pairing.copy(pairingId = "new"))
                error("private")
            }
        }
        reports.sendPending { fail() }
        runCatching { reports.trackService("boot") { throw kotlinx.coroutines.CancellationException() } }
        reports.trackService("boot") { reports.sendPending { fail() } }
    }

    private class Intentionally_Very_Long_Exception_Name_That_Goes_Past_The_Limit : RuntimeException("private")

    @Test fun faultCauseIsPrintableAsciiWithinTheLimit() = runBlocking {
        val store = GadgetStateStore(temp.newFolder())
        store.saveNewPairing(pairing)
        val run = store.crashReports.watchRun("boot")
        run.fail(Intentionally_Very_Long_Exception_Name_That_Goes_Past_The_Limit())
        run.close()
        store.crashReports.sendPending {
            val report = it.getJSONObject("report")
            val cause = report.getJSONObject("fault").getString("cause")
            assertEquals(CrashReports.MAX_CAUSE_CHARS, cause.length)
            assertTrue(cause.all { c -> c in ' '..'~' })
            assertTrue(report.getString("version").length <= CrashReports.MAX_VERSION_CHARS)
            assertTrue(report.getLong("uptime_seconds") >= 0)
            assertFalse(it.toString().contains("private"))
        }
        assertEquals("a b", CrashReports.printable("a\u0000b", 47))
        assertNull(CrashReports.printable("\u3042", 47))
    }

    @Test fun startedRunClosesNormallyAndHoldsTheLeaseUntilThen() = runBlocking {
        val store = GadgetStateStore(temp.newFolder())
        store.saveNewPairing(pairing)
        val run = store.crashReports.watchRun("boot")
        assertThrows(IllegalStateException::class.java) { store.crashReports.watchRun("boot") }
        run.close()
        run.fail(IllegalStateException())
        store.crashReports.sendPending { fail() }
        store.crashReports.watchRun("boot").close()
        store.crashReports.sendPending { fail() }
    }

    @Test fun unfinishedRunOnTheSameBootIsReportedByTheNext() = runBlocking {
        val dir = temp.newFolder()
        val store = GadgetStateStore(dir)
        store.saveNewPairing(pairing)
        val killed = store.crashReports.watchRun("boot")
        // The process dies here: the lease goes with it, the marker stays.
        killed.javaClass.getDeclaredField("lease").apply { isAccessible = true }
            .let { (it.get(killed) as java.nio.channels.FileLock).release() }
        val next = GadgetStateStore(dir).crashReports
        next.watchRun("boot").use {
            var reason: String? = null
            next.sendPending { reason = it.getJSONObject("report").getString("reason") }
            assertEquals("unclean_exit", reason)
        }
    }

    @Test fun uncaughtHandlerRecordsTheActiveRunAndPassesTheErrorOn() = runBlocking {
        val store = GadgetStateStore(temp.newFolder())
        store.saveNewPairing(pairing)
        val before = Thread.getDefaultUncaughtExceptionHandler()
        var passed: Throwable? = null
        try {
            Thread.setDefaultUncaughtExceptionHandler { _, e -> passed = e }
            store.crashReports.installUncaughtHandler()
            store.crashReports.watchRun("boot")
            val error = IllegalStateException("private")
            Thread { throw error }.apply { start(); join() }
            assertSame(error, passed)
            var cause: String? = null
            store.crashReports.sendPending { cause = it.getJSONObject("report").getJSONObject("fault").getString("cause") }
            assertEquals("IllegalStateException", cause)
        } finally {
            Thread.setDefaultUncaughtExceptionHandler(before)
        }
    }
}

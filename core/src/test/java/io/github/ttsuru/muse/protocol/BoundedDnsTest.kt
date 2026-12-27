package io.github.ttsuru.muse.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.net.UnknownHostException
import java.util.concurrent.CountDownLatch

class BoundedDnsTest {
    @Test fun aQuickLookupPassesThrough() {
        val addr = InetAddress.getByAddress("example.test", byteArrayOf(10, 0, 0, 1))
        assertEquals(listOf(addr), BoundedDns(1_000L) { listOf(addr) }.lookup("example.test"))
    }

    @Test fun aHangingLookupGivesUpInTime() {
        val never = CountDownLatch(1)
        val dns = BoundedDns(200L) { never.await(); emptyList() }
        val started = System.nanoTime()
        assertThrows(UnknownHostException::class.java) { dns.lookup("slow.test") }
        val tookMs = (System.nanoTime() - started) / 1_000_000
        assertTrue("took $tookMs ms", tookMs in 150L..2_000L)
        never.countDown()
    }

    @Test fun aSlowLookupFallsBackToTheLastAddresses() {
        val addr = InetAddress.getByAddress("muse.test", byteArrayOf(10, 0, 0, 2))
        var slow = false
        val never = CountDownLatch(1)
        val dns = BoundedDns(200L) { if (slow) { never.await(); emptyList() } else listOf(addr) }
        assertEquals(listOf(addr), dns.lookup("muse.test"))
        slow = true
        assertEquals(listOf(addr), dns.lookup("muse.test"))
        assertThrows(UnknownHostException::class.java) { dns.lookup("other.test") }
        never.countDown()
    }

    @Test fun aFailedLookupFallsBackToo() {
        val addr = InetAddress.getByAddress("muse.test", byteArrayOf(10, 0, 0, 3))
        var fail = false
        val dns = BoundedDns(1_000L) { if (fail) throw UnknownHostException("down") else listOf(addr) }
        dns.lookup("muse.test")
        fail = true
        assertEquals(listOf(addr), dns.lookup("muse.test"))
    }

    @Test fun aFailedLookupStaysAnUnknownHost() {
        val dns = BoundedDns(1_000L) { throw UnknownHostException("nope") }
        val e = assertThrows(UnknownHostException::class.java) { dns.lookup("bad.test") }
        assertEquals("nope", e.message)
    }

    @Test fun theSharedClientUsesIt() {
        assertTrue(MuseApi.httpClient.dns is BoundedDns)
    }
}

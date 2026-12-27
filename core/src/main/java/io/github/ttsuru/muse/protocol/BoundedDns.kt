package io.github.ttsuru.muse.protocol

import okhttp3.Dns
import java.net.InetAddress
import java.net.UnknownHostException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.ThreadFactory
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * A name lookup that gives up after [timeoutMs]. The system lookup cannot be interrupted and
 * OkHttp's timeouts do not cover it: with a first DNS server that does not answer, Android waits
 * on it again for each lookup, up to minutes. When a lookup takes too long or fails, the last
 * addresses found for the host are used, so a call still starts; only a host never found fails.
 * The slow lookup goes on in the background and refreshes those addresses when it ends.
 */
class BoundedDns(
    private val timeoutMs: Long = 10_000L,
    private val lookup: (String) -> List<InetAddress> = { Dns.SYSTEM.lookup(it) },
) : Dns {
    private val pool = Executors.newCachedThreadPool(ThreadFactory { r ->
        Thread(r, "muse-dns").apply { isDaemon = true }
    })
    private val lastFound = ConcurrentHashMap<String, List<InetAddress>>()

    override fun lookup(hostname: String): List<InetAddress> {
        val task = pool.submit<List<InetAddress>> {
            lookup.invoke(hostname).also { if (it.isNotEmpty()) lastFound[hostname] = it }
        }
        return try {
            task.get(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (_: TimeoutException) {
            lastFound[hostname] ?: throw UnknownHostException("Name lookup for $hostname took longer than $timeoutMs ms")
        } catch (e: ExecutionException) {
            lastFound[hostname] ?: throw ((e.cause as? UnknownHostException) ?: UnknownHostException(e.cause?.message ?: hostname))
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            throw UnknownHostException("Name lookup for $hostname was interrupted")
        }
    }
}

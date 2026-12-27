package io.github.ttsuru.muse.protocol

import okhttp3.Dns
import java.net.InetAddress
import java.net.UnknownHostException
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.ThreadFactory
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * A name lookup that gives up after [timeoutMs]. The system lookup cannot be interrupted and
 * OkHttp's timeouts do not cover it, so right after boot or a network change a call could wait
 * on it for minutes. The lookup goes on in the background; the caller gets UnknownHostException.
 */
class BoundedDns(
    private val timeoutMs: Long = 5_000L,
    private val lookup: (String) -> List<InetAddress> = { Dns.SYSTEM.lookup(it) },
) : Dns {
    private val pool = Executors.newCachedThreadPool(ThreadFactory { r ->
        Thread(r, "muse-dns").apply { isDaemon = true }
    })

    override fun lookup(hostname: String): List<InetAddress> {
        val task = pool.submit<List<InetAddress>> { lookup.invoke(hostname) }
        return try {
            task.get(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (_: TimeoutException) {
            task.cancel(true)
            throw UnknownHostException("Name lookup for $hostname took longer than $timeoutMs ms")
        } catch (e: ExecutionException) {
            throw (e.cause as? UnknownHostException) ?: UnknownHostException(e.cause?.message ?: hostname)
        } catch (_: InterruptedException) {
            task.cancel(true)
            Thread.currentThread().interrupt()
            throw UnknownHostException("Name lookup for $hostname was interrupted")
        }
    }
}

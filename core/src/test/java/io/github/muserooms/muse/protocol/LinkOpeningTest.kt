package io.github.muserooms.muse.protocol

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch

/** What a link does with the answer to its first request, before any encryption. */
class LinkOpeningTest {
    private val asked = CopyOnWriteArrayList<String>()
    private val tokens = CopyOnWriteArrayList<String?>()
    private var owned = true

    /** Runs a link whose requests get [answer]: an HTTP status, and where to go instead. */
    private fun run(timeoutMs: Long = 20_000, answer: (request: Int) -> Pair<Int, String?>): LinkOutcome = runBlocking {
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            asked += chain.request().url.encodedPath
            tokens += chain.request().header("Authorization")
            val (status, location) = answer(asked.size)
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(status).message("synthetic")
                .apply { location?.let { header("Location", it) } }.body("".toResponseBody(null)).build()
        }.build()
        LinkSession("localhost", "vm", "synthetic", DeviceDescription("gadget-112233", "Test", "1", guide = "Test"),
            ownerGuard = { owned }, httpClient = client, handshakeTimeoutMs = timeoutMs).run(CompletableDeferred())
    }

    @Test fun eachRefusalHasItsOutcome() {
        val outcomes = listOf(401, 403, 502, 503, 504, 404, 500, 200).associateWith { status -> run { status to null } }
        assertEquals(mapOf(
            401 to LinkOutcome.AUTH_REJECTED, 403 to LinkOutcome.FORBIDDEN,
            502 to LinkOutcome.UNREACHABLE, 503 to LinkOutcome.UNREACHABLE, 504 to LinkOutcome.UNREACHABLE,
            404 to LinkOutcome.CLOSED, 500 to LinkOutcome.CLOSED, 200 to LinkOutcome.CLOSED,
        ), outcomes)
    }

    @Test fun aRedirectOnTheSameHostIsFollowedWithTheToken() {
        assertEquals(LinkOutcome.FORBIDDEN, run { n -> if (n == 1) 307 to "/elsewhere" else 403 to null })
        assertEquals(listOf("/v1/noise", "/elsewhere"), asked)
        assertEquals(listOf("Bearer synthetic", "Bearer synthetic"), tokens)
    }

    @Test fun theTokenGoesToNoOtherHost() {
        assertEquals(LinkOutcome.CLOSED, run { 302 to "https://elsewhere.test/v1/noise" })
        assertEquals(LinkOutcome.CLOSED, run { 302 to "//elsewhere.test/v1/noise" })
        assertEquals(listOf("/v1/noise", "/v1/noise"), asked)
    }

    @Test fun redirectsInACircleEnd() {
        assertEquals(LinkOutcome.CLOSED, run { 302 to "/v1/noise" })
        assertEquals(1 + MuseApi.MAX_REDIRECTS, asked.size)
    }

    @Test fun aDeviceThatChangedItsOwnerMeanwhileAsksNoMore() {
        assertEquals(LinkOutcome.CLOSED, run { owned = false; 307 to "/elsewhere" })
        assertEquals(1, asked.size)
    }

    @Test fun noConnectionOrNoAnswerInTimeClosesTheLink() {
        assertEquals(LinkOutcome.CLOSED, run { throw IOException("synthetic: no route") })
        val late = CountDownLatch(1)
        try {
            assertEquals(LinkOutcome.CLOSED, run(timeoutMs = 50) { late.await(); 401 to null })
        } finally {
            late.countDown()
        }
    }
}

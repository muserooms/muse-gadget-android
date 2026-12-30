package io.github.muserooms.muse.protocol

import kotlinx.coroutines.*
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.WebSocket
import okio.ByteString
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

class LinkLifecycleTest {
    private class Socket : WebSocket {
        var sends = 0
        var onSend: (Int) -> Unit = {}
        var rejectAt = Int.MAX_VALUE
        var throws = false
        var aborted = false
        var resetError = false
        val frames = mutableListOf<ByteArray>()
        var closedWith: Int? = null
        override fun request() = Request.Builder().url("https://localhost/").build()
        override fun queueSize() = 0L
        override fun send(text: String) = error("binary only")
        override fun send(bytes: ByteString): Boolean {
            frames.add(bytes.toByteArray())
            onSend(++sends)
            if (sends != rejectAt) return true
            if (resetError) error("reset failed")
            if (throws) throw IOException("synthetic send failure")
            return false
        }
        override fun close(code: Int, reason: String?): Boolean {
            closedWith = code
            return true
        }
        override fun cancel() { aborted = true }
    }

    private fun session(socket: Socket? = null): LinkSession {
        val link = LinkSession("localhost", "vm", "synthetic",
            DeviceDescription("gadget-112233", "Test", "1", guide = "Test"),
            ownerGuard = { socket != null }, httpClient = OkHttpClient())
        if (socket != null) {
            // Install an already-handshaken transport to fail a precise frame of an otherwise valid batch.
            fun set(name: String, value: Any) = LinkSession::class.java.getDeclaredField(name).apply {
                isAccessible = true
                set(link, value)
            }
            fun cipher() = NoiseXX.CipherState().apply { initializeKey(ByteArray(32)) }
            set("ws", socket)
            set("transport", NoiseTransport(cipher(), cipher()))
        }
        return link
    }

    @Test fun failedEncryptedBatchAbortsAllRequestsAndRejectsFurtherSends() = runBlocking {
        for (throwError in listOf(true, false)) {
            val socket = Socket().apply { throws = throwError }
            val link = session(socket)
            val stream = link.streamRequest("POST", "/stream")
            val pending = async(start = CoroutineStart.UNDISPATCHED) {
                runCatching { link.request("GET", "/pending") }.exceptionOrNull()
            }
            socket.rejectAt = socket.sends + 2
            val failure = runCatching {
                if (throwError) stream.sendBody(ByteArray(65536))
                else link.request("POST", "/large", ByteArray(130000), timeoutMs = 300)
            }.exceptionOrNull()
            try {
                assertTrue(failure is IOException)
                assertTrue(socket.aborted)
                assertTrue(withTimeout(500) { pending.await() } is IOException)
                assertTrue(runCatching { withTimeout(500) { stream.waitResponse() } }.exceptionOrNull() is IOException)
                assertTrue(runCatching { link.streamRequest("GET", "/again") }.isFailure)
                assertEquals(socket.rejectAt, socket.sends)
            } finally {
                pending.cancelAndJoin()
            }
        }
    }

    @Test fun preEncryptionRejectionDoesNotBreakSessionAndCloseResumesWaiter() = runBlocking {
        val socket = Socket()
        val stream = session(socket).streamRequest("POST", "/stream")
        val pending = async(start = CoroutineStart.UNDISPATCHED) { runCatching { stream.waitResponse() }.exceptionOrNull() }
        assertTrue(runCatching { stream.sendBody(byteArrayOf(1)) { error("stale frame") } }.isFailure)
        stream.sendBody(byteArrayOf(2))
        stream.close()
        stream.close()
        assertEquals(3, socket.sends)
        assertFalse(socket.aborted)
        try {
            assertTrue(withTimeout(500) { pending.await() } is IOException)
        } finally { pending.cancelAndJoin() }
    }

    @Test fun waitsOnTheSameChatQueueWithinTheirDeadlineAndOtherChatsRemainIndependent() = runBlocking {
        val socket = Socket()
        val link = session(socket)
        val first = launch(start = CoroutineStart.UNDISPATCHED) { link.chat("first") }
        val other = launch(start = CoroutineStart.UNDISPATCHED) { link.chat("other", "side") }
        try {
            assertEquals(4, socket.sends) // Two subscriptions, each with its own body.
            val expired = runCatching { link.chat("expired", timeoutMs = 40) }.exceptionOrNull()
            assertTrue(expired is TimeoutCancellationException)
            assertEquals(4, socket.sends)
            val queued = launch(start = CoroutineStart.UNDISPATCHED) { link.chat("next") }
            try {
                assertEquals(4, socket.sends)
                first.cancelAndJoin()
                yield()
                assertEquals(7, socket.sends) // Reset the first stream, then open the next one.
            } finally { queued.cancelAndJoin() }
        } finally {
            first.cancelAndJoin()
            other.cancelAndJoin()
        }
        assertFalse(socket.aborted)
    }

    @Test fun timedOutOrCancelledRequestResetsOnlyItsStream() = runBlocking {
        val socket = Socket()
        val link = session(socket)
        assertTrue(runCatching { link.request("GET", "/timeout", timeoutMs = 10) }
            .exceptionOrNull() is TimeoutCancellationException)
        assertEquals(2, socket.sends)
        launch(start = CoroutineStart.UNDISPATCHED) { link.request("GET", "/cancel") }.cancelAndJoin()
        assertEquals(4, socket.sends)
        assertFalse(socket.aborted)
    }

    @Test fun cancellationDuringAnUploadSendsOnlyTheStartedChunkAndReset() = runBlocking {
        val socket = Socket()
        val link = session(socket)
        val uploading = launch(start = CoroutineStart.LAZY) {
            link.request("POST", "/upload", ByteArray(150_000))
        }
        socket.onSend = { if (it == 2) uploading.cancel() }
        uploading.start()
        uploading.join()
        assertTrue(uploading.isCancelled)
        assertEquals(3, socket.sends) // Request head, first body chunk, reset.
        link.streamRequest("GET", "/after").close()
        assertEquals(5, socket.sends)
        assertFalse(socket.aborted)
    }

    @Test fun resetFailureTearsDownTransportWithoutMaskingTheTimeout() = runBlocking {
        val socket = Socket().apply { rejectAt = 2; resetError = true }
        val error = runCatching { session(socket).request("GET", "/timeout", timeoutMs = 10) }.exceptionOrNull()
        assertTrue(socket.aborted)
        assertTrue(error is TimeoutCancellationException)
    }

    @Test fun completedSessionCannotRunAgain() = runBlocking {
        val link = session()
        assertEquals(LinkOutcome.CLOSED, link.run(CompletableDeferred()))
        assertTrue(runCatching { link.run(CompletableDeferred()) }.exceptionOrNull() is IllegalStateException)
    }

    @Test fun controlDecoderPreservesCompleteMessagesBeforeFramingError() {
        val decoder = ControlFraming.Decoder()
        val before = ControlFraming.encodeMessage(JSONObject().put("event", "link.unpaired"))
        val oversized = byteArrayOf(1, 0, 64, 0)
        assertTrue(decoder.feed(before.copyOf(3)).isEmpty())
        val messages = decoder.feed(before.copyOfRange(3, before.size) + oversized)
        assertEquals("link.unpaired", messages.single().getString("event"))
        assertThrows(IllegalArgumentException::class.java) { decoder.feed(byteArrayOf()) }
        assertThrows(IllegalArgumentException::class.java) { ControlFraming.Decoder().feed(oversized) }
    }

    private fun field(link: LinkSession, name: String) =
        LinkSession::class.java.getDeclaredField(name).apply { isAccessible = true }

    @Suppress("UNCHECKED_CAST")
    private fun events(link: LinkSession) = field(link, "wsEvents").get(link) as kotlinx.coroutines.channels.Channel<Any>

    /** A session whose handshake finished: registered transport, open control stream. */
    private fun ready(link: LinkSession) {
        field(link, "transportActive").setBoolean(link, true)
        (field(link, "transportReady").get(link) as CompletableDeferred<Unit>).complete(Unit)
    }

    private fun listener(link: LinkSession) = link.SocketListener(CompletableDeferred())

    @Test fun textFrameEndsTheHandshakeButIsIgnoredAfterIt() {
        val socket = Socket()
        val handshaking = session(socket)
        listener(handshaking).onMessage(socket, "hello")
        assertTrue(events(handshaking).isClosedForSend)

        val running = session(socket)
        ready(running)
        listener(running).onMessage(socket, "hello")
        assertFalse(events(running).isClosedForSend)

        // Another socket's frames never reach the session.
        val stranger = session(Socket())
        listener(stranger).onMessage(socket, "hello")
        assertFalse(events(stranger).isClosedForSend)
    }

    @Test fun messagesOverTheLinuxClientsLimitCloseTheSocket() {
        val socket = Socket()
        val link = session(socket)
        ready(link)
        listener(link).onMessage(socket, ByteString.of(*ByteArray(LinkSession.MAX_WS_MESSAGE_BYTES)))
        assertFalse(events(link).isClosedForSend)
        assertNull(socket.closedWith)
        listener(link).onMessage(socket, ByteString.of(*ByteArray(LinkSession.MAX_WS_MESSAGE_BYTES + 1)))
        assertTrue(events(link).isClosedForSend)
        assertEquals(1009, socket.closedWith)
    }

    @Test fun invokeThatOvertakesTheRegisterReplyStillRuns() = runBlocking {
        val socket = Socket()
        val ran = CompletableDeferred<String>()
        val link = LinkSession("localhost", "vm", "synthetic",
            DeviceDescription("gadget-112233", "Test", "1"),
            ownerGuard = { true }, httpClient = OkHttpClient(),
            commands = { listOf(Command("desk.ping", "Answer pong.") { ran.complete("ran"); JSONObject().put("pong", true) }) })
        fun cipher() = NoiseXX.CipherState().apply { initializeKey(ByteArray(32)) }
        field(link, "ws").set(link, socket)
        field(link, "transport").set(link, NoiseTransport(cipher(), cipher()))
        ready(link)
        link.openControlStream()
        assertFalse(link.isRegistered)
        val invoke = JSONObject().put("method", "link.invoke").put("id", "call-1")
            .put("command", "desk.ping").put("params", JSONObject())
        link.handleControlBytes(ControlFraming.encodeMessage(invoke))
        assertEquals("ran", withTimeout(2000) { ran.await() })
        // Read back what the gadget sent, as the VM would: the registration, then the result.
        fun requestPayload(data: ByteArray): ByteArray {
            var off = 0
            var payload = ByteArray(0)
            while (off < data.size) {
                val (fn, wt, next) = NoiseProto.readKey(data, off)
                off = if (fn == 2) NoiseProto.readDelimited(data, next).also { payload = it.first }.second
                else NoiseProto.skipField(data, next, wt)
            }
            return payload
        }
        val sent = mutableListOf<JSONObject>()
        withTimeout(2000) {
            while (sent.none { it.optString("method") == "link.result" }) {
                delay(10)
                sent.clear()
                val vmCipher = cipher()
                val reassembly = NoiseFraming.Decoder()
                val control = ControlFraming.Decoder()
                for (frame in socket.frames.toList()) {
                    val plain = reassembly.decode(vmCipher.decryptWithAd(ByteArray(0), frame)) ?: continue
                    // The stream's opening request is not a body chunk; skip it.
                    val value = runCatching { NoiseEnvelope.decodeServiceFrame(requestPayload(plain)).value }.getOrNull()
                    if (value is ServiceFrameValue.BodyChunk) sent += control.feed(value.data)
                }
            }
        }
        val result = sent.first { it.optString("method") == "link.result" }
        assertEquals("call-1", result.getString("id"))
        assertTrue(result.getBoolean("ok"))
        assertTrue(result.getJSONObject("payload").getBoolean("pong"))
        assertEquals("link.register", sent.first().getString("method"))
        Unit
    }

    @Test fun refusedControlStreamWaitsAsARefusedRegistrationOthersReconnect() = runBlocking {
        fun response(status: Int) = ServiceFrameValue.Response(status = status, headers = emptyList(), body = ByteArray(0), endBody = true)
        assertTrue(runCatching { session().handleControlFrame(response(403)) }.exceptionOrNull() is LinkSession.RegistrationRejected)
        for (status in listOf(401, 404, 500, 503)) {
            assertTrue(runCatching { session().handleControlFrame(response(status)) }.exceptionOrNull() is IOException)
        }
    }
}

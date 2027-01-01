package io.github.muserooms.muse.protocol

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.json.JSONObject
import java.io.IOException
import java.net.URLEncoder
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

enum class LinkOutcome {
    CLOSED,
    AUTH_REJECTED,
    FORBIDDEN,
    UNREACHABLE,
    UNPAIRED,
    STOPPED,
}

class LinkSession(
    private val noiseHost: String,
    val vmId: String,
    private val vmAuthToken: String,
    val device: DeviceDescription,
    private val registerDevice: Boolean = true,
    appId: String? = null,
    private val ownerGuard: () -> Boolean = { true },
    private val onRegistered: (museName: String?) -> Unit = {},
    private val commands: LinkSession.() -> List<Command> = { emptyList() },
    private val onCommandsOmitted: (Set<String>) -> Unit = {},
    private val crashReports: CrashReports? = null,
    private val httpClient: OkHttpClient = MuseApi.httpClient,
    private val handshakeTimeoutMs: Long = 20_000L,
    private val noiseUrlOverride: String? = null,
    private val commandSlots: CommandSlots = CommandSlots(),
    /** Receives a registered name (or "unknown") and received, started, ok, dropped or an error code. */
    private val onCommandEvent: (name: String, event: String) -> Unit = { _, _ -> },
    /** Called as soon as Muse reports the device was unpaired, before session teardown. */
    private val onUnpaired: () -> Unit = {},
) {
    companion object {
        private const val MAX_INLINE_REQUEST_BYTES = 64 * 1024
        private const val REQUEST_CHUNK_BYTES = 16 * 1024
        /** The Linux client's WebSocket max_size; a Noise frame is never this large. */
        internal const val MAX_WS_MESSAGE_BYTES = 128 * 1024
    }

    val isRegistered get() = registered.isCompleted && !registered.isCancelled && isReadyAndOpen
    private val started = AtomicBoolean()
    private val sendMutex = Mutex()
    private val chatWaits = mutableMapOf<String?, ChatWait>()
    private val wsEvents = Channel<Any>(capacity = 256)
    @Volatile private var ws: WebSocket? = null
    private lateinit var transport: NoiseTransport
    private val transportReady = CompletableDeferred<Unit>()
    private val streams = java.util.concurrent.ConcurrentHashMap<Long, DuplexNoiseStream>()
    private val bufferedRequests = java.util.concurrent.ConcurrentHashMap<Long, BufferedCall>()
    private var controlStreamId = 0L
    private lateinit var dispatcher: CommandDispatcher
    private val registered = CompletableDeferred<Unit>()
    private var registerReqId = ""
    private val controlDecoder = ControlFraming.Decoder()
    private val sessionExceptionHandler = CoroutineExceptionHandler { _, _ ->
        // Prevent uncaught child coroutine exceptions in SupervisorJob from crashing Android process.
    }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + sessionExceptionHandler)

    @Volatile
    var museName: String? = null
        private set

    @Volatile
    private var transportActive: Boolean = false

    val isReadyAndOpen: Boolean
        get() = transportActive && transportReady.isCompleted && !transportReady.isCancelled && isOwned()

    private class ChatWait {
        val mutex = Mutex()
        var users = 0
    }

    // Parentless answers cannot be attributed to two outstanding sends on the same chat.
    internal suspend fun <T> withChatLock(sessionId: String?, action: suspend () -> T): T {
        val wait = synchronized(chatWaits) {
            chatWaits.getOrPut(sessionId, ::ChatWait).also { it.users++ }
        }
        try {
            return wait.mutex.withLock { action() }
        } finally {
            synchronized(chatWaits) {
                if (--wait.users == 0) chatWaits.remove(sessionId)
            }
        }
    }

    private val appId = appId?.let(::validateAppId)

    internal fun buildNoiseUrl(): String {
        if (!noiseUrlOverride.isNullOrEmpty()) return noiseUrlOverride
        val encodedVm = URLEncoder.encode(vmId, "UTF-8").replace("+", "%20")
            .replace("%21", "!").replace("%7E", "~").replace("%27", "'").replace("%28", "(").replace("%29", ")")
        val base = "wss://$noiseHost/v1/noise?vm_id=$encodedVm"
        return if (appId != null) {
            "$base&app_id=${URLEncoder.encode(appId, "UTF-8")}"
        } else {
            base
        }
    }

    fun isOwned(): Boolean = ownerGuard()

    suspend fun waitTransportReady(timeoutMs: Long = 20_000L) {
        withTimeout(timeoutMs) { transportReady.await() }
        if (!isReadyAndOpen) throw IOException("Noise session closed")
    }

    suspend fun waitRegistered(timeoutMs: Long = 20_000L) {
        check(registerDevice)
        withTimeout(timeoutMs) { registered.await() }
        if (!isReadyAndOpen) throw IOException("Registered session closed")
    }

    /** Asks for the WebSocket, following redirects to the same host. Returns the HTTP status; on 101 the socket went to [opened]. */
    private suspend fun open(client: OkHttpClient, opened: (WebSocket) -> Unit): Int {
        var currentUrl = buildNoiseUrl()
        var redirects = 0
        while (true) {
            if (!isOwned()) return 0
            val attempt = CompletableDeferred<Pair<Int, String?>>()
            val req = Request.Builder()
                .url(currentUrl)
                .header("Authorization", "Bearer $vmAuthToken")
                .header("User-Agent", MuseApi.userAgent())
                .build()
            val candidate = client.newWebSocket(req, SocketListener(attempt))
            val (code, location) = try {
                attempt.await()
            } catch (e: Throwable) {
                candidate.cancel()
                throw e
            }
            if (code == 101) {
                opened(candidate)
                return code
            }
            candidate.cancel()
            val nextUrl = if (code in intArrayOf(301, 302, 303, 307, 308) &&
                redirects < MuseApi.MAX_REDIRECTS &&
                !location.isNullOrEmpty()
            ) {
                MuseApi.resolveSameOrigin(currentUrl, location)
            } else {
                null
            }
            currentUrl = nextUrl ?: return code
            redirects++
        }
    }

    suspend fun run(stopSignal: CompletableDeferred<Unit>): LinkOutcome {
        check(started.compareAndSet(false, true)) { "LinkSession is single-use" }
        var socket: WebSocket? = null
        try {
            if (!isOwned()) return LinkOutcome.CLOSED
            val status = withTimeout(handshakeTimeoutMs) { open(webSocketClient()) { socket = it } }
            if (status != 101) return refused(status)
            transport = handshake(socket ?: return LinkOutcome.CLOSED) ?: return LinkOutcome.CLOSED
            if (registerDevice) openControlStream()
            transportActive = true
            transportReady.complete(Unit)
            return serve(stopSignal)
        } catch (_: TimeoutCancellationException) {
            currentCoroutineContext().ensureActive()
            return LinkOutcome.CLOSED
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return LinkOutcome.CLOSED
        } finally {
            end(socket)
        }
    }

    private fun webSocketClient(): OkHttpClient = httpClient.newBuilder()
        // Let OkHttp try the next DNS route before the WebSocket upgrade.
        // LINK registration still starts only after onOpen.
        .retryOnConnectionFailure(true)
        .connectTimeout(5, TimeUnit.SECONDS)
        .followRedirects(false)
        .followSslRedirects(false)
        .apply {
            interceptors().remove(MuseApi.SAFE_WS_RETRY_AFTER_INTERCEPTOR)
            addInterceptor(MuseApi.SAFE_WS_RETRY_AFTER_INTERCEPTOR)
        }
        .build()

    /** What an HTTP [status] other than 101 means for the link. */
    private fun refused(status: Int): LinkOutcome = when (status) {
        401 -> LinkOutcome.AUTH_REJECTED
        403 -> LinkOutcome.FORBIDDEN
        502, 503, 504 -> LinkOutcome.UNREACHABLE
        else -> LinkOutcome.CLOSED
    }

    /** The three messages of Noise XX. Null when the socket closed meanwhile or the device has another owner now. */
    private suspend fun handshake(socket: WebSocket): NoiseTransport? {
        val initiator = NoiseXX.Initiator()
        initiator.initialize()
        if (!socket.send(initiator.writeMessage1().toByteString())) return null
        val reply = withTimeout(handshakeTimeoutMs) { wsEvents.receive() } as? ByteArray ?: return null
        initiator.readMessage2(reply)
        if (!isOwned()) return null
        if (!socket.send(initiator.writeMessage3().toByteString())) return null
        val (sendCipher, recvCipher) = initiator.split()
        return NoiseTransport(sendCipher, recvCipher)
    }

    /** Reads what Muse sends until the link ends or [stopSignal] asks for it. */
    private suspend fun serve(stopSignal: CompletableDeferred<Unit>): LinkOutcome {
        val outcome = CompletableDeferred<LinkOutcome>()
        val reader = scope.launch {
            val reason = try {
                readLoop()
                null
            } catch (_: RegistrationRejected) {
                LinkOutcome.FORBIDDEN
            } catch (_: UnpairedSignal) {
                LinkOutcome.UNPAIRED
            } catch (_: Throwable) {
                null
            }
            outcome.complete(reason ?: if (stopSignal.isCompleted) LinkOutcome.STOPPED else LinkOutcome.CLOSED)
        }
        val stopWatcher = scope.launch {
            stopSignal.await()
            outcome.complete(LinkOutcome.STOPPED)
            reader.cancel()
        }
        return outcome.await().also {
            stopWatcher.cancel()
            reader.cancel()
        }
    }

    /** Everyone who waits for this session learns that it ended, and the socket closes. */
    private suspend fun end(socket: WebSocket?) {
        transportActive = false
        val error = IOException("Noise session ended")
        registered.completeExceptionally(error)
        transportReady.completeExceptionally(error)
        scope.cancel()
        wsEvents.close()
        val open = withContext(NonCancellable) {
            sendMutex.withLock {
                (socket ?: ws).also {
                    ws = null
                    failRequests(error)
                }
            }
        } ?: return
        val closing = runCatching { open.close(1000, null) }.getOrDefault(false)
        if (!closing) runCatching { open.cancel() }
    }

    /** Receives the WebSocket's frames for one connection attempt; only the accepted socket feeds the session. */
    internal inner class SocketListener(
        private val attempt: CompletableDeferred<Pair<Int, String?>>,
    ) : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
            ws = webSocket
            attempt.complete(101 to null)
        }

        override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
            if (ws !== webSocket) return
            if (bytes.size > MAX_WS_MESSAGE_BYTES) {
                wsEvents.close(IOException("Noise message too large"))
                webSocket.close(1009, null)
                return
            }
            if (wsEvents.trySend(bytes.toByteArray()).isFailure) {
                wsEvents.close(IOException("Noise receive queue full"))
                webSocket.cancel()
            }
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            // Like the Linux client: fatal during the handshake, ignored after it.
            if (ws === webSocket && !transportActive) {
                wsEvents.close(IOException("Noise handshake got a text frame"))
            }
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            webSocket.close(code, null)
            if (ws === webSocket) wsEvents.close()
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            if (ws === webSocket) wsEvents.close()
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            val code = response?.code
            val location = response?.header("Location")
            if (!attempt.isCompleted) {
                if (code != null) attempt.complete(code to location)
                else attempt.completeExceptionally(t)
            }
            if (ws === webSocket) wsEvents.close(t)
        }
    }

    internal class RegistrationRejected : Exception()
    private class UnpairedSignal : Exception()

    internal suspend fun openControlStream() {
        sendEncrypted {
            val enc = transport.startStreamRequest("POST", "/api/gadget/control", NoiseServiceType.GADGET)
            controlStreamId = enc.streamId
            enc.frames
        }
        registerReqId = UUID.randomUUID().toString()
        dispatcher = CommandDispatcher(device, commands(), registerReqId, commandSlots, onCommandEvent)
        if (dispatcher.omitted.isNotEmpty()) onCommandsOmitted(dispatcher.omitted)
        val regMsg = dispatcher.registration
        val payload = ControlFraming.encodeMessage(regMsg)
        sendEncrypted {
            transport.encryptBodyChunk(controlStreamId, payload, NoiseServiceType.GADGET, endBody = false)
        }
    }

    private suspend fun readLoop() {
        while (true) {
            val res = wsEvents.receiveCatching()
            if (res.isClosed) break
            val frameBytes = res.getOrNull() as? ByteArray ?: continue
            val frame = transport.decryptFrame(frameBytes) ?: continue
            val sid = frame.streamId
            val valObj = frame.value ?: continue

            if (registerDevice && sid == controlStreamId) {
                handleControlFrame(valObj)
                continue
            }

            val stream = streams[sid]
            if (stream != null) {
                stream.onFrame(valObj)
                continue
            }

            bufferedRequests[sid]?.onFrame(valObj)
        }
    }

    internal suspend fun handleControlFrame(value: ServiceFrameValue) {
        when (value) {
            is ServiceFrameValue.Response -> {
                // Not allowed right now: wait as for a refused registration, instead of reconnecting at once.
                if (value.status == 403) throw RegistrationRejected()
                if (value.status !in 200..299) throw IOException("Control stream HTTP ${value.status}")
                if (value.body.isNotEmpty()) handleControlBytes(value.body)
                if (value.endBody) throw IOException("Control stream closed by VM")
            }
            is ServiceFrameValue.BodyChunk -> {
                if (value.data.isNotEmpty()) handleControlBytes(value.data)
                if (value.endBody) throw IOException("Control stream closed by VM")
            }
            is ServiceFrameValue.Reset -> throw IOException("Control stream reset")
            else -> Unit
        }
    }

    internal suspend fun handleControlBytes(bytes: ByteArray) {
        val messages = controlDecoder.feed(bytes)
        for (msg in messages) {
            val method = msg.text("method", "")
            val event = msg.text("event", "")
            if (msg.text("id", "") == registerReqId && method.isEmpty()) {
                val hasErr = msg.has("error") && !msg.isNull("error")
                val okField = msg.opt("ok") != false
                if (hasErr || !okField) throw RegistrationRejected()
                if (!registered.isCompleted && isReadyAndOpen) {
                    crashReports?.sendPending { report -> sendControl(report) }
                    registered.complete(Unit)
                    onRegistered(museName)
                    scope.launch {
                        val before = museName
                        fetchMuseName()
                        if (isReadyAndOpen && museName != before && !museName.isNullOrBlank()) {
                            onRegistered(museName)
                        }
                    }
                }
            } else if (event == "link.unpaired" || event == "node.unpaired" || method == "link.unpaired") {
                runCatching { onUnpaired() }
                throw UnpairedSignal()
            } else if (method == "link.invoke") {
                // Like the Linux client, run an invoke even if it overtakes the register reply.
                val id = msg.opt("id") as? String ?: ""
                val name = msg.opt("command") as? String ?: ""
                val params = msg.opt("params").takeUnless { it == JSONObject.NULL } ?: JSONObject()
                scope.launch {
                    dispatcher.dispatch(id, name, params) { isReadyAndOpen }?.let { sendControl(it) }
                }
            }
        }
        controlDecoder.check()
    }

    private suspend fun sendControl(message: JSONObject) {
        val encoded = ControlFraming.encodeMessage(message)
        sendEncrypted {
            transport.encryptBodyChunk(controlStreamId, encoded, NoiseServiceType.GADGET, endBody = false)
        }
    }

    private suspend fun fetchMuseName() {
        try {
            val headers = listOf(
                NoiseHeader("x-request-id", UUID.randomUUID().toString()),
                NoiseHeader("x-app-id", "musegadget"),
            )
            val (status, body) = request("GET", "/api/gadget/me", ByteArray(0), headers, NoiseServiceType.GADGET, 15_000L)
            if (status in 200..299) {
                val json = strictObject(body.decodeToString(throwOnInvalidSequence = true))
                val name = json.optJSONObject("result")?.text("muse_name", "")?.trim()
                if (!name.isNullOrEmpty()) {
                    museName = name
                }
            }
        } catch (_: Exception) {
        }
    }

    suspend fun request(
        method: String,
        path: String,
        body: ByteArray = ByteArray(0),
        headers: List<NoiseHeader> = emptyList(),
        service: NoiseServiceType = NoiseServiceType.DAEMON,
        timeoutMs: Long = 60_000L,
    ): Pair<Int, ByteArray> {
        val call = BufferedCall()
        val upload = body.size > MAX_INLINE_REQUEST_BYTES
        var sid = 0L
        var completed = false
        try {
            sendEncrypted {
                val enc = if (upload) transport.startStreamRequest(method, path, service, headers)
                    else transport.encryptHttpRequest(method, path, body, service, headers)
                sid = enc.streamId
                bufferedRequests[sid] = call
                enc.frames
            }
            // Service body chunks are independent of the fragmentation of an encrypted Noise frame.
            if (upload) {
                for (start in body.indices step REQUEST_CHUNK_BYTES) {
                    currentCoroutineContext().ensureActive()
                    if (call.done.isCompleted) break
                    val end = minOf(start + REQUEST_CHUNK_BYTES, body.size)
                    sendStreamChunk(sid, body.copyOfRange(start, end), service, end == body.size, null)
                }
            }
            return withTimeout(timeoutMs) { call.done.await() }.also { completed = true }
        } finally {
            if (bufferedRequests.remove(sid, call) && !completed) resetStream(sid, service)
        }
    }

    suspend fun streamRequest(
        method: String,
        path: String,
        headers: List<NoiseHeader> = emptyList(),
        service: NoiseServiceType = NoiseServiceType.DAEMON,
        maxBufferBytes: Int = 2 * 1024 * 1024,
        maxBufferChunks: Int = 256,
        coalesce: Boolean = false,
    ): DuplexNoiseStream {
        require(maxBufferBytes > 0 && maxBufferChunks > 0)
        var stream: DuplexNoiseStream? = null
        sendEncrypted {
            val enc = transport.startStreamRequest(method, path, service, headers)
            val s = DuplexNoiseStream(this, enc.streamId, service, maxBufferBytes, maxBufferChunks, coalesce)
            streams[enc.streamId] = s
            stream = s
            enc.frames
        }
        return stream!!
    }

    /** Read a bounded HTTP response, including non-2xx status and headers. Cancel unfinished reads on exit. */
    suspend fun <T> streamHttp(
        method: String,
        path: String,
        body: ByteArray = byteArrayOf(),
        headers: List<NoiseHeader> = emptyList(),
        maxBufferBytes: Int = 1024 * 1024,
        consume: suspend (status: Int, stream: DuplexNoiseStream) -> T,
    ): T {
        val stream = streamRequest(method, path, headers + listOf(
            NoiseHeader("x-request-id", UUID.randomUUID().toString()), NoiseHeader("x-app-id", "musegadget")
        ), maxBufferBytes = maxBufferBytes, coalesce = true)
        try {
            if (body.isEmpty()) stream.halfClose()
            for (offset in body.indices step REQUEST_CHUNK_BYTES) {
                val end = minOf(offset + REQUEST_CHUNK_BYTES, body.size)
                stream.sendBody(body.copyOfRange(offset, end), endBody = end == body.size)
            }
            return consume(withTimeout(60_000) { stream.awaitStatus() }, stream)
        } finally {
            stream.close()
        }
    }

    internal suspend fun sendStreamChunk(
        streamId: Long,
        data: ByteArray,
        service: NoiseServiceType,
        endBody: Boolean,
        beforeEncryptCheck: (() -> Unit)?,
    ) {
        sendEncrypted(beforeEncryptCheck) {
            transport.encryptBodyChunk(streamId, data, service, endBody)
        }
    }

    internal suspend fun publishReset(streamId: Long, service: NoiseServiceType) {
        sendEncrypted { transport.encryptReset(streamId, service, "consumer closed") }
    }

    internal suspend fun resetStream(streamId: Long, service: NoiseServiceType) {
        withContext(NonCancellable) {
            try {
                withTimeout(1_000) { publishReset(streamId, service) }
            } catch (_: Exception) {
                // A failed reset already aborts the transport. Preserve the original cancellation or timeout.
            }
        }
    }

    internal fun removeStream(streamId: Long) {
        streams.remove(streamId)
    }

    private fun failRequests(error: IOException) {
        for (stream in streams.values) stream.fail(error)
        streams.clear()
        for (call in bufferedRequests.values) call.done.completeExceptionally(error)
        bufferedRequests.clear()
    }

    private suspend fun sendEncrypted(
        beforeEncryptCheck: (() -> Unit)? = null,
        build: () -> List<ByteArray>,
    ) = sendMutex.withLock {
        val socket = ws ?: throw IOException("WebSocket not connected")
        if (!isOwned()) throw IOException("Pairing no longer owned")
        beforeEncryptCheck?.invoke()
        // Once encryption has begun, even a partially queued batch consumes nonces.
        try {
            for (frame in build()) {
                if (!socket.send(frame.toByteString())) throw IOException("WebSocket send failed")
            }
        } catch (failure: Throwable) {
            transportActive = false
            ws = null
            wsEvents.cancel()
            failRequests(IOException("Noise send failed", failure))
            socket.cancel()
            throw failure
        }
    }
}

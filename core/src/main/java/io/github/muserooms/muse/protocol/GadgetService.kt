package io.github.muserooms.muse.protocol

import kotlinx.coroutines.*
import kotlinx.coroutines.selects.select
import okhttp3.OkHttpClient
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** Why [GadgetService] waits before its next try. */
enum class WaitReason {
    /** Backing off after a failed or closed connection. */
    RETRY,
    /** No usable pairing yet. */
    UNPAIRED,
    /** [ServicePolicy.isNetworkAvailable] says there is no network. */
    OFFLINE,
    /** A token refresh failed; the official clients wait five minutes. */
    TOKEN,
    /** The account lists no VM to connect to. */
    NO_VM,
    /** The VM sleeps and [ServicePolicy] lets it rest. */
    VM_RESTING,
}

sealed class ServiceEvent {
    data object Unpaired : ServiceEvent()
    data object SdkTokenChanged : ServiceEvent()
    data class TokenRefused(val interruptedRotation: Boolean) : ServiceEvent()
    data class Connecting(val vmId: String) : ServiceEvent()
    /** The VM chosen on this lookup, and whether fetch_vms called it suspended (not in the official API). */
    data class VmChosen(val vmId: String, val suspended: Boolean) : ServiceEvent()
    /** [connection] carries the pairing, VM and session behind this registration. */
    data class Registered(
        val vmId: String,
        val museName: String?,
        val connection: ServiceConnection? = null,
    ) : ServiceEvent()
    data class Disconnected(val vmId: String, val outcome: LinkOutcome) : ServiceEvent()
    data class CommandsOmitted(val names: Set<String>) : ServiceEvent()
    data class Waiting(val delayMs: Long, val reason: WaitReason = WaitReason.RETRY) : ServiceEvent()
}

/** One registered control connection: what an app needs to open more sessions to the same VM. */
class ServiceConnection internal constructor(
    val pairing: SavedPairing,
    val vm: MuseVmEntry,
    val vmId: String,
    val noiseHost: String,
    val session: LinkSession,
)

/**
 * Choices where an app may depart from the official Linux client. The defaults are the official behaviour.
 *
 * @param wakeUnreachableVm wake a VM that does not answer (HTTP 502-504) with `POST /vm/wake`. False lets
 *   it rest: the service only looks again, from [restingPollMs] doubling to [restingPollMaxMs].
 * @param skipSuspendedVm do not connect to a VM that fetch_vms lists as `vm_state: SUSPENDED`; look again
 *   on the resting schedule instead. The server sends it (RUNNING seen); the official docs and clients do not mention it.
 * @param isNetworkAvailable while false, the service makes no requests and looks again after [offlinePollMs]
 *   (or at [GadgetService.retryNow]).
 */
data class ServicePolicy(
    val wakeUnreachableVm: Boolean = true,
    val skipSuspendedVm: Boolean = false,
    val restingPollMs: Long = 15_000L,
    val restingPollMaxMs: Long = 120_000L,
    val isNetworkAvailable: () -> Boolean = { true },
    val offlinePollMs: Long = 4_000L,
) {
    init {
        require(restingPollMs in 1..restingPollMaxMs && offlinePollMs > 0)
    }
}

internal open class ServiceIO {
    open val dispatcher: CoroutineDispatcher get() = Dispatchers.IO
    open val client: OkHttpClient get() = MuseApi.httpClient
    open val noiseUrl: String? get() = null
    open fun now() = System.nanoTime() / 1_000_000
    open fun epochSeconds() = System.currentTimeMillis() / 1000L
    open suspend fun refresh(store: GadgetStateStore, pairing: SavedPairing) = store.refresh(pairing)
    open suspend fun lookup(pairing: SavedPairing) = runInterruptible {
        MuseApi.fetchVmsWithStatus(pairing.accessToken, ServerHosts.apiRoot(pairing.apiUrlV2))
    }
    open suspend fun wake(store: GadgetStateStore, pairing: SavedPairing, vmId: String) = store.wake(pairing, vmId)
    open suspend fun serve(link: LinkSession, stop: CompletableDeferred<Unit>) = link.run(stop)
}

internal class Backoff(private val first: Long = 2000L, private val max: Long = 60_000L) {
    private var next = first
    var floor = 0L
    fun nextDelay(): Long = maxOf(floor, next).also { next = minOf(max, next * 2) }
    fun reset() { next = first; floor = 0L }
}

/**
 * One explicitly started service lifetime, including all reconnects. The application owns the coroutine.
 * Use [session] only for the current registered connection. A call uses [withCallSession] independently.
 */
class GadgetService(
    private val store: GadgetStateStore,
    private val device: DeviceDescription,
    /** Builds the commands for one registration, for the pairing it belongs to. */
    private val commands: LinkSession.(SavedPairing) -> List<Command> = { emptyList() },
    private val reportCrashes: Boolean = false,
    private val onEvent: (ServiceEvent) -> Unit = {},
    private val policy: ServicePolicy = ServicePolicy(),
    /** See [LinkSession]: a registered command name (or "unknown") and what happened to it. */
    private val onCommandEvent: (name: String, event: String) -> Unit = { _, _ -> },
) {
    internal var io = ServiceIO()
    private val started = AtomicBoolean()
    private val stopped = CompletableDeferred<Unit>()
    private val slots = CommandSlots()
    private var lastRefresh: Long? = null
    private var warned = false
    private var wake: Job? = null
    @Volatile private var rejected: SavedPairing? = null
    @Volatile private var current: LinkSession? = null
    @Volatile private var nudge = CompletableDeferred<Unit>()
    @Volatile private var kick = CompletableDeferred<Unit>()
    @Volatile private var waiting = false
    val session: LinkSession? get() = current?.takeIf { !stopped.isCompleted && it.isRegistered }
    val isRunning get() = started.get() && !stopped.isCompleted
    /** True while the service sits in a wait (backoff, offline, resting VM, no pairing). */
    val isWaiting get() = waiting && isRunning

    fun stop() { stopped.complete(Unit) }

    /**
     * Ends the current wait at once, for example when the network comes back or a pairing was just made.
     * Does nothing while the service is connecting or connected. Returns whether a wait was cut short.
     */
    fun retryNow(): Boolean {
        if (!isWaiting) return false
        nudge.complete(Unit)
        return true
    }

    /** Drops the current connection, if any, and connects again without waiting. */
    fun reconnect() {
        kick.complete(Unit)
        nudge.complete(Unit)
    }

    suspend fun run() = withContext(io.dispatcher) {
        check(started.compareAndSet(false, true)) { "Start a new service after stop" }
        try {
            if (reportCrashes) store.crashReports.trackService { keepConnected() } else keepConnected()
        } finally {
            stop()
            wake?.cancel()
            current = null
        }
    }

    private suspend fun waitForRetry(ms: Long, owner: String?, reason: WaitReason = WaitReason.RETRY) {
        if (stopped.isCompleted) return
        onEvent(ServiceEvent.Waiting(ms, reason))
        val end = io.now() + ms
        val cut = nudge
        waiting = true
        try {
            while (!stopped.isCompleted && !cut.isCompleted && store.loadPairing()?.pairingId == owner) {
                val remaining = end - io.now()
                if (remaining <= 0) return
                withTimeoutOrNull(minOf(1000, remaining)) {
                    select<Unit> {
                        stopped.onAwait {}
                        cut.onAwait {}
                    }
                }
            }
        } finally {
            waiting = false
            if (cut.isCompleted) nudge = CompletableDeferred()
        }
    }

    // A rotation must be able to save its own answer after a stop. It never borrows a later pairing.
    private suspend fun refresh(pairing: SavedPairing, forced: Boolean): SavedPairing? {
        if (!forced && (pairing.accessTokenSavedAt > io.epochSeconds() - 10_800 ||
                lastRefresh?.let { io.now() - it < 300_000 } == true)) return pairing
        lastRefresh = io.now()
        val rotation = CoroutineScope(io.dispatcher).async { io.refresh(store, pairing) }
        val result = try {
            select<Pair<Boolean, Int?>?> {
                rotation.onAwait { it }
                stopped.onAwait { null }
            }
        } finally {
            if (!rotation.isCompleted) withContext(NonCancellable) {
                withTimeoutOrNull(8000) { rotation.join() }
            }
        } ?: return null
        val saved = store.loadPairing()
        if (saved?.pairingId != pairing.pairingId) {
            if (saved == null && result.second == 401) {
                onEvent(ServiceEvent.TokenRefused(store.heldPairing()?.nodeId == pairing.nodeId))
            }
            return null
        }
        return when {
            result.first -> saved
            forced -> null
            else -> pairing
        }
    }

    private suspend fun keepConnected() = coroutineScope {
        val tries = Tries(Backoff(), Backoff(policy.restingPollMs, policy.restingPollMaxMs))
        var owner: String? = null
        try {
            while (isActive && !stopped.isCompleted) {
                val pairing = usablePairing() ?: continue
                if (owner != pairing.pairingId) {
                    owner = pairing.pairingId
                    lastRefresh = null
                    tries.reset()
                    wake?.cancel()
                    wake = null
                    if (reportCrashes) store.crashReports.beginOwner()
                }
                tellOfAnotherSdkToken(pairing)
                if (!policy.isNetworkAvailable()) {
                    waitForRetry(policy.offlinePollMs, owner, WaitReason.OFFLINE)
                    continue
                }
                val fresh = refresh(pairing, forced = false)
                if (stopped.isCompleted) break
                if (fresh == null) {
                    if (store.loadPairing() == pairing) waitForRetry(300_000, owner, WaitReason.TOKEN)
                    continue
                }
                val (vm, id) = chooseVm(fresh, tries) ?: continue
                val link = connect(fresh, vm, id)
                if (!store.pairingMatchesOwner(owner)) continue
                if (link.outcome == LinkOutcome.STOPPED) break
                if (link.healthy) tries.backoff.reset()
                if (link.registered) tries.resting.reset()
                // A reconnect() dropped the connection: connect again at once.
                if (link.outcome != null) waitAfter(link.outcome, link.healthy, fresh, id, tries, this)
            }
        } finally {
            wake?.cancel()
        }
    }

    /** What the next wait depends on, until the device has another owner. */
    private class Tries(val backoff: Backoff, val resting: Backoff) {
        /** Muse refused the access token the last time. */
        var tokenRejected = false

        fun reset() {
            tokenRejected = false
            backoff.reset()
            resting.reset()
        }
    }

    /** The pairing to connect with. Without one it waits, and returns null. */
    private suspend fun usablePairing(): SavedPairing? {
        val saved = store.pairingState()
        when (saved.state) {
            SavedPairingState.UNCLEAR -> Unit
            SavedPairingState.REJECTED -> {
                saved.pairing?.let { bad ->
                    rejected = bad
                    runCatching { store.reject(bad, hold = false) }
                }
                onEvent(ServiceEvent.Unpaired)
            }
            SavedPairingState.VALID -> {
                val pairing = saved.pairing
                if (pairing != null && pairing != rejected) {
                    rejected = null
                    return pairing
                }
                if (pairing != null) runCatching { store.reject(pairing, hold = false) } else rejected = null
                onEvent(ServiceEvent.Unpaired)
            }
            else -> {
                rejected = null
                onEvent(ServiceEvent.Unpaired)
            }
        }
        waitForRetry(30_000, null, WaitReason.UNPAIRED)
        return null
    }

    /** Once, when the saved SDK token is not the one of the [pairing]. */
    private fun tellOfAnotherSdkToken(pairing: SavedPairing) {
        if (warned) return
        // A token that cannot be read for now is checked again on the next pass.
        val token = runCatching { store.loadSdkToken() }
        if (token.isSuccess && pairing.sdkTokenHint != GadgetStateStore.sdkTokenHint(token.getOrNull())) {
            warned = true
            onEvent(ServiceEvent.SdkTokenChanged)
        }
    }

    /** The VM to connect to, and its ID. Without one it waits as long as the reason asks for, and returns null. */
    private suspend fun chooseVm(pairing: SavedPairing, tries: Tries): Pair<MuseVmEntry, String>? {
        val owner = pairing.pairingId
        val (vms, status) = io.lookup(pairing)
        if (stopped.isCompleted || !store.pairingMatchesOwner(owner)) return null
        if (status == 401) {
            if (refresh(pairing, forced = true) == null) {
                if (store.loadPairing() == pairing) waitForRetry(300_000, owner, WaitReason.TOKEN)
            } else if (tries.tokenRejected) {
                tries.backoff.floor = 15_000
                waitForRetry(tries.backoff.nextDelay(), owner)
            }
            tries.tokenRejected = true
            return null
        }
        tries.tokenRejected = false
        val vm = MuseApi.selectVm(vms, pairing.preferredVmId)
        val id = vm?.let(MuseApi::vmSessionId)
        if (vm == null || id.isNullOrEmpty()) {
            waitForRetry(tries.backoff.nextDelay(), owner, WaitReason.NO_VM)
            return null
        }
        onEvent(ServiceEvent.VmChosen(id, vm.suspended))
        if (vm.suspended && policy.skipSuspendedVm) {
            waitForRetry(tries.resting.nextDelay(), owner, WaitReason.VM_RESTING)
            return null
        }
        return vm to id
    }

    /** A link ended with [outcome]: waits before the next one, and wakes a VM that did not answer, in [scope]. */
    private suspend fun waitAfter(
        outcome: LinkOutcome, healthy: Boolean, pairing: SavedPairing, vmId: String, tries: Tries, scope: CoroutineScope,
    ) {
        when (outcome) {
            LinkOutcome.UNPAIRED -> {
                if (rejected != pairing) {
                    rejected = pairing
                    runCatching { store.reject(pairing, hold = false) }
                }
                return
            }
            LinkOutcome.AUTH_REJECTED, LinkOutcome.FORBIDDEN -> tries.backoff.floor = 15_000
            LinkOutcome.UNREACHABLE -> if (!policy.wakeUnreachableVm) {
                waitForRetry(tries.resting.nextDelay(), pairing.pairingId, WaitReason.VM_RESTING)
                return
            } else if (wake?.isActive != true) {
                wake = scope.launch { io.wake(store, pairing, vmId) }
            }
            else -> Unit
        }
        waitForRetry(if (healthy && outcome == LinkOutcome.CLOSED) 1000 else tries.backoff.nextDelay(), pairing.pairingId)
    }

    /** [outcome] is null when [reconnect] dropped the connection. */
    private data class Connected(val outcome: LinkOutcome?, val healthy: Boolean, val registered: Boolean)

    private suspend fun connect(pairing: SavedPairing, vm: MuseVmEntry, vmId: String) = coroutineScope {
        val registered = AtomicReference<Long?>()
        val stop = CompletableDeferred<Unit>()
        if (kick.isCompleted) kick = CompletableDeferred()
        val dropped = kick
        val noiseHost = ServerHosts.noiseHost(pairing.noiseHost)
        lateinit var link: LinkSession
        link = LinkSession(
            noiseHost, vmId, vm.vmAuthToken, device.copy(nodeId = pairing.nodeId),
            ownerGuard = { !stopped.isCompleted && !stop.isCompleted && store.pairingMatchesOwner(pairing.pairingId) },
            commands = { commands(this, pairing) }, commandSlots = slots,
            onCommandsOmitted = { onEvent(ServiceEvent.CommandsOmitted(it)) },
            onCommandEvent = onCommandEvent,
            crashReports = if (reportCrashes) store.crashReports else null,
            httpClient = io.client, noiseUrlOverride = io.noiseUrl,
            onRegistered = { name ->
                registered.compareAndSet(null, io.now())
                onEvent(ServiceEvent.Registered(vmId, name, ServiceConnection(pairing, vm, vmId, noiseHost, link)))
            },
            onUnpaired = {
                rejected = pairing
                runCatching { store.reject(pairing, hold = false) }
            },
        )
        current = link
        onEvent(ServiceEvent.Connecting(vmId))
        val connection = async {
            try {
                io.serve(link, stop)
            } catch (_: IOException) {
                LinkOutcome.CLOSED
            }
        }
        var kicked = false
        val outcome = try {
            var result: LinkOutcome? = null
            while (result == null && link.isOwned()) {
                result = withTimeoutOrNull(1000) {
                    select {
                        connection.onAwait { it }
                        stopped.onAwait { LinkOutcome.STOPPED }
                        dropped.onAwait { kicked = true; LinkOutcome.CLOSED }
                    }
                }
            }
            result ?: LinkOutcome.STOPPED
        } finally {
            current = null
            stop.complete(Unit)
            connection.cancel()
        }
        onEvent(ServiceEvent.Disconnected(vmId, outcome))
        val since = registered.get()
        Connected(if (kicked) null else outcome, since?.let { io.now() - it >= 30_000 } == true, since != null)
    }
}

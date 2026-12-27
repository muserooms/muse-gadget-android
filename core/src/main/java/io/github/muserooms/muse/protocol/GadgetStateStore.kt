package io.github.muserooms.muse.protocol

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.UUID

data class GadgetIdentity(
    val mac: String,
    val pairedNodeId: String? = null,
) {
    val suffix: String
        get() = mac.replace(":", "").takeLast(6)

    val setupNodeId: String
        get() = "gadget-$suffix"

    val nodeId: String
        get() = pairedNodeId ?: setupNodeId

    val deviceId: String
        get() = "hatch-link:$mac"

    val bleName: String
        get() = "MuseGadget${suffix.uppercase()}"

    companion object {
        private val MAC_RE = Regex("^[0-9a-f]{2}(:[0-9a-f]{2}){5}$")
        val NODE_ID_RE = Regex("^[a-z]+-[0-9a-f]{6}$")

        fun isValidMac(mac: String): Boolean = MAC_RE.matches(mac)

        fun generateMac(random: SecureRandom = SecureRandom()): String {
            val octets = ByteArray(6)
            random.nextBytes(octets)
            octets[0] = ((octets[0].toInt() and 0xFC) or 0x02).toByte() // unicast, locally administered
            return octets.joinToString(":") { "%02x".format(it.toInt() and 0xFF) }
        }
    }
}

data class SavedPairing(
    val accessToken: String,
    val refreshToken: String,
    val tokenType: String,
    val username: String,
    val apiUrl: String,
    val apiUrlV2: String,
    val noiseHost: String,
    val accessTokenSavedAt: Long,
    val sdkTokenHint: String,
    val nodeId: String,
    val preferredVmId: String = "",
    val pairingId: String = UUID.randomUUID().toString(),
    val vmVerifiedAtSetup: Boolean = false,
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("access_token", accessToken)
        put("refresh_token", refreshToken)
        put("token_type", tokenType)
        put("username", username)
        put("api_url", apiUrl)
        put("api_url_v2", apiUrlV2)
        put("noise_host", noiseHost)
        put("access_token_saved_at", accessTokenSavedAt)
        put("sdk_token_hint", sdkTokenHint)
        put("node_id", nodeId)
        if (preferredVmId.isNotEmpty()) put("preferred_vm_id", preferredVmId)
        put("pairing_id", pairingId)
        put("vm_verified_at_setup", vmVerifiedAtSetup)
    }

    companion object {
        fun fromJson(obj: JSONObject): SavedPairing? {
            val access = obj.string("access_token")?.trim() ?: return null
            val refresh = obj.string("refresh_token")?.trim() ?: return null
            val nodeId = obj.optString("node_id", "").trim()
            if (access.isEmpty() || refresh.isEmpty() || !GadgetIdentity.NODE_ID_RE.matches(nodeId)) {
                return null
            }
            return SavedPairing(
                accessToken = access,
                refreshToken = refresh,
                tokenType = obj.optString("token_type", "device"),
                username = obj.optString("username", ""),
                apiUrl = obj.optString("api_url", ""),
                apiUrlV2 = obj.optString("api_url_v2", ""),
                noiseHost = obj.optString("noise_host", ""),
                accessTokenSavedAt = obj.optLong("access_token_saved_at", 0L),
                sdkTokenHint = obj.optString("sdk_token_hint", "none"),
                nodeId = nodeId,
                preferredVmId = obj.optString("preferred_vm_id", ""),
                vmVerifiedAtSetup = obj.opt("vm_verified_at_setup") == true,
                pairingId = obj.string("pairing_id")?.takeIf { it.isNotBlank() } ?: return null,
            )
        }
    }
}

data class HeldPairing(val nodeId: String, val heldAt: Long)

enum class SavedPairingState { GONE, VALID, INVALID, UNCLEAR, REJECTED }

data class SavedPairingStatus(val state: SavedPairingState, val pairing: SavedPairing?)

class AlreadyPairedException : IllegalStateException("Device is already paired")

/**
 * @param ownerData app files and folders that belong to the paired owner (scenes, saved settings).
 *   Like the Linux client's wipe, they are deleted when the pairing goes (unpair, a rejection by Muse,
 *   or a new pairing replacing it), so the next owner never sees them.
 * @param onOwnerGone runs after that wipe, under the store's lock: keep it short (clear caches,
 *   preferences). It runs on whatever thread removed the pairing; its failures are ignored.
 * @param sealer encrypts the SDK token and the pairing (with its device tokens) at rest, for
 *   example [AndroidKeystoreSealer]. Without one they are plain files, as in the official SDK.
 *   Plain files already there are sealed when the store opens.
 */
class GadgetStateStore(
    internal val dir: File,
    private val ownerData: List<File> = emptyList(),
    private val sealer: SecretSealer? = null,
    private val onOwnerGone: () -> Unit = {},
) {
    init {
        val root = dir.canonicalFile
        require(ownerData.none { it.canonicalFile == root || root.startsWith(it.canonicalFile) }) {
            "owner data cannot hold the store itself"
        }
    }

    internal val lock = Any()
    val crashReports = CrashReports(this)
    private val rotations = RotationGate { System.nanoTime() / 1_000_000 }
    private val wakes = WakeGate({ System.nanoTime() / 1_000_000 })

    suspend fun refresh(pairing: SavedPairing): Pair<Boolean, Int?> =
        withContext(Dispatchers.IO) {
            // Read before anything is sent: if the token cannot be read now, try again later.
            val sdkToken = try { loadSdkToken() } catch (_: Exception) { return@withContext false to MuseApi.NO_ANSWER }
            rotations.run(pairing.refreshToken) {
                rotate(pairing) {
                    MuseApi.refreshDeviceToken(pairing.refreshToken, pairing.nodeId,
                        ServerHosts.apiRoot(pairing.apiUrlV2), sdkToken)
                }
            }
        }

    suspend fun wake(pairing: SavedPairing, vmId: String) =
        withContext(Dispatchers.IO) {
            wakes.request(pairing.pairingId, vmId) {
                val current = loadPairing() ?: return@request null
                if (current.pairingId != pairing.pairingId) return@request null
                MuseApi.wakeVm(current.accessToken, vmId, ServerHosts.apiRoot(current.apiUrlV2))
            }
        }

    init {
        dir.mkdirs()
    }

    private val identityFile = File(dir, "identity.json")
    private val pairingFile = File(dir, "pairing.json")
    private val rejectedFile = File(dir, "rejected.json")
    private val sdkTokenFile = File(dir, "sdk_token")
    private val rotationFile = File(dir, ".rotation.json")
    private val heldFile = File(dir, ".pairing.held")

    init {
        // Seal what an earlier version (or a store without a sealer) left in plain text.
        synchronized(lock) {
            // Temporary copies a write left behind when the app stopped mid-write; before 0.5.0
            // they held the secrets in plain text.
            dir.listFiles()?.filter { f ->
                f.name.endsWith(".tmp") && (f.name.startsWith(".${sdkTokenFile.name}.") || f.name.startsWith(".${pairingFile.name}."))
            }?.forEach { it.delete() }
            if (sealer != null) for (f in listOf(sdkTokenFile, pairingFile)) runCatching {
                if (f.isFile && !f.readText(Charsets.UTF_8).startsWith(SEALED_PREFIX)) writeSecret(f, f.readText(Charsets.UTF_8))
            }
        }
    }

    /** A sealed secret file that can never be opened: no sealer, another key, or changed bytes. */
    private class SealedUnreadable(cause: Throwable?) : Exception("sealed secret cannot be opened", cause)

    /**
     * The text of a secret file, opening it when sealed. Throws [SealedUnreadable] when it can never
     * be opened; any other exception (a Keystore that is busy or not ready) may pass, so the caller
     * waits and reads again instead of treating the secret as gone.
     */
    private fun readSecret(file: File): String {
        val raw = file.readText(Charsets.UTF_8)
        if (!raw.startsWith(SEALED_PREFIX)) return raw
        val s = sealer ?: throw SealedUnreadable(null)
        val bytes = try {
            java.util.Base64.getDecoder().decode(raw.substring(SEALED_PREFIX.length).trim())
        } catch (e: IllegalArgumentException) {
            throw SealedUnreadable(e)
        }
        return try {
            String(s.open(bytes), Charsets.UTF_8)
        } catch (e: Exception) {
            if (SecretSealer.cannotOpen(e)) throw SealedUnreadable(e) else throw e
        }
    }

    /**
     * What a secret file holds for [text]: sealed when the store has a sealer. Sealing is tried a
     * few times, since a Keystore can fail for a moment.
     */
    private fun secretContent(text: String): String {
        val s = sealer ?: return text
        var attempt = 0
        while (true) {
            try {
                return SEALED_PREFIX + java.util.Base64.getEncoder().encodeToString(s.seal(text.toByteArray(Charsets.UTF_8)))
            } catch (e: Exception) {
                if (++attempt >= SEAL_ATTEMPTS) throw e
                Thread.sleep(SEAL_RETRY_MS)
            }
        }
    }

    private fun writeSecret(file: File, text: String) = writeAtomic(file, secretContent(text))

    /** A refused refresh following an interrupted rotation. No credentials survive in this note. */
    fun heldPairing(): HeldPairing? = synchronized(lock) {
        val note = readJson(heldFile) ?: return null
        HeldPairing(note.optString("node_id"), note.optLong("held_at"))
    }

    // loadPairing runs on every encrypted send (25+ times a second in a call). Keep a VALID result
    // while both files look the same (size and time) and this store has not written them;
    // other states are read afresh.
    private var validCache: SavedPairingStatus? = null
    private var validStamp: List<Long> = emptyList()

    private fun fileStamp() = listOf(
        pairingFile.length(), pairingFile.lastModified(), rejectedFile.length(), rejectedFile.lastModified(),
    )

    private fun forgetPairingCache() {
        validCache = null
    }

    /** Pairing state as every reader sees it; reads any removal mark before pairing.json. */
    fun pairingState(): SavedPairingStatus = synchronized(lock) {
        val stamp = fileStamp()
        validCache?.let { if (stamp == validStamp) return it }
        val st = readPairingState()
        validCache = if (st.state == SavedPairingState.VALID) st else null
        validStamp = stamp
        st
    }

    private fun readPairingState(): SavedPairingStatus {
        val mark = readRejectMark()
        if (!pairingFile.exists()) return SavedPairingStatus(SavedPairingState.GONE, null)
        val raw = try {
            readSecret(pairingFile)
        } catch (_: SealedUnreadable) {
            // Sealed with a key this app no longer has: like a damaged file, pair again.
            return SavedPairingStatus(SavedPairingState.INVALID, null)
        } catch (_: Exception) {
            return SavedPairingStatus(SavedPairingState.UNCLEAR, null)
        }
        val obj = try {
            strictObject(raw)
        } catch (_: Exception) {
            return SavedPairingStatus(SavedPairingState.INVALID, null)
        }
        val parsed = SavedPairing.fromJson(obj)
        if (mark == null) return SavedPairingStatus(SavedPairingState.UNCLEAR, parsed)
        if (mark.isNotEmpty() && mark == pairingFingerprint(obj)) {
            return SavedPairingStatus(SavedPairingState.REJECTED, parsed)
        }
        return if (parsed != null) SavedPairingStatus(SavedPairingState.VALID, parsed)
        else SavedPairingStatus(SavedPairingState.INVALID, null)
    }

    /** Marks a pairing removed or revoked by Muse so it is never reused across restarts. */
    fun markRejected(pairing: SavedPairing) = synchronized(lock) {
        forgetPairingCache()
        writeAtomic(rejectedFile, JSONObject().put("pairing", pairingFingerprint(pairing)).toString())
    }

    /** Atomically marks and removes a pairing rejected by Muse, keeping rejected.json if deletion fails. */
    fun reject(pairing: SavedPairing, hold: Boolean = false): Boolean = synchronized(lock) {
        if (!pairingFile.exists()) return true
        val currentObj = try {
            strictObject(readSecret(pairingFile))
        } catch (_: Exception) {
            return false
        }
        val current = SavedPairing.fromJson(currentObj) ?: return false
        if (current != pairing) return false
        runCatching { markRejected(pairing) }
        if (hold) {
            runCatching {
                val note = JSONObject().put("node_id", pairing.nodeId)
                    .put("held_at", System.currentTimeMillis() / 1000L)
                writeAtomic(heldFile, note.toString())
            }
        }
        crashReports.clear()
        rotationFile.delete()
        if (!hold) heldFile.delete()
        forgetPairingCache()
        if (pairingFile.delete()) {
            rejectedFile.delete()
        }
        wipeOwnerData()
        true
    }

    /** Deletes [ownerData] and tells the app. Callers hold [lock]. */
    private fun wipeOwnerData() {
        for (target in ownerData) runCatching { target.deleteRecursively() }
        runCatching { onOwnerGone() }
    }

    internal fun preparePairing(force: Boolean): Triple<GadgetIdentity, String?, String?> = synchronized(lock) {
        val st = pairingState()
        if (!force && st.state != SavedPairingState.GONE && st.state != SavedPairingState.REJECTED &&
            !(st.state == SavedPairingState.INVALID && st.pairing == null)
        ) {
            throw AlreadyPairedException()
        }
        val token = loadSdkToken()
        val expectedId = if (st.state == SavedPairingState.VALID) st.pairing?.pairingId else null
        Triple(loadOrCreateIdentity(), token, expectedId)
    }

    /** A delayed VM response cannot replace a pairing made after this setup window opened. */
    internal fun commitPairing(expectedId: String?, record: SavedPairing): Boolean = synchronized(lock) {
        val st = pairingState()
        if (st.state == SavedPairingState.UNCLEAR) return false
        val currentId = if (st.state == SavedPairingState.VALID) st.pairing?.pairingId else null
        if (currentId != expectedId) return false
        saveNewPairing(record)
        true
    }

    fun loadOrCreateIdentity(): GadgetIdentity = synchronized(lock) {
        val existingMac = readJson(identityFile)?.optString("mac", "")?.takeIf {
            GadgetIdentity.isValidMac(it)
        }
        val mac = if (existingMac != null) {
            existingMac
        } else {
            val generated = GadgetIdentity.generateMac()
            writeAtomic(identityFile, JSONObject().put("mac", generated).toString(2))
            generated
        }
        val pairing = loadPairing()
        GadgetIdentity(mac = mac, pairedNodeId = pairing?.nodeId)
    }

    /** Throws when the token cannot be read for now (the file, or the Keystore that opens it). */
    fun loadSdkToken(): String? = synchronized(lock) {
        if (!sdkTokenFile.isFile) return null
        // Sealed with a key this app no longer has: as if no token were set, so it is entered again.
        val raw = try { readSecret(sdkTokenFile) } catch (_: SealedUnreadable) { return null }.trim()
        if (raw.isEmpty()) return null
        validateSdkToken(raw)
        raw
    }

    fun saveSdkToken(token: String) = synchronized(lock) {
        val cleaned = token.trim()
        validateSdkToken(cleaned)
        writeSecret(sdkTokenFile, cleaned)
    }

    fun clearSdkToken() = synchronized(lock) {
        sdkTokenFile.delete()
    }

    /** A failed or cancelled setup leaves this file untouched until a new pairing commits. */
    fun hasUnreadablePairing(): Boolean = synchronized(lock) {
        val st = pairingState()
        st.state == SavedPairingState.INVALID || st.state == SavedPairingState.UNCLEAR
    }

    fun loadPairing(): SavedPairing? = synchronized(lock) {
        val st = pairingState()
        if (st.state == SavedPairingState.VALID) st.pairing else null
    }

    fun saveNewPairing(record: SavedPairing) = synchronized(lock) {
        require(record.pairingId.isNotBlank())
        // Seal first: if that fails, the earlier owner keeps both the pairing and their data.
        val content = secretContent(record.toJson().toString(2))
        heldFile.delete()
        wipeOwnerData()
        crashReports.clear()
        rotationFile.delete()
        forgetPairingCache()
        writeAtomic(pairingFile, content)
        rejectedFile.delete()
    }

    fun unpair() = synchronized(lock) {
        heldFile.delete()
        crashReports.clear()
        rotationFile.delete()
        forgetPairingCache()
        pairingFile.delete()
        rejectedFile.delete()
        wipeOwnerData()
    }

    fun unpairIfOwner(ownerKey: String): Boolean = synchronized(lock) {
        val current = loadPairing() ?: return false
        if (current.pairingId != ownerKey) return false
        unpair()
        true
    }

    fun pairingMatchesOwner(ownerKey: String): Boolean = synchronized(lock) {
        val st = pairingState()
        st.state == SavedPairingState.VALID && st.pairing?.pairingId == ownerKey
    }

    // Serialize refreshes with RotationGate. Keep BLE pairing independent of network I/O.
    internal fun rotate(
        pairing: SavedPairing,
        writeFile: (File, String) -> Unit = ::writeAtomic,
        send: () -> TokenRefreshAnswer,
    ): Pair<Boolean, Int?> {
        val cutBefore = synchronized(lock) {
            val current = loadPairing() ?: return false to null
            if (current.pairingId != pairing.pairingId) return false to null
            if (current.refreshToken != pairing.refreshToken) return true to 200
            val hash = sha256Hex(pairing.refreshToken)
            val pending = readJson(rotationFile)?.optString("refresh_sha256", "") == hash
            if (!pending) {
                try {
                    writeFile(rotationFile, JSONObject().put("refresh_sha256", hash).toString(2))
                } catch (_: Exception) {
                    return false to null
                }
            }
            pending
        }
        val answer = send()
        synchronized(lock) {
            if (loadPairing() != pairing) return false to null
            val cleanAccess = answer.accessToken?.trim().orEmpty()
            val cleanRefresh = answer.refreshToken?.trim().orEmpty()
            if (cleanAccess.isNotEmpty() && cleanRefresh.isNotEmpty()) {
                val updated = pairing.copy(
                    accessToken = cleanAccess,
                    refreshToken = cleanRefresh,
                    accessTokenSavedAt = System.currentTimeMillis() / 1000L,
                )
                forgetPairingCache()
                try {
                    writeFile(pairingFile, secretContent(updated.toJson().toString(2)))
                } catch (_: Exception) {
                    // The server already rotated the token; keep .rotation.json and hold retries.
                    return false to MuseApi.NO_ANSWER
                }
                rotationFile.delete()
                return true to 200
            }
            val effectiveStatus = if (answer.status != null && answer.status in 200..299) {
                MuseApi.NO_ANSWER
            } else {
                answer.status
            }
            if (effectiveStatus == 401) {
                reject(pairing, hold = cutBefore)
            } else if (!cutBefore && !MuseApi.mayHaveRotated(effectiveStatus)) {
                rotationFile.delete()
            }
            return false to effectiveStatus
        }
    }

    private fun readRejectMark(): String? {
        if (!rejectedFile.exists()) return ""
        val obj = try {
            strictObject(rejectedFile.readText(Charsets.UTF_8))
        } catch (_: Exception) {
            return null
        }
        val digest = obj.opt("pairing") as? String ?: return null
        return if (HEX64_RE.matches(digest)) digest else null
    }

    internal fun readJson(file: File): JSONObject? {
        if (!file.isFile) return null
        return try {
            JSONObject(file.readText(Charsets.UTF_8))
        } catch (_: Exception) {
            null
        }
    }

    internal fun writeAtomic(target: File, content: String) {
        dir.mkdirs()
        val tmp = File(dir, ".${target.name}.${UUID.randomUUID()}.tmp")
        try {
            FileOutputStream(tmp).use { fos ->
                fos.write(content.toByteArray(Charsets.UTF_8))
                fos.flush()
                fos.fd.sync()
            }
            Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            if (tmp.exists()) tmp.delete()
        }
    }

    companion object {
        // mgst_ plus 43 canonical base64url characters, as issued by gadgets.muse.ai.
        val SDK_TOKEN_RE = Regex("^mgst_[A-Za-z0-9_-]{42}[AEIMQUYcgkosw048]$")
        private val HEX64_RE = Regex("^[0-9a-f]{64}$")
        /** Marks a sealed secret file: the rest is base64 of the sealer's output. */
        internal const val SEALED_PREFIX = "muse-sealed:v1:"
        private const val SEAL_ATTEMPTS = 3
        private const val SEAL_RETRY_MS = 200L

        fun pairingFingerprint(pairing: SavedPairing): String = pairingFingerprint(pairing.toJson())

        internal fun pairingFingerprint(obj: JSONObject): String = sha256Hex(canonicalJson(obj))

        private fun canonicalJson(value: Any?): String = when (value) {
            null, JSONObject.NULL -> "null"
            is JSONObject -> {
                val keys = value.keys().asSequence().toList().sorted()
                keys.joinToString(",", "{", "}") { k ->
                    "${JSONObject.quote(k)}:${canonicalJson(value.opt(k))}"
                }
            }
            is org.json.JSONArray -> (0 until value.length()).joinToString(",", "[", "]") { i ->
                canonicalJson(value.opt(i))
            }
            is String -> JSONObject.quote(value)
            is Boolean, is Number -> value.toString()
            else -> JSONObject.quote(value.toString())
        }

        fun isValidSdkToken(token: String): Boolean = SDK_TOKEN_RE.matches(token.trim())

        fun validateSdkToken(token: String) {
            if (!isValidSdkToken(token)) {
                throw IllegalArgumentException("SDKトークンの形式が不正です（gadgets.muse.ai の mgst_... トークンを指定してください）")
            }
        }

        fun sdkTokenHint(token: String?): String =
            if (token.isNullOrBlank()) "none" else token.take(12)

        fun sdkTokenFingerprint(token: String?): String {
            if (token.isNullOrBlank()) return "未設定"
            val hash = sha256Hex(token.trim()).take(8)
            return "${token.trim().length}文字 (sha256:$hash)"
        }

        fun sha256Hex(text: String): String =
            MessageDigest.getInstance("SHA-256")
                .digest(text.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it.toInt() and 0xFF) }
    }
}

package io.github.muserooms.muse.protocol

import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

class NoiseTransport(
    private val sendCipher: NoiseXX.CipherState,
    private val recvCipher: NoiseXX.CipherState,
) {
    data class EncryptedFrames(val streamId: Long, val frames: List<ByteArray>)

    private val lock = ReentrantLock()
    private val decoder = NoiseFraming.Decoder()
    private var nextStreamId = 1L
    private var dead = false
    private val emptyAd = ByteArray(0)

    fun encryptHttpRequest(
        method: String,
        path: String,
        body: ByteArray = ByteArray(0),
        service: NoiseServiceType = NoiseServiceType.DAEMON,
        headers: List<NoiseHeader> = emptyList(),
    ): EncryptedFrames = sendApplicationRequest(method, path, body, service, headers, endBody = true)

    fun startStreamRequest(
        method: String,
        path: String,
        service: NoiseServiceType = NoiseServiceType.DAEMON,
        headers: List<NoiseHeader> = emptyList(),
    ): EncryptedFrames = sendApplicationRequest(method, path, ByteArray(0), service, headers, endBody = false)

    private fun sendApplicationRequest(
        method: String,
        path: String,
        body: ByteArray,
        service: NoiseServiceType,
        headers: List<NoiseHeader>,
        endBody: Boolean,
    ): EncryptedFrames = lock.withLock {
        check(!dead) { "NoiseTransport is dead" }
        try {
            val sid = nextStreamId++
            val frame = ServiceFrame(
                streamId = sid,
                value = ServiceFrameValue.Request(method, path, headers, body, endBody),
            )
            EncryptedFrames(sid, encryptFrameLocked(service, frame))
        } catch (e: Exception) {
            dead = true
            throw e
        }
    }

    fun encryptBodyChunk(
        streamId: Long,
        data: ByteArray,
        service: NoiseServiceType = NoiseServiceType.DAEMON,
        endBody: Boolean = false,
    ): List<ByteArray> = lock.withLock {
        check(!dead) { "NoiseTransport is dead" }
        try {
            val frame = ServiceFrame(streamId, ServiceFrameValue.BodyChunk(data, endBody))
            encryptFrameLocked(service, frame)
        } catch (e: Exception) {
            dead = true
            throw e
        }
    }

    fun encryptReset(
        streamId: Long,
        service: NoiseServiceType = NoiseServiceType.DAEMON,
        reason: String = "",
        code: NoiseResetCode = NoiseResetCode.CANCELLED,
    ): List<ByteArray> = lock.withLock {
        check(!dead) { "NoiseTransport is dead" }
        try {
            val frame = ServiceFrame(streamId, ServiceFrameValue.Reset(code, reason))
            encryptFrameLocked(service, frame)
        } catch (e: Exception) {
            dead = true
            throw e
        }
    }

    fun decryptFrame(ciphertext: ByteArray): ServiceFrame? = lock.withLock {
        check(!dead) { "NoiseTransport is dead" }
        try {
            val plain = recvCipher.decryptWithAd(emptyAd, ciphertext)
            val reassembled = decoder.decode(plain) ?: return null
            val payload = NoiseEnvelope.decodeServiceResponse(reassembled)
            if (payload.isEmpty()) throw NoiseProtocolException("Empty ServiceResponse payload")
            NoiseEnvelope.decodeServiceFrame(payload)
        } catch (e: Exception) {
            dead = true
            throw e
        }
    }

    private fun encryptFrameLocked(service: NoiseServiceType, frame: ServiceFrame): List<ByteArray> {
        val frameBytes = NoiseEnvelope.encodeServiceFrame(frame)
        val reqBytes = NoiseEnvelope.encodeServiceRequest(service, frameBytes)
        val protoFrames = NoiseFraming.encodeNoiseFrames(reqBytes)
        return protoFrames.map { sendCipher.encryptWithAd(emptyAd, it) }
    }
}

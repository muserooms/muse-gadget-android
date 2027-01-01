package io.github.muserooms.muse.rtc

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.SocketAddress
import java.util.concurrent.CopyOnWriteArrayList

/** What a call does with each kind of packet, as a server on this computer sends them. */
class RtcMediaReceiveTest {
    private val loopback = InetAddress.getByName("127.0.0.1")
    private val offer = RtcJoin.buildJoin(null, "media.invalid", 3478, 1, video = true)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val server = DatagramSocket(0, loopback).apply { soTimeout = 3000 }
    private val srtp = SrtpSession(offer.srtpKey)
    private val heard = CopyOnWriteArrayList<ByteArray>()
    private val seen = CopyOnWriteArrayList<Pair<ByteArray, Pair<Int, Int>?>>()
    private val rtc = RtcMediaSession(
        offer, JoinAnswer("server", 200, "127.0.0.1", ""), "", server.localPort,
        { heard += it }, { unit, size -> seen += unit to size }, tcp = false,
    )
    private val frame = byteArrayOf(1, 2, 3, 4)

    /** A computer has no Opus: what arrives counts as the sound itself. */
    private object NoOpus : OpusDecoderEngine {
        override fun decode(packet: ByteArray?) = checkNotNull(packet)
        override fun close() = Unit
    }

    init {
        RtcMediaSession::class.java.getDeclaredField("decoder").apply { isAccessible = true }
            .set(rtc, RestartingOpusDecoder({ 0L }) { NoOpus })
    }

    private lateinit var client: SocketAddress

    @After fun hangUp() {
        rtc.close()
        scope.cancel()
        server.close()
    }

    private fun receive(): ByteArray {
        val packet = DatagramPacket(ByteArray(2048), 2048)
        server.receive(packet)
        client = packet.socketAddress
        return packet.data.copyOf(packet.length)
    }

    private fun send(data: ByteArray) = server.send(DatagramPacket(data, data.size, client))
    private fun answerCheck(password: String = offer.serverPwd) = send(bindingSuccess(receive().copyOfRange(8, 20), password))

    private fun connect() = runBlocking {
        val attempt = async(Dispatchers.IO) { rtc.connect(scope, 5000) }
        answerCheck()
        assertEquals("udp4", attempt.await())
    }

    /** Sends one packet and waits until the call has taken it. */
    private fun deliver(packet: ByteArray, done: () -> Boolean) {
        send(packet)
        until(done)
    }

    private fun until(done: () -> Boolean) {
        val end = System.nanoTime() + 3_000_000_000L
        while (!done()) { check(System.nanoTime() < end) { "it did not happen" }; Thread.sleep(2) }
    }

    private fun audio(seq: Int, payload: ByteArray, ssrc: Long = RtcMediaSession.SERVER_AUDIO_SSRC) =
        srtp.protectRtp(RtpCodec.buildRtp(RtcMediaSession.OPUS_PT, seq, seq * 960L, ssrc, payload))

    private fun video(seq: Int, nal: ByteArray, last: Boolean) =
        srtp.protectRtp(RtpCodec.buildRtp(RtcMediaSession.H264_PT, seq, 3000, RtcMediaSession.SERVER_VIDEO_SSRC, nal, last))

    /** The parameters of a picture of [width] x [height], both in steps of 16. */
    private fun sps(width: Int, height: Int): ByteArray {
        fun ue(v: Int) = Integer.toBinaryString(v + 1).let { "0".repeat(it.length - 1) + it }
        val bits = "01000010" + "0".repeat(8) + "00011110" + // Baseline, level 3
            ue(0) + ue(0) + ue(0) + ue(0) + ue(1) + "0" + ue(width / 16 - 1) + ue(height / 16 - 1) + "1" + "1" + "0" + "0" + "1"
        return byteArrayOf(0x67) + bits.chunked(8).map { it.padEnd(8, '0').toInt(2).toByte() }
    }

    @Test fun onlyAnAnswerThatKnowsThePasswordConnects() = runBlocking {
        val attempt = async(Dispatchers.IO) { rtc.connect(scope, 5000) }
        answerCheck("somebody else's")
        until { rtc.stats.bytesIn > 0 }
        receive()
        assertFalse(attempt.isCompleted)
        answerCheck()
        assertEquals("udp4", attempt.await())
    }

    /** Without them a call ends after 30 seconds. */
    @Test fun laterAnswersKeepTheCallAllowed() {
        connect()
        rtc.lastConsentMs.set(-1)
        val check = generateSequence { receive() }.first { RtcStun.isStun(it) }
        deliver(bindingSuccess(check.copyOfRange(8, 20), offer.serverPwd)) { rtc.lastConsentMs.get() != -1L }
    }

    @Test fun aPictureIsRequestedAtOnceAndComesWithItsSize() {
        connect()
        val request = srtp.unprotectRtcp(generateSequence { receive() }.first { !RtcStun.isStun(it) })
        assertArrayEquals(RtpCodec.buildPli(RtcMediaSession.CLIENT_VIDEO_SSRC, RtcMediaSession.SERVER_VIDEO_SSRC), request)

        val sps = sps(320, 240)
        val picture = byteArrayOf(0x65, 1, 2)
        send(video(1, sps, last = false))
        deliver(video(2, picture, last = true)) { seen.size == 1 }
        assertArrayEquals(RtpCodec.START_CODE + sps + RtpCodec.START_CODE + picture, seen[0].first)
        assertEquals(320 to 240, seen[0].second)
        // The next one says nothing about its size: it stays.
        deliver(video(3, byteArrayOf(0x41, 3), last = true)) { seen.size == 2 }
        assertEquals(320 to 240, seen[1].second)
        assertEquals(3L to 2L, rtc.stats.rtpVideo to rtc.stats.videoFrames)
    }

    @Test fun soundIsPlayedButNotWhatComesTooLate() {
        connect()
        deliver(audio(10, frame)) { rtc.stats.rtpAudio == 1L }
        deliver(audio(9, frame)) { rtc.stats.rtpAudio == 2L && rtc.stats.lateAudio == 1L }
        deliver(audio(11, byteArrayOf(5))) { heard.size == 2 }
        assertEquals(listOf(frame.toList(), listOf<Byte>(5)), heard.map { it.toList() })
        assertEquals(0L, rtc.stats.decodeErrors)
        assertEquals(1L, rtc.stats.lateAudio)
    }

    @Test fun theNumbersOfTheSoundMayStartAgainAtZero() {
        connect()
        deliver(audio(0xFFFF, frame)) { rtc.stats.rtpAudio == 1L }
        deliver(audio(0, frame)) { rtc.stats.rtpAudio == 2L }
        assertEquals(0L, rtc.stats.lateAudio)
    }

    /** Only the server's sound and pictures keep a call alive. */
    @Test fun whatIsNotFromTheServerIsNoSignOfLife() {
        connect()
        rtc.lastMediaMs.set(-1)
        fun deliverAndCount(packet: ByteArray) = (rtc.stats.bytesIn + packet.size).let { all -> deliver(packet) { rtc.stats.bytesIn == all } }

        deliver(audio(1, frame).also { it[it.size - 1] = (it.last() + 1).toByte() }) { rtc.stats.srtpErrors == 1L }
        deliver(srtp.protectRtcp(RtpCodec.buildPli(1, 2))) { rtc.stats.rtcp == 1L }
        deliverAndCount(audio(2, frame, ssrc = 999))
        deliverAndCount(byteArrayOf(1, 2, 3))
        // Packets are taken in turn: once this one counts, those before it are done with.
        deliver(srtp.protectRtcp(RtpCodec.buildPli(1, 2))) { rtc.stats.rtcp == 2L }
        assertEquals(-1L, rtc.lastMediaMs.get())
        assertEquals(1L to 0L, rtc.stats.srtpErrors to rtc.stats.rtpAudio)

        deliver(audio(3, frame)) { rtc.stats.rtpAudio == 1L }
        assertNotEquals(-1L, rtc.lastMediaMs.get())
    }

    @Test fun afterTheCallNothingIsTaken() {
        connect()
        rtc.close()
        val before = rtc.stats.bytesIn
        send(audio(1, frame))
        Thread.sleep(100)
        assertEquals(before, rtc.stats.bytesIn)
        assertTrue(heard.isEmpty())
    }
}

package io.github.ttsuru.muse.audio

import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTimestamp
import android.media.AudioTrack
import android.media.MediaRecorder
import io.github.ttsuru.muse.protocol.CheckStatus
import io.github.ttsuru.muse.protocol.DeviceCheck
import io.github.ttsuru.muse.protocol.VoiceCall
import io.github.ttsuru.muse.rtc.MuseOpusDecoder
import io.github.ttsuru.muse.rtc.MuseOpusEncoder
import io.github.ttsuru.muse.protocol.VoicePcmSink
import io.github.ttsuru.muse.protocol.VoicePcmSource
import io.github.ttsuru.muse.rtc.Pcm24To48
import io.github.ttsuru.muse.rtc.Pcm48To24
import io.github.ttsuru.muse.rtc.Pcm16To24
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.IOException

/** Query formats and exercise Opus on synthetic silence. Does not open a microphone or speaker. */
fun checkAudio(deviceRate: Int = 24000): List<DeviceCheck> {
    require(deviceRate == 24000 || deviceRate == 48000)
    fun check(name: String, test: () -> Boolean) = if (runCatching(test).getOrDefault(false)) {
        DeviceCheck(name, CheckStatus.OK, "Supported")
    } else DeviceCheck(name, CheckStatus.FAIL, "Unavailable")
    return listOf(
        check("PCM input $deviceRate Hz") {
            AudioRecord.getMinBufferSize(deviceRate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT) > 0
        },
        check("PCM output $deviceRate Hz") {
            AudioTrack.getMinBufferSize(deviceRate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT) > 0
        },
        check("Opus") {
            // Android's own Opus codec: a few frames through the encoder, then the decoder.
            MuseOpusEncoder().use { enc ->
                val packet = (1..5).map { enc.encode(ByteArray(MuseOpusEncoder.FRAME_BYTES)) }.last { it.isNotEmpty() }
                MuseOpusDecoder().use { dec -> (1..5).any { dec.decode(packet).size == MuseOpusEncoder.FRAME_BYTES } }
            }
        },
    )
}

private const val FRAME = VoiceCall.FRAME_BYTES
private const val QUEUE = FRAME * 8

/**
 * Device latency read from audio timestamps, as the official clients take the value the audio device
 * reports. Reads at most every [everyMs]; keeps the last good value while the device has none.
 */
internal class LatencyMeter(private val fallbackMs: Long, private val everyMs: Long = 500L) {
    private var lastReadNanos = Long.MIN_VALUE
    @Volatile private var measured: Long? = null

    /** [read] returns the latency in ms, or null when the device gives no timestamp yet. */
    fun value(read: () -> Long?): Long {
        val now = System.nanoTime()
        if (lastReadNanos == Long.MIN_VALUE || now - lastReadNanos >= everyMs * 1_000_000) {
            lastReadNanos = now
            runCatching(read).getOrNull()?.let {
                measured = it.coerceIn(0L, VoiceCall.MAX_DEVICE_LATENCY_MS)
            }
        }
        return measured ?: fallbackMs
    }

    companion object {
        /** Frames from [laterFrame] back to [frame], in ms at [rate]. */
        fun framesMs(laterFrame: Long, frame: Long, rate: Int) = (laterFrame - frame) * 1000 / rate
    }
}

/**
 * Counts are always in 24 kHz PCM bytes, including when using a 48 kHz device.
 *
 * @param fixedOutputLatencyMs a known delay from the playback head to the speaker. Null (the default)
 *   measures it from AudioTrack timestamps, and uses 0 until the device reports one.
 * @param usage the [AudioAttributes] usage Muse's voice plays as, which picks its volume stream.
 *   The default, [AudioAttributes.USAGE_ASSISTANT], shares the music volume on Android 11 and older;
 *   an app that turns the music down during a call can pass another (for example
 *   [AudioAttributes.USAGE_VOICE_COMMUNICATION]) so the voice stays as loud.
 */
class AndroidPcm24kTrack(
    private val deviceRate: Int = 24000,
    queueFrames: Int = 8,
    private val fixedOutputLatencyMs: Long? = null,
    private val usage: Int = AudioAttributes.USAGE_ASSISTANT,
) : VoicePcmSink, java.io.Closeable {
    init {
        require(deviceRate == 16000 || deviceRate == 24000 || deviceRate == 48000)
        require(queueFrames in 8..125)
        require(fixedOutputLatencyMs == null || fixedOutputLatencyMs in 0L..VoiceCall.MAX_DEVICE_LATENCY_MS)
    }
    private val latency = LatencyMeter(fallbackMs = 0L)
    private val stamp = AudioTimestamp()

    /** Audio past the playback head that has not reached the speaker yet. */
    override val outputLatencyMs: Long
        get() = fixedOutputLatencyMs ?: latency.value { measureOutputLatency() }

    @Synchronized
    private fun measureOutputLatency(): Long? {
        if (released || track.playState != AudioTrack.PLAYSTATE_PLAYING) return null
        if (!track.getTimestamp(stamp)) return null
        // The frame the speaker plays now, projected from the timestamp, against the frame the head has read.
        val heard = stamp.framePosition + (System.nanoTime() - stamp.nanoTime) * deviceRate / 1_000_000_000
        val head = (track.playbackHeadPosition.toLong() and 0xffffffffL) + headWrap
        return LatencyMeter.framesMs(head, heard, deviceRate).takeIf { it >= 0 }
    }
    private val ratio = deviceRate / 24000
    private var upsampler = Pcm24To48()
    private var released = false
    override val queueCapacityBytes = FRAME * queueFrames
    private val minBuf = AudioTrack.getMinBufferSize(deviceRate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
    private val track = AudioTrack.Builder()
        .setAudioAttributes(AudioAttributes.Builder().setUsage(usage)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
        .setAudioFormat(AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(deviceRate).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
        .setBufferSizeInBytes(maxOf(minBuf, queueCapacityBytes * ratio))
        .setTransferMode(AudioTrack.MODE_STREAM)
        .build()
        .apply {
            try { play() } catch (e: Exception) { release(); throw e }
        }
    private var written = 0L
    private var lastHead = 0L
    private var headWrap = 0L

    override val queuedBytes: Int
        @Synchronized get() {
            if (released || track.playState != AudioTrack.PLAYSTATE_PLAYING) throw IOException("Audio output stopped")
            val head = track.playbackHeadPosition.toLong() and 0xffffffffL
            if (head < lastHead) headWrap += 0x100000000L
            lastHead = head
            return ((written - headWrap - head).coerceAtLeast(0) * 2 / ratio).coerceAtMost(queueCapacityBytes.toLong()).toInt()
        }

    @Synchronized
    override fun write(pcm: ByteArray): Int {
        require(pcm.size in 2..FRAME && pcm.size % 2 == 0)
        if (queuedBytes + pcm.size > queueCapacityBytes) throw IOException("Audio playback queue full")
        val bytes = if (ratio == 2) upsampler.feed(pcm) else pcm
        val count = track.write(bytes, 0, bytes.size, AudioTrack.WRITE_NON_BLOCKING)
        if (count > 0) written += count / 2
        if (count != bytes.size) throw IOException("Incomplete AudioTrack write ($count)")
        return queuedBytes
    }

    @Synchronized
    override fun flush(): Int {
        if (released) return 0
        val discarded = queuedBytes
        track.pause()
        track.flush()
        written = 0
        lastHead = 0
        headWrap = 0
        upsampler = Pcm24To48()
        track.play()
        return discarded
    }

    @Synchronized
    override fun close() {
        if (released) return
        released = true
        try {
            track.pause()
            track.flush()
            track.stop()
        } finally {
            track.release()
        }
    }
}

/**
 * Start capture on the first read, so VM lookup and admission cannot queue pre-call audio.
 *
 * @param deviceRate the rate the microphone is opened at: 24000, 48000 (decimated here) or 16000
 *   (resampled here with [Pcm16To24]). Use the rate the device's microphone really runs at, from
 *   [nativeInputRate], so Android does not resample it on the way.
 * @param fixedInputLatencyMs a known delay from the microphone to [nextFrame]. Null (the default)
 *   measures it from AudioRecord timestamps, and uses 0 until the device reports one.
 */
class AndroidMic24kCapture(
    private val deviceRate: Int = 24000,
    private val fixedInputLatencyMs: Long? = null,
) : VoicePcmSource, java.io.Closeable {
    init {
        require(deviceRate == 16000 || deviceRate == 24000 || deviceRate == 48000)
        require(fixedInputLatencyMs == null || fixedInputLatencyMs in 0L..VoiceCall.MAX_DEVICE_LATENCY_MS)
    }
    private val latency = LatencyMeter(fallbackMs = 0L)
    private val stamp = AudioTimestamp()
    @Volatile private var framesRead = 0L

    /** How long ago the newest frame read was captured. */
    override val inputLatencyMs: Long
        get() = fixedInputLatencyMs ?: latency.value { measureInputLatency() }

    private fun measureInputLatency(): Long? = synchronized(this) {
        if (closed || !started) return null
        if (record.getTimestamp(stamp, AudioTimestamp.TIMEBASE_MONOTONIC) != AudioRecord.SUCCESS) return null
        val capturedAt = stamp.nanoTime + (framesRead - stamp.framePosition) * 1_000_000_000 / deviceRate
        ((System.nanoTime() - capturedAt) / 1_000_000).takeIf { it >= 0 }
    }
    override val realtime = true
    /** Bytes read per 20 ms frame at [deviceRate]. */
    private val readBytes = FRAME * deviceRate / 24000
    private val decimator = if (deviceRate == 48000) Pcm48To24() else null
    private val upsampler = if (deviceRate == 16000) Pcm16To24() else null
    private val minBuf = AudioRecord.getMinBufferSize(deviceRate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
    @SuppressLint("MissingPermission")
    private val record = AudioRecord(
        MediaRecorder.AudioSource.VOICE_RECOGNITION, deviceRate, AudioFormat.CHANNEL_IN_MONO,
        AudioFormat.ENCODING_PCM_16BIT, maxOf(minBuf, QUEUE * deviceRate / 24000),
    ).apply {
        if (state != AudioRecord.STATE_INITIALIZED) {
            release()
            throw IOException("AudioRecord initialization failed")
        }
    }
    private var started = false
    private var closed = false

    override suspend fun nextFrame(): ByteArray = withContext(Dispatchers.IO) {
        synchronized(this@AndroidMic24kCapture) {
            check(!closed)
            if (!started) {
                record.startRecording()
                started = true
            }
        }
        if (record.recordingState != AudioRecord.RECORDSTATE_RECORDING) throw IOException("Microphone stopped")
        val frame = ByteArray(readBytes)
        val count = record.read(frame, 0, frame.size, AudioRecord.READ_BLOCKING)
        if (count <= 0 || count % 2 != 0) throw IOException("AudioRecord read failed ($count)")
        framesRead += count / 2
        val bytes = if (count == frame.size) frame else frame.copyOf(count)
        decimator?.feed(bytes) ?: upsampler?.feed(bytes) ?: bytes
    }

    @Synchronized
    override fun close() {
        if (closed) return
        closed = true
        try { if (started) record.stop() } finally { record.release() }
    }

    companion object {
        /**
         * The rate the device's microphone runs at for this capture, read from Android's recording
         * configuration (API 29+) by opening it for a moment. Null when it cannot be told. Call it
         * while no capture of yours is open.
         */
        @SuppressLint("MissingPermission")
        fun nativeInputRate(): Int? {
            if (android.os.Build.VERSION.SDK_INT < 29) return null
            val probe = runCatching {
                AudioRecord(
                    MediaRecorder.AudioSource.VOICE_RECOGNITION, 24000, AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    AudioRecord.getMinBufferSize(24000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT),
                )
            }.getOrNull() ?: return null
            return try {
                if (probe.state != AudioRecord.STATE_INITIALIZED) return null
                probe.startRecording()
                // The configuration is reported once audio flows.
                probe.read(ByteArray(FRAME), 0, FRAME, AudioRecord.READ_BLOCKING)
                probe.activeRecordingConfiguration?.format?.sampleRate?.takeIf { it > 0 }
            } catch (_: Exception) {
                null
            } finally {
                runCatching { probe.stop() }
                probe.release()
            }
        }

        /** The [AndroidMic24kCapture] deviceRate for a microphone running at [native]. */
        fun captureRateFor(native: Int?): Int = when (native) {
            16000 -> 16000
            48000 -> 48000
            else -> 24000
        }
    }
}

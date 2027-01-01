package io.github.muserooms.muse.video

import android.media.MediaCodec
import android.media.MediaFormat
import android.util.Log
import android.view.Surface
import io.github.muserooms.muse.rtc.RtpCodec
import io.github.muserooms.muse.rtc.VideoH264Sink
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Lets only frames through that the decoder can draw. Each frame builds on the ones before it, so once one is
 * lost the rest wait for the next keyframe: the picture stands still for a moment instead of breaking up.
 */
internal class KeyframeGate {
    private val lost = AtomicLong()
    @Volatile var waiting = true
        private set
    val dropped get() = lost.get()

    fun reset() { waiting = true }

    /** Whether to decode a frame; one that has to wait for a keyframe counts as dropped. */
    fun admits(keyframe: Boolean): Boolean {
        if (!waiting || keyframe) return true
        lost.incrementAndGet()
        return false
    }

    /** What became of an admitted frame: the decoder [took] it, or had no room for it. */
    fun offered(took: Boolean) {
        waiting = !took
        if (!took) lost.incrementAndGet()
    }
}

/** What a decoder has to know of the stream before its first picture: the last SPS and PPS that came. */
internal class StreamParameters {
    /** What one access unit brought: a [keyframe], and an SPS or PPS that is [new]. */
    data class Seen(val keyframe: Boolean, val new: Boolean)

    var sps: ByteArray? = null
        private set
    var pps: ByteArray? = null
        private set

    fun read(accessUnit: ByteArray): Seen {
        var keyframe = false
        var new = false
        for (nal in RtpCodec.splitAnnexBNals(accessUnit)) {
            if (nal.isEmpty()) continue
            when (nal[0].toInt() and 0x1F) {
                IDR -> keyframe = true
                SPS -> if (!nal.contentEquals(sps)) { sps = nal; new = true }
                PPS -> if (!nal.contentEquals(pps)) { pps = nal; new = true }
            }
        }
        return Seen(keyframe, new)
    }

    fun forget() {
        sps = null
        pps = null
    }

    private companion object {
        const val IDR = 5
        const val SPS = 7
        const val PPS = 8
    }
}

/**
 * Low-latency Annex-B H.264 decoder using Android MediaCodec (hardware OMX.MTK.VIDEO.DECODER.AVC on Echo Show 5)
 * rendering directly to a TextureView Surface with zero-copy GPU output.
 */
class AndroidH264SurfaceDecoder(
    private val onFirstFrameRendered: (width: Int, height: Int) -> Unit = { _, _ -> },
    private val onVideoSizeChanged: (width: Int, height: Int) -> Unit = { _, _ -> },
) : VideoH264Sink {
    companion object {
        private const val TAG = "MuseH264"
        /** The size to begin with when the stream does not tell its own. */
        private const val FIRST_SIZE = 480
        private const val INPUT_WAIT_US = 15_000L
        private const val FRAME_US = 33_333L
    }

    private val lock = Any()
    private var surface: Surface? = null
    private var codec: MediaCodec? = null
    private var configuredWidth = 0
    private var configuredHeight = 0
    private val parameters = StreamParameters()
    private var ptsUs = 0L
    private val gate = KeyframeGate()
    private val firstFrameNotified = AtomicBoolean(false)
    val decodedFrames = AtomicInteger(0)

    override val needsKeyframe: Boolean
        get() = gate.waiting || surface == null

    /** Frames not shown: the decoder had no room, or they came before the keyframe they needed. */
    override val dropped get() = gate.dropped

    fun attachSurface(newSurface: Surface?) = synchronized(lock) {
        if (surface === newSurface) return
        releaseCodecLocked()
        surface = newSurface
        gate.reset()
        firstFrameNotified.set(false)
    }

    fun resetSession() = synchronized(lock) {
        releaseCodecLocked()
        parameters.forget()
        ptsUs = 0L
        gate.reset()
        firstFrameNotified.set(false)
        decodedFrames.set(0)
    }

    fun release() = synchronized(lock) {
        releaseCodecLocked()
        surface = null
    }

    private fun releaseCodecLocked() {
        val c = codec
        codec = null
        configuredWidth = 0
        configuredHeight = 0
        if (c != null) {
            try {
                c.stop()
            } catch (_: Exception) {
            }
            try {
                c.release()
            } catch (_: Exception) {
            }
        }
    }

    private fun configureCodecLocked(surf: Surface, sps: ByteArray, pps: ByteArray, width: Int, height: Int): Boolean {
        releaseCodecLocked()
        return try {
            val w = width.coerceIn(64, 1920)
            val h = height.coerceIn(64, 1920)
            val fmt = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, w, h)
            fmt.setByteBuffer("csd-0", ByteBuffer.wrap(RtpCodec.START_CODE + sps))
            fmt.setByteBuffer("csd-1", ByteBuffer.wrap(RtpCodec.START_CODE + pps))
            fmt.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 512 * 1024)
            val dec = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            codec = dec
            dec.configure(fmt, surf, null, 0)
            dec.start()
            configuredWidth = w
            configuredHeight = h
            Log.i(TAG, "MediaCodec AVC configured ${w}x${h} (${dec.name})")
            onVideoSizeChanged(w, h)
            true
        } catch (e: Exception) {
            Log.e(TAG, "Failed to configure MediaCodec AVC: ${e.message}")
            releaseCodecLocked()
            false
        }
    }

    override fun writeUnit(accessUnit: ByteArray, size: Pair<Int, Int>?) {
        if (accessUnit.isEmpty()) return
        synchronized(lock) {
            val surf = surface ?: return
            val seen = parameters.read(accessUnit)
            if (!prepareLocked(surf, seen, size ?: RtpCodec.spsDimensions(accessUnit))) {
                gate.reset()
                return
            }
            if (!gate.admits(seen.keyframe)) return

            val dec = codec ?: return
            try {
                gate.offered(feedLocked(dec, accessUnit, seen.keyframe))
                drawLocked(dec)
            } catch (e: Exception) {
                Log.w(TAG, "MediaCodec decode error (${e.message}); resetting for next keyframe")
                releaseCodecLocked()
                gate.reset()
            }
        }
    }

    /** Sets the decoder up for the first picture, or for one of another size; false while it cannot be. */
    private fun prepareLocked(surf: Surface, seen: StreamParameters.Seen, size: Pair<Int, Int>?): Boolean {
        val width = size?.first ?: configuredWidth.takeIf { it > 0 } ?: FIRST_SIZE
        val height = size?.second ?: configuredHeight.takeIf { it > 0 } ?: FIRST_SIZE
        val resized = seen.new && (width != configuredWidth || height != configuredHeight)
        if (codec != null && !resized) return true
        val sps = parameters.sps
        val pps = parameters.pps
        if (sps == null || pps == null || !seen.keyframe) return false
        return configureCodecLocked(surf, sps, pps, width, height)
    }

    /** Gives the decoder a frame; false when it had no room for it. */
    private fun feedLocked(dec: MediaCodec, accessUnit: ByteArray, keyframe: Boolean): Boolean {
        val index = dec.dequeueInputBuffer(INPUT_WAIT_US)
        if (index < 0) return false
        val buffer = dec.getInputBuffer(index)
        if (buffer == null || buffer.capacity() < accessUnit.size) {
            dec.queueInputBuffer(index, 0, 0, ptsUs, 0)
            return false
        }
        buffer.clear()
        buffer.put(accessUnit)
        dec.queueInputBuffer(index, 0, accessUnit.size, ptsUs, if (keyframe) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0)
        ptsUs += FRAME_US
        return true
    }

    /** Puts every picture that is ready on the surface. */
    private fun drawLocked(dec: MediaCodec) {
        val info = MediaCodec.BufferInfo()
        while (true) {
            val index = dec.dequeueOutputBuffer(info, 0L)
            when {
                index >= 0 -> {
                    dec.releaseOutputBuffer(index, true)
                    decodedFrames.incrementAndGet()
                    if (firstFrameNotified.compareAndSet(false, true)) onFirstFrameRendered(configuredWidth, configuredHeight)
                }
                index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> resizedLocked(dec.outputFormat)
                else -> return
            }
        }
    }

    private fun resizedLocked(format: MediaFormat) {
        val width = format.getInteger(MediaFormat.KEY_WIDTH)
        val height = format.getInteger(MediaFormat.KEY_HEIGHT)
        if (width <= 0 || height <= 0) return
        configuredWidth = width
        configuredHeight = height
        onVideoSizeChanged(width, height)
    }
}

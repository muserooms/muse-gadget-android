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
    }

    private val lock = Any()
    private var surface: Surface? = null
    private var codec: MediaCodec? = null
    private var configuredWidth = 0
    private var configuredHeight = 0
    private var lastSps: ByteArray? = null
    private var lastPps: ByteArray? = null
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
        lastSps = null
        lastPps = null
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
            val nals = RtpCodec.splitAnnexBNals(accessUnit)
            var hasIdr = false
            var spsChanged = false
            for (nal in nals) {
                if (nal.isEmpty()) continue
                when (nal[0].toInt() and 0x1F) {
                    5 -> hasIdr = true
                    7 -> {
                        if (lastSps == null || !lastSps!!.contentEquals(nal)) {
                            lastSps = nal
                            spsChanged = true
                        }
                    }
                    8 -> {
                        if (lastPps == null || !lastPps!!.contentEquals(nal)) {
                            lastPps = nal
                            spsChanged = true
                        }
                    }
                }
            }

            val parsedSize = size ?: RtpCodec.spsDimensions(accessUnit)
            val targetW = parsedSize?.first ?: configuredWidth.takeIf { it > 0 } ?: 480
            val targetH = parsedSize?.second ?: configuredHeight.takeIf { it > 0 } ?: 480

            if (codec == null || (spsChanged && (targetW != configuredWidth || targetH != configuredHeight))) {
                val sps = lastSps
                val pps = lastPps
                if (sps == null || pps == null || !hasIdr) {
                    gate.reset()
                    return
                }
                if (!configureCodecLocked(surf, sps, pps, targetW, targetH)) {
                    gate.reset()
                    return
                }
            }

            if (!gate.admits(hasIdr)) return

            val dec = codec ?: return
            try {
                val inIdx = dec.dequeueInputBuffer(15_000L)
                var took = false
                if (inIdx >= 0) {
                    val inBuf = dec.getInputBuffer(inIdx)
                    if (inBuf != null && inBuf.capacity() >= accessUnit.size) {
                        inBuf.clear()
                        inBuf.put(accessUnit)
                        val flags = if (hasIdr) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
                        dec.queueInputBuffer(inIdx, 0, accessUnit.size, ptsUs, flags)
                        ptsUs += 33_333L
                        took = true
                    } else {
                        dec.queueInputBuffer(inIdx, 0, 0, ptsUs, 0)
                    }
                }
                gate.offered(took)

                val info = MediaCodec.BufferInfo()
                while (true) {
                    val outIdx = dec.dequeueOutputBuffer(info, 0L)
                    when {
                        outIdx >= 0 -> {
                            dec.releaseOutputBuffer(outIdx, true)
                            decodedFrames.incrementAndGet()
                            if (firstFrameNotified.compareAndSet(false, true)) {
                                onFirstFrameRendered(configuredWidth, configuredHeight)
                            }
                        }
                        outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            val of = dec.outputFormat
                            val w = of.getInteger(MediaFormat.KEY_WIDTH)
                            val h = of.getInteger(MediaFormat.KEY_HEIGHT)
                            if (w > 0 && h > 0) {
                                configuredWidth = w
                                configuredHeight = h
                                onVideoSizeChanged(w, h)
                            }
                        }
                        else -> break
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "MediaCodec decode error (${e.message}); resetting for next keyframe")
                releaseCodecLocked()
                gate.reset()
            }
        }
    }
}

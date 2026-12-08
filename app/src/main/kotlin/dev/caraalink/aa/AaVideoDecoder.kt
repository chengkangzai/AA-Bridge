package dev.caraalink.aa

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.util.Log
import android.view.Surface
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * Minimal H.264 Annex-B decoder for the AA video channel's raw NAL bytes,
 * rendering straight to a [Surface]. Standard [MediaCodec] usage (not part
 * of any reverse-engineered protocol) -- each [feed] call is one AA
 * `MEDIA_MESSAGE_DATA` frame's payload after the 8-byte timestamp is
 * stripped (see [AaSessionProbe.videoSink]). A frame containing inline
 * SPS/PPS + IDR NALs (AA's first frame) initializes the decoder without
 * needing CSD buffers, same as any Annex-B keyframe.
 */
class AaVideoDecoder(private val width: Int, private val height: Int) {

    private var codec: MediaCodec? = null
    private var thread: HandlerThread? = null
    private var freeInputs = LinkedBlockingQueue<Int>()

    @Synchronized
    fun start(surface: Surface) {
        stop()
        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height)
        val c = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
            c.codecInfo.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC)
                .isFeatureSupported(MediaCodecInfo.CodecCapabilities.FEATURE_LowLatency)
        ) {
            format.setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
        }
        val inputs = LinkedBlockingQueue<Int>()
        val t = HandlerThread("AaVideoDecoder", Process.THREAD_PRIORITY_URGENT_DISPLAY).also { it.start() }
        // Async mode shows each frame as soon as it's decoded, instead of when the next frame is fed in.
        c.setCallback(object : MediaCodec.Callback() {
            override fun onInputBufferAvailable(codec: MediaCodec, index: Int) {
                inputs.offer(index)
            }

            override fun onOutputBufferAvailable(codec: MediaCodec, index: Int, info: MediaCodec.BufferInfo) {
                runCatching { codec.releaseOutputBuffer(index, true) }
            }

            override fun onError(codec: MediaCodec, e: MediaCodec.CodecException) {
                Log.w(TAG, "decoder error", e)
            }

            override fun onOutputFormatChanged(codec: MediaCodec, format: MediaFormat) {}
        }, Handler(t.looper))
        c.configure(format, surface, null, 0)
        c.start()
        codec = c
        thread = t
        freeInputs = inputs
    }

    /**
     * Called (from the feed thread) when a frame had to be dropped, so the
     * session can ask the phone for a fresh keyframe instead of waiting for
     * the stream's own next one.
     */
    @Volatile
    var onKeyframeNeeded: (() -> Unit)? = null

    /**
     * Set after a dropped frame: every later P-frame references it, so
     * decoding them paints smeared blocks until the next IDR. Skip them
     * instead and hold the last good picture until a keyframe arrives.
     */
    @Volatile
    private var waitingForKeyframe = false
    private var skippedSince = 0L
    private var skippedCount = 0

    @Synchronized
    fun feed(timestampUs: Long, nal: ByteArray) {
        val c = codec ?: return
        dev.caraalink.diagnostics.PerfStats.recordAaFrame(nal.size)
        val kind = nalKind(nal)
        if (waitingForKeyframe) {
            if (kind == NalKind.OTHER) {
                skippedCount++
                dev.caraalink.diagnostics.PerfStats.aaFramesSkipped++
                return
            }
            if (kind == NalKind.IDR) {
                Log.i(TAG, "keyframe after drop: skipped $skippedCount frames in ${System.currentTimeMillis() - skippedSince} ms")
                dev.caraalink.diagnostics.PerfStats.aaRecoveries++
                waitingForKeyframe = false
            }
        }
        try {
            // The phone's own screen turning on stalls the shared hardware
            // decoder for up to ~400 ms (confirmed in a real drive log).
            // Wait it out rather than dropping after a few ms: frames queue
            // briefly and catch up, with no corruption.
            val index = freeInputs.poll(INPUT_WAIT_MS, TimeUnit.MILLISECONDS) ?: run {
                dev.caraalink.diagnostics.PerfStats.aaDecoderMisses++
                if (kind != NalKind.CONFIG) startWaitingForKeyframe()
                return
            }
            val buffer = c.getInputBuffer(index) ?: return
            buffer.clear()
            buffer.put(nal)
            c.queueInputBuffer(index, 0, nal.size, timestampUs, 0)
        } catch (e: Exception) {
            Log.w(TAG, "feed failed", e)
        }
    }

    private fun startWaitingForKeyframe() {
        if (!waitingForKeyframe) {
            waitingForKeyframe = true
            skippedSince = System.currentTimeMillis()
            skippedCount = 0
        }
        runCatching { onKeyframeNeeded?.invoke() }
    }

    private enum class NalKind { CONFIG, IDR, OTHER }

    /** Classifies an Annex-B buffer by its NAL types: SPS/PPS (7/8), IDR (5) or anything else. */
    private fun nalKind(nal: ByteArray): NalKind {
        var config = false
        var i = 0
        while (i < nal.size - 3) {
            if (nal[i] == 0.toByte() && nal[i + 1] == 0.toByte() &&
                (nal[i + 2] == 1.toByte() || (nal[i + 2] == 0.toByte() && nal[i + 3] == 1.toByte()))
            ) {
                val headerAt = if (nal[i + 2] == 1.toByte()) i + 3 else i + 4
                if (headerAt >= nal.size) break
                when (nal[headerAt].toInt() and 0x1F) {
                    5 -> return NalKind.IDR
                    7, 8 -> config = true
                }
                i = headerAt
            } else {
                i++
            }
        }
        return if (config) NalKind.CONFIG else NalKind.OTHER
    }

    @Synchronized
    fun stop() {
        codec?.let {
            runCatching { it.stop() }
            runCatching { it.release() }
        }
        codec = null
        thread?.quitSafely()
        thread = null
    }

    private companion object {
        const val TAG = "AaVideoDecoder"
        const val INPUT_WAIT_MS = 500L
    }
}

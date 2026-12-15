package me.karansuthar.clauderemote.ui

import android.media.MediaCodec
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.view.Surface
import java.nio.ByteBuffer
import java.util.ArrayDeque

/**
 * Hardware H.264 decoding of the desktop stream onto [surface], tuned for latency: each
 * access unit goes in as it arrives and each decoded frame is shown at once (no clock).
 * [onSize] gets the video size when it's known or changes. Feed with [decode] from any thread.
 */
class DesktopDecoder(
    private val surface: Surface,
    private val onSize: (Int, Int) -> Unit,
    private val onError: (String) -> Unit,
) {
    private val thread = HandlerThread("desktop-decoder").apply { start() }
    private val handler = Handler(thread.looper)
    private var codec: MediaCodec? = null
    private var sps: ByteArray? = null
    private val frames = ArrayDeque<ByteArray>()
    private val inputs = ArrayDeque<Int>()
    @Volatile private var released = false
    private var lowLatency = true

    private var received = 0

    fun decode(accessUnit: ByteArray) {
        if (released) return
        if (received++ % 300 == 0) Log.d(TAG, "frame $received (${accessUnit.size} bytes), decoder ${if (codec != null) "running" else "waiting for a keyframe"}")
        handler.post { onFrame(accessUnit) }
    }

    fun release() {
        released = true
        handler.post {
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            codec = null
            thread.quitSafely()
        }
    }

    private fun onFrame(au: ByteArray) {
        val nals = nalUnits(au)
        val newSps = nals.firstOrNull { it.type == 7 }
        // A new stream (another size, or the first one): start a decoder configured from it.
        if (newSps != null && (codec == null || !newSps.bytes.contentEquals(sps))) {
            val pps = nals.firstOrNull { it.type == 8 } ?: return
            try {
                start(newSps.bytes, pps.bytes)
            } catch (e: Exception) {
                // Not a size or profile this phone decodes: say so instead of crashing.
                runCatching { codec?.release() }
                codec = null
                sps = newSps.bytes
                val (w, h) = spsSize(newSps.bytes) ?: (0 to 0)
                onError("This phone can't decode the desktop at ${w}×$h. Pick a smaller resolution in Display settings.")
                return
            }
        }
        if (codec == null) return   // wait for a keyframe
        // Behind (a slow decoder or a burst after a stall): drop all but the newest few.
        while (frames.size > 6) frames.poll()
        frames.add(au)
        feed()
    }

    private fun start(spsBytes: ByteArray, ppsBytes: ByteArray) {
        runCatching { codec?.stop() }
        runCatching { codec?.release() }
        codec = null
        frames.clear()
        inputs.clear()
        val (w, h) = spsSize(spsBytes) ?: (1920 to 1080)
        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, w, h).apply {
            setByteBuffer("csd-0", ByteBuffer.wrap(spsBytes))
            setByteBuffer("csd-1", ByteBuffer.wrap(ppsBytes))
            if (Build.VERSION.SDK_INT >= 30 && lowLatency) setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
        }
        val c = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        c.setCallback(
            object : MediaCodec.Callback() {
                override fun onInputBufferAvailable(mc: MediaCodec, index: Int) {
                    if (mc !== codec) return
                    inputs.add(index)
                    feed()
                }

                override fun onOutputBufferAvailable(mc: MediaCodec, index: Int, info: MediaCodec.BufferInfo) {
                    if (mc !== codec) return
                    runCatching { mc.releaseOutputBuffer(index, true) }
                }

                override fun onOutputFormatChanged(mc: MediaCodec, format: MediaFormat) {
                    val cw = format.getIntegerOrNull("crop-right")?.let { r -> r - (format.getIntegerOrNull("crop-left") ?: 0) + 1 }
                    val ch = format.getIntegerOrNull("crop-bottom")?.let { b -> b - (format.getIntegerOrNull("crop-top") ?: 0) + 1 }
                    onSize(cw ?: format.getInteger(MediaFormat.KEY_WIDTH), ch ?: format.getInteger(MediaFormat.KEY_HEIGHT))
                }

                override fun onError(mc: MediaCodec, e: MediaCodec.CodecException) {
                    // Start again from the next keyframe.
                    if (mc === codec) sps = null
                }
            },
            handler,
        )
        try {
            c.configure(format, surface, null, 0)
        } catch (e: IllegalArgumentException) {
            // Some decoders reject the low-latency key: try once without it.
            if (!lowLatency) { c.release(); throw e }
            lowLatency = false
            c.release()
            return start(spsBytes, ppsBytes)
        }
        c.start()
        Log.d(TAG, "decoder started: ${w}x$h, low latency $lowLatency")
        codec = c
        sps = spsBytes
        onSize(w, h)
    }

    private fun feed() {
        val c = codec ?: return
        while (inputs.isNotEmpty() && frames.isNotEmpty()) {
            val index = inputs.poll()!!
            val au = frames.poll()!!
            try {
                val buf = c.getInputBuffer(index) ?: continue
                buf.clear()
                if (au.size > buf.capacity()) continue
                buf.put(au)
                c.queueInputBuffer(index, 0, au.size, System.nanoTime() / 1000, 0)
            } catch (_: IllegalStateException) {
                return
            }
        }
    }

    private class Nal(val type: Int, val bytes: ByteArray)

    /** The NAL units of an Annex B access unit, each with its 4-byte start code. */
    private fun nalUnits(au: ByteArray): List<Nal> {
        val starts = ArrayList<Int>()   // index of each NAL's first byte after the start code
        var i = 0
        while (i + 3 <= au.size) {
            if (au[i] == 0.toByte() && au[i + 1] == 0.toByte() && au[i + 2] == 1.toByte()) {
                starts.add(i + 3)
                i += 3
            } else {
                i++
            }
        }
        return starts.mapIndexed { n, start ->
            var end = if (n + 1 < starts.size) starts[n + 1] - 3 else au.size
            if (n + 1 < starts.size && end > start && au[end - 1] == 0.toByte()) end--   // 4-byte start code
            val body = au.copyOfRange(start, end)
            Nal(if (body.isEmpty()) 0 else body[0].toInt() and 0x1f, byteArrayOf(0, 0, 0, 1) + body)
        }
    }

    private fun MediaFormat.getIntegerOrNull(key: String) = if (containsKey(key)) getInteger(key) else null

    companion object {
        private const val TAG = "DesktopDecoder"

        /**
         * The largest size up to [width]×[height], same shape, that this phone's H.264 decoder
         * takes (a portrait 1080×2400 is too tall for many). Even dimensions.
         */
        fun fit(width: Int, height: Int): Pair<Int, Int> {
            val caps = runCatching {
                MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
                    .filter { !it.isEncoder && MediaFormat.MIMETYPE_VIDEO_AVC in it.supportedTypes.map(String::lowercase) }
                    .sortedBy { if (Build.VERSION.SDK_INT >= 29 && !it.isHardwareAccelerated) 1 else 0 }
                    .firstOrNull()?.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC)?.videoCapabilities
            }.getOrNull() ?: return width to height
            var f = 1.0
            while (f > 0.2) {
                val w = ((width * f).toInt() / 16) * 16
                val h = ((height * f).toInt() / 2) * 2
                if (w > 0 && h > 0 && runCatching { caps.isSizeSupported(w, h) }.getOrDefault(false)) return w to h
                f -= 0.05
            }
            return width to height
        }

        /** Width and height from an SPS (with start code), or null when it can't be read. */
        fun spsSize(sps: ByteArray): Pair<Int, Int>? = runCatching {
            // Strip the start code and emulation-prevention bytes, then read the fields.
            val raw = sps.copyOfRange(5, sps.size)
            val rbsp = ArrayList<Byte>(raw.size)
            var zeros = 0
            for (b in raw) {
                if (zeros >= 2 && b == 3.toByte()) { zeros = 0; continue }
                rbsp.add(b)
                zeros = if (b == 0.toByte()) zeros + 1 else 0
            }
            val r = BitReader(rbsp.toByteArray())
            val profile = r.bits(8)
            r.bits(16)            // constraint flags, level
            r.ue()                // seq_parameter_set_id
            var chroma = 1
            if (profile in intArrayOf(100, 110, 122, 244, 44, 83, 86, 118, 128, 138, 139, 134, 135)) {
                chroma = r.ue()
                if (chroma == 3) r.bits(1)
                r.ue(); r.ue()    // bit depths
                r.bits(1)
                if (r.bits(1) == 1) error("scaling matrices")
            }
            r.ue()                // log2_max_frame_num
            when (r.ue()) {       // pic_order_cnt_type
                0 -> r.ue()
                1 -> { r.bits(1); r.se(); r.se(); repeat(r.ue()) { r.se() } }
            }
            r.ue()                // max_num_ref_frames
            r.bits(1)
            val wMbs = r.ue() + 1
            val hMapUnits = r.ue() + 1
            val frameMbsOnly = r.bits(1)
            if (frameMbsOnly == 0) r.bits(1)
            r.bits(1)
            var w = wMbs * 16
            var h = hMapUnits * 16 * (2 - frameMbsOnly)
            if (r.bits(1) == 1) {   // cropping
                val l = r.ue(); val rt = r.ue(); val t = r.ue(); val b = r.ue()
                val cx = if (chroma == 0) 1 else 2
                val cy = (if (chroma == 1) 2 else 1) * (2 - frameMbsOnly)
                w -= (l + rt) * cx
                h -= (t + b) * cy
            }
            w to h
        }.getOrNull()
    }

    private class BitReader(private val data: ByteArray) {
        private var pos = 0
        fun bits(n: Int): Int {
            var v = 0
            repeat(n) {
                val byte = data[pos / 8].toInt()
                v = (v shl 1) or ((byte shr (7 - pos % 8)) and 1)
                pos++
            }
            return v
        }
        fun ue(): Int {
            var zeros = 0
            while (bits(1) == 0) zeros++
            return (1 shl zeros) - 1 + if (zeros > 0) bits(zeros) else 0
        }
        fun se(): Int = ue().let { if (it % 2 == 1) (it + 1) / 2 else -(it / 2) }
    }
}

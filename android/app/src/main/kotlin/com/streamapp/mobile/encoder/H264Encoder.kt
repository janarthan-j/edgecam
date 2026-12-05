package com.streamapp.mobile.encoder

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.view.Surface
import java.nio.ByteBuffer

/**
 * H.264 hardware encoder using MediaCodec in asynchronous mode.
 *
 * Pipeline:
 *   CameraX → [Surface provided by this class] → MediaCodec → NAL units → callback
 *
 * Zero-copy: the encoder's input Surface is passed directly to CameraX so frames
 * never touch the CPU.
 */
class H264Encoder(
    private val width: Int,
    private val height: Int,
    private val fps: Int,
    private var bitrate: Int,
    private val onSps: (ByteArray) -> Unit,
    private val onPps: (ByteArray) -> Unit,
    private val onNalUnit: (ByteArray, Long) -> Unit,
    private val onError: (String) -> Unit
) {

    companion object {
        private const val TAG = "H264Encoder"
        private const val MIME = "video/avc"

        // NAL unit start codes
        private val START_CODE_3 = byteArrayOf(0x00, 0x00, 0x01)
        private val START_CODE_4 = byteArrayOf(0x00, 0x00, 0x00, 0x01)
    }

    private var codec: MediaCodec? = null
    private var inputSurface: Surface? = null
    private var callbackThread: HandlerThread? = null

    @Volatile private var running = false

    // SPS/PPS stored for reconnection scenarios
    var lastSps: ByteArray? = null; private set
    var lastPps: ByteArray? = null; private set

    /**
     * Creates and configures the MediaCodec encoder.
     * @return The input Surface that camera frames should be rendered into.
     */
    fun prepare(): Surface {
        val encoder = MediaCodec.createEncoderByType(MIME)
        val encoderCaps = encoder.codecInfo
            .getCapabilitiesForType(MIME)
            .encoderCapabilities

        val bitrateMode = if (encoderCaps.isBitrateModeSupported(
                MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR))
            MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR
        else
            MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR

        val format = MediaFormat.createVideoFormat(MIME, width, height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT,
                MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
            setInteger(MediaFormat.KEY_FRAME_RATE, fps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)   // IDR every 1 s
            setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)       // no B-frames — zero reorder delay
            // Prepend SPS+PPS before every IDR so a player can decode immediately
            // on connect without waiting for a separate codec-config packet
            setInteger("prepend-sps-pps-to-idr-frames", 1)
            // Do NOT set KEY_PROFILE — most hardware encoders reject it and throw
            // IllegalArgumentException from native_configure.
            // Realtime / low-latency encoding hints
            setInteger(MediaFormat.KEY_PRIORITY, 0)         // realtime
            setInteger(MediaFormat.KEY_LATENCY, 0)          // min encoder latency (API 28+)
            // KEY_LOW_LATENCY is a separate vendor extension on some Qualcomm/MTK chips
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
                setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
            }
            // CBR is preferred for streaming but not universally supported; fall back to VBR.
            setInteger(MediaFormat.KEY_BITRATE_MODE, bitrateMode)
        }

        // Run callbacks on a dedicated background thread so socket writes in
        // onOutputBufferAvailable never land on the main thread.
        val thread = HandlerThread("H264Encoder-cb").also {
            it.start()
            callbackThread = it
        }

        encoder.setCallback(object : MediaCodec.Callback() {
            override fun onInputBufferAvailable(codec: MediaCodec, index: Int) {
                // Surface mode — encoder pulls directly from Surface; this is never called
            }

            override fun onOutputBufferAvailable(
                codec: MediaCodec, index: Int, info: MediaCodec.BufferInfo
            ) {
                if (!running) return
                try {
                    val buf = codec.getOutputBuffer(index) ?: return
                    processOutputBuffer(buf, info)
                } catch (e: Exception) {
                    Log.e(TAG, "Output buffer error: ${e.message}")
                } finally {
                    codec.releaseOutputBuffer(index, false)
                }
            }

            override fun onError(codec: MediaCodec, e: MediaCodec.CodecException) {
                Log.e(TAG, "Codec error: ${e.message}")
                onError("Encoder error: ${e.message}")
            }

            override fun onOutputFormatChanged(codec: MediaCodec, format: MediaFormat) {
                Log.d(TAG, "Output format changed: $format")
                // SPS/PPS may be embedded in the CSD buffers here for some devices
                extractCsd(format)
            }
        }, Handler(thread.looper))  // ← callbacks run on H264Encoder-cb, not main thread

        try {
            encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        } catch (e: IllegalArgumentException) {
            // Some devices reject optional keys (KEY_MAX_B_FRAMES, KEY_LATENCY,
            // KEY_LOW_LATENCY, prepend-sps-pps-to-idr-frames, etc.). Retry with
            // only the keys every encoder is required to accept.
            Log.w(TAG, "configure failed with full format, retrying with minimal format: ${e.message}")
            val minimal = MediaFormat.createVideoFormat(MIME, width, height).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT,
                    MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
                setInteger(MediaFormat.KEY_FRAME_RATE, fps)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
                setInteger(MediaFormat.KEY_BITRATE_MODE, bitrateMode)
            }
            encoder.configure(minimal, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        }
        inputSurface = encoder.createInputSurface()

        // Must be true before start() — the HandlerThread can fire onOutputBufferAvailable
        // immediately after start(), before the next line in this thread executes.
        running = true
        codec = encoder
        encoder.start()
        Log.d(TAG, "Encoder started ${width}x${height} @ ${fps}fps  ${bitrate / 1000}kbps")

        return inputSurface!!
    }

    fun stop() {
        running = false
        try {
            codec?.signalEndOfInputStream()
            codec?.stop()
            codec?.release()
        } catch (e: Exception) {
            Log.e(TAG, "Stop error: ${e.message}")
        }
        codec = null
        inputSurface = null
        callbackThread?.quitSafely()
        callbackThread = null
    }

    /** Dynamically change the encoder bitrate without restarting. */
    fun updateBitrate(newBitrate: Int) {
        bitrate = newBitrate
        val params = android.os.Bundle().apply {
            putInt(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, newBitrate)
        }
        try { codec?.setParameters(params) } catch (e: Exception) {
            Log.w(TAG, "setParameters failed: ${e.message}")
        }
    }

    /** Request an instantaneous decoder refresh (IDR) frame immediately. */
    fun requestKeyFrame() {
        val params = android.os.Bundle().apply {
            putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
        }
        try { codec?.setParameters(params) } catch (e: Exception) {
            Log.w(TAG, "requestKeyFrame failed: ${e.message}")
        }
    }

    // ── Output Processing ────────────────────────────────────────────────

    private fun processOutputBuffer(buf: ByteBuffer, info: MediaCodec.BufferInfo) {
        if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) {
            // Codec-specific data: SPS + PPS concatenated with start codes
            val raw = ByteArray(info.size)
            buf.position(info.offset)
            buf.get(raw, 0, info.size)
            parseCodecConfig(raw)
            return
        }

        if (info.size == 0) return

        val raw = ByteArray(info.size)
        buf.position(info.offset)
        buf.get(raw, 0, info.size)

        // The raw output may contain multiple NAL units separated by start codes.
        // When prepend-sps-pps-to-idr-frames=1 is honoured by the encoder,
        // SPS (type 7) and PPS (type 8) arrive as inline NALs in the same buffer
        // as the IDR — NOT via a separate BUFFER_FLAG_CODEC_CONFIG buffer.
        // We must call onSps/onPps here so the RTSP server gets the codec info
        // and the state transitions to "streaming".
        val pts = info.presentationTimeUs
        var paramsSentInBatch = false   // SPS/PPS already dispatched in this buffer?

        splitNalUnits(raw).forEach { nal ->
            if (nal.isEmpty()) return@forEach
            val nalType = nal[0].toInt() and 0x1F

            when (nalType) {
                7 -> {  // SPS — store and notify (inline delivery)
                    lastSps = nal
                    onSps(nal)
                    paramsSentInBatch = true
                }
                8 -> {  // PPS — store and notify (inline delivery)
                    lastPps = nal
                    onPps(nal)
                }
                5 -> {  // IDR — prepend SPS+PPS only if not already in this buffer
                    if (!paramsSentInBatch) {
                        lastSps?.let { onNalUnit(it, pts) }
                        lastPps?.let { onNalUnit(it, pts) }
                    }
                }
            }
            onNalUnit(nal, pts)
        }
    }

    private fun parseCodecConfig(data: ByteArray) {
        // Split on 3-byte or 4-byte start codes
        val nals = splitNalUnits(data)
        for (nal in nals) {
            if (nal.isEmpty()) continue
            val nalType = nal[0].toInt() and 0x1F
            when (nalType) {
                7 -> { lastSps = nal; onSps(nal) }
                8 -> { lastPps = nal; onPps(nal) }
            }
        }
    }

    private fun extractCsd(format: MediaFormat) {
        // Some devices put SPS/PPS in csd-0 / csd-1 instead of codec config buffers
        try {
            val csd0 = format.getByteBuffer("csd-0")
            val csd1 = format.getByteBuffer("csd-1")
            if (csd0 != null) {
                val bytes = ByteArray(csd0.remaining())
                csd0.get(bytes)
                parseCodecConfig(bytes)
            }
            if (csd1 != null) {
                val bytes = ByteArray(csd1.remaining())
                csd1.get(bytes)
                parseCodecConfig(bytes)
            }
        } catch (_: Exception) {}
    }

    /**
     * Splits a byte array containing multiple NAL units (delimited by
     * 3-byte or 4-byte start codes) into individual NAL unit byte arrays,
     * with start codes stripped.
     */
    private fun splitNalUnits(data: ByteArray): List<ByteArray> {
        val result = mutableListOf<ByteArray>()
        var start = -1
        var i = 0

        while (i < data.size) {
            val is4byte = i + 3 < data.size &&
                    data[i] == 0x00.toByte() && data[i+1] == 0x00.toByte() &&
                    data[i+2] == 0x00.toByte() && data[i+3] == 0x01.toByte()
            val is3byte = !is4byte && i + 2 < data.size &&
                    data[i] == 0x00.toByte() && data[i+1] == 0x00.toByte() &&
                    data[i+2] == 0x01.toByte()

            if (is4byte || is3byte) {
                if (start >= 0) {
                    result.add(data.copyOfRange(start, i))
                }
                start = i + if (is4byte) 4 else 3
                i = start
            } else {
                i++
            }
        }

        if (start >= 0 && start < data.size) {
            result.add(data.copyOfRange(start, data.size))
        }

        return result
    }
}

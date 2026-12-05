package com.streamapp.mobile.streaming

import android.content.Context
import android.graphics.SurfaceTexture
import android.util.Log
import androidx.lifecycle.LifecycleOwner
import com.streamapp.mobile.adaptive.AdaptiveController
import com.streamapp.mobile.camera.CameraManager
import com.streamapp.mobile.encoder.AacEncoder
import com.streamapp.mobile.encoder.H264Encoder
import com.streamapp.mobile.rtsp.AacRtpPacketizer
import com.streamapp.mobile.rtsp.RtpPacketizer
import com.streamapp.mobile.rtsp.RtspServer
import kotlinx.coroutines.*
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Orchestrates the full streaming pipeline in server mode:
 *
 *   CameraX → H264Encoder (Surface, zero-copy) → RtpPacketizer → RtspServer → Viewers
 *
 * The phone acts as an RTSP server. Viewers (VLC, ffplay, NVR…) connect
 * directly: rtsp://<phone-ip>:<port>/<streamPath>
 */
class StreamingPipeline(
    private val context: Context,
    private val lifecycleOwner: LifecycleOwner,
    private val onState: (String) -> Unit,
    private val onStats: (fps: Double, bitrateKbps: Int, dropped: Int) -> Unit,
    private val onError: (String) -> Unit,
    private val onServerUrl: (String) -> Unit = {},
    private val onViewerCount: (Int) -> Unit = {},
    private val onPreviewSize: (width: Int, height: Int, sensorOrientation: Int) -> Unit = { _, _, _ -> },
) {
    companion object {
        private const val TAG = "StreamingPipeline"
        private const val STATS_INTERVAL_MS = 1_000L
    }

    // Config
    private var resolution    = "720p"
    private var bitrate       = 1_500_000
    private var fps           = 25
    private var adaptiveBr    = true
    private var useBackCamera = true
    private var port          = 8554
    private var streamPath    = "camera1"
    private var secureLink    = false
    private var username      : String? = null
    private var password      : String? = null
    // Components
    private var cameraManager: CameraManager? = null
    private var encoder: H264Encoder? = null
    private var aacEncoder: AacEncoder? = null
    private var rtspServer: RtspServer? = null
    private var packetizer: RtpPacketizer? = null
    private var audioPacketizer: AacRtpPacketizer? = null
    private var adaptive: AdaptiveController? = null

    // Stats counters
    private val frameCount   = AtomicInteger(0)
    private val bytesCount   = AtomicLong(0)
    private val droppedCount = AtomicInteger(0)

    private val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private var statsJob: Job? = null

    // When set, Camera2 dual-surface is used so the viewfinder stays live
    // during streaming (encoder surface + Flutter preview texture simultaneously).
    private var previewSurfaceTexture: SurfaceTexture? = null

    // ── Public API ────────────────────────────────────────────────────────

    fun start(
        resolution: String,
        bitrate: Int,
        fps: Int,
        adaptiveBitrate: Boolean,
        useBackCamera: Boolean,
        port: Int,
        streamPath: String,
        secureLink: Boolean = false,
        username: String? = null,
        password: String? = null,
        previewSurfaceTexture: SurfaceTexture? = null,
    ) {
        this.resolution            = resolution
        this.bitrate               = bitrate
        this.fps                   = fps
        this.adaptiveBr            = adaptiveBitrate
        this.useBackCamera         = useBackCamera
        this.port                  = port
        this.streamPath            = streamPath
        this.secureLink            = secureLink
        this.username              = username
        this.password              = password
        this.previewSurfaceTexture = previewSurfaceTexture

        initComponents()
    }

    fun stop() {
        statsJob?.cancel()
        adaptive?.stop()
        rtspServer?.stop()
        aacEncoder?.stop()
        encoder?.stop()
        cameraManager?.release()

        adaptive       = null
        rtspServer     = null
        packetizer     = null
        audioPacketizer = null
        aacEncoder     = null
        encoder        = null
        cameraManager  = null
        spsBytes       = null
        ppsBytes       = null
        codecInfoSent  = false

        onState("idle")
        Log.d(TAG, "Pipeline stopped")
    }

    fun updateBitrate(newBitrate: Int) {
        bitrate = newBitrate
        encoder?.updateBitrate(newBitrate)
        adaptive?.setTargets(newBitrate, fps)
    }

    fun updateFps(newFps: Int) {
        fps = newFps
        adaptive?.setTargets(bitrate, newFps)
        encoder?.requestKeyFrame()
    }

    // ── Initialization ────────────────────────────────────────────────────

    private fun initComponents() {
        val (width, height) = resolutionDimensions()
        Log.d(TAG, "Starting pipeline: ${width}x${height} @ ${fps}fps  ${bitrate/1000}kbps  server-mode")

        // Optionally append a unique token to the path as a stream password.
        val activePath = if (secureLink) {
            val token = java.util.UUID.randomUUID().toString().replace("-", "").take(8)
            "${streamPath}_${token}"
        } else {
            streamPath
        }

        // RTSP server
        val server = RtspServer(
            port                 = port,
            streamPath           = activePath,
            username             = username?.takeIf { it.isNotEmpty() },
            password             = password?.takeIf { it.isNotEmpty() },
            onViewerCountChanged = { count -> onViewerCount(count) },
            onBindError          = { msg -> onError(msg) }
        )
        rtspServer = server
        server.start()

        // Announce local server URL immediately so UI can display it
        val ip  = RtspServer.getLocalIpAddress()
        val credentials = if (!username.isNullOrEmpty() && !password.isNullOrEmpty())
            "${java.net.URLEncoder.encode(username, "UTF-8")}:${java.net.URLEncoder.encode(password, "UTF-8")}@"
        else ""
        val url = "rtsp://$credentials$ip:$port/$activePath"
        onServerUrl(url)
        onState("ready")
        Log.d(TAG, "Server URL: $url")

        // ── Audio encoder ────────────────────────────────────────────────
        // Runs independently of the camera; uses microphone via AudioRecord.
        // We start it before the video encoder so audio codec info is ready
        // (or nearly ready) when SPS+PPS arrive.
        try {
            val aacEnc = AacEncoder(
                sampleRate   = 44100,
                channelCount = 1,
                bitrate      = 64_000,
                onAacFrame   = { frame, pts ->
                    val pkts = audioPacketizer?.buildPackets(frame, pts) ?: return@AacEncoder
                    server.broadcastAudio(pkts)
                },
                onError = { msg -> Log.e(TAG, "AacEncoder: $msg") }
            )
            aacEnc.prepare()
            val actualRate = aacEnc.actualSampleRate
            val actualCh   = aacEnc.actualChannelCount
            audioPacketizer = AacRtpPacketizer(clockRate = actualRate)
            server.setAudioCodecInfo(actualRate, actualCh, buildAsc(actualRate, actualCh))
            aacEnc.start()
            aacEncoder = aacEnc
            Log.d(TAG, "AacEncoder started  ${actualRate}Hz  ch=$actualCh")
        } catch (e: Exception) {
            // Audio is best-effort — log but continue with video-only
            Log.e(TAG, "AacEncoder failed to start: ${e.message}")
        }

        // RTP packetizer (produces packets; no transport configured — server sends them)
        packetizer = RtpPacketizer()

        // H.264 encoder
        val enc = H264Encoder(
            width    = width,
            height   = height,
            fps      = fps,
            bitrate  = bitrate,
            onSps    = { sps -> onSpsAvailable(sps) },
            onPps    = { pps -> onPpsAvailable(pps) },
            onNalUnit = { nal, pts ->
                val pkts = packetizer?.buildPackets(nal, pts) ?: return@H264Encoder
                server.broadcast(pkts)
                frameCount.incrementAndGet()
                bytesCount.addAndGet(nal.size.toLong())
            },
            onError  = { msg -> onError(msg); stop() }
        )
        encoder = enc
        val surface = enc.prepare()

        // Camera — dual-surface if a preview texture was supplied so the
        // viewfinder stays visible while streaming; otherwise single-surface CameraX.
        val cam = CameraManager(context, lifecycleOwner)
        cameraManager = cam
        val pvTex = previewSurfaceTexture
        if (pvTex != null) {
            cam.startCaptureDual(
                encoderSurface       = surface,
                previewSurfaceTexture = pvTex,
                resolution           = resolution,
                fps                  = fps,
                useBackCamera        = useBackCamera,
                onReady              = { Log.d(TAG, "Camera ready (dual-surface)") },
                onFrameSize          = { w, h, ori -> onPreviewSize(w, h, ori) },
                onError              = { msg -> onError(msg); stop() }
            )
        } else {
            cam.startCapture(
                surface       = surface,
                resolution    = resolution,
                fps           = fps,
                useBackCamera = useBackCamera,
                onReady       = { Log.d(TAG, "Camera ready") },
                onError       = { msg -> onError(msg); stop() }
            )
        }

        // Adaptive bitrate controller
        if (adaptiveBr) {
            val ctrl = AdaptiveController(
                context         = context,
                onBitrateChange = { br -> enc.updateBitrate(br) },
                onFpsChange     = { f  -> updateFps(f) }
            )
            ctrl.start(bitrate, fps)
            adaptive = ctrl
        }

        startStatsCollection()
    }

    // ── SPS / PPS ─────────────────────────────────────────────────────────

    private var spsBytes: ByteArray? = null
    private var ppsBytes: ByteArray? = null
    private var codecInfoSent = false   // guard: setCodecInfo called only once per pipeline start

    private fun onSpsAvailable(sps: ByteArray) {
        spsBytes = sps
        maybeSetCodecInfo()
    }

    private fun onPpsAvailable(pps: ByteArray) {
        ppsBytes = pps
        maybeSetCodecInfo()
    }

    private fun maybeSetCodecInfo() {
        if (codecInfoSent) return
        val sps = spsBytes ?: return
        val pps = ppsBytes ?: return
        codecInfoSent = true
        val (width, height) = resolutionDimensions()
        Log.d(TAG, "SPS+PPS ready — RTSP DESCRIBE now available")
        rtspServer?.setCodecInfo(sps, pps, fps, width, height)
        onState("streaming")
    }

    // ── Stats ─────────────────────────────────────────────────────────────

    private fun startStatsCollection() {
        statsJob = scope.launch {
            while (isActive) {
                delay(STATS_INTERVAL_MS)
                val frames  = frameCount.getAndSet(0)
                val bytes   = bytesCount.getAndSet(0)
                val dropped = droppedCount.getAndSet(0)
                adaptive?.reportDroppedFrames(dropped)
                onStats(frames.toDouble(), ((bytes * 8) / 1000).toInt(), dropped)
            }
        }
    }

    // ── Helpers ───────────────────────────────────────────────────────────

    private fun resolutionDimensions(): Pair<Int, Int> = when (resolution) {
        "480p"  -> 640 to 480
        "1080p" -> 1920 to 1080
        "2K"    -> 2560 to 1440
        "4K"    -> 3840 to 2160
        else    -> 1280 to 720
    }

    /**
     * Compute the 2-byte MPEG-4 AudioSpecificConfig for AAC-LC.
     * Layout: audioObjectType(5) | samplingFrequencyIndex(4) | channelConfig(4) | flags(3)
     */
    private fun buildAsc(sampleRate: Int, channelCount: Int): ByteArray {
        val objectType = 2   // AAC-LC
        val freqIdx = when (sampleRate) {
            96000 -> 0; 88200 -> 1; 64000 -> 2; 48000 -> 3
            44100 -> 4; 32000 -> 5; 24000 -> 6; 22050 -> 7
            16000 -> 8; 12000 -> 9; 11025 -> 10; 8000 -> 11
            else  -> 4
        }
        val word = (objectType shl 11) or (freqIdx shl 7) or (channelCount shl 3)
        return byteArrayOf(((word ushr 8) and 0xFF).toByte(), (word and 0xFF).toByte())
    }
}

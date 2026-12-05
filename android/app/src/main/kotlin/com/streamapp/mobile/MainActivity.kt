package com.streamapp.mobile

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager as Camera2Manager
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.util.Log
import io.flutter.embedding.android.FlutterActivity
import io.flutter.embedding.engine.FlutterEngine
import io.flutter.plugin.common.EventChannel
import io.flutter.plugin.common.MethodChannel
import io.flutter.view.TextureRegistry

/**
 * Entry point — bridges Flutter ↔ [StreamingService] via MethodChannel / EventChannel.
 *
 * MethodChannel  "com.streamapp.mobile/streaming"
 *   startStreaming(Map)  → starts RTSP server + pipeline; returns {'serverUrl': '...'}
 *   stopStreaming()
 *   updateBitrate(Map)
 *   updateFps(Map)
 *   getResolutions()     → List<String>
 *
 * EventChannel   "com.streamapp.mobile/streaming_events"
 *   type: "state"        → value: String
 *   type: "stats"        → fps, bitrateKbps, droppedFrames
 *   type: "serverUrl"    → url: String
 *   type: "viewerCount"  → count: Int
 *   type: "error"        → message: String
 */
class MainActivity : FlutterActivity() {

    companion object {
        private const val TAG            = "MainActivity"
        private const val METHOD_CHANNEL = "com.streamapp.mobile/streaming"
        private const val EVENT_CHANNEL  = "com.streamapp.mobile/streaming_events"
    }

    private var streamingService: StreamingService? = null
    private var serviceBound = false
    private var eventSink: EventChannel.EventSink? = null
    private var previewTextureEntry: TextureRegistry.SurfaceTextureEntry? = null

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            val lb = binder as? StreamingService.LocalBinder ?: return
            streamingService = lb.service.also { svc ->
                svc.onState = { state ->
                    sendEvent(mapOf("type" to "state", "value" to state))
                }
                svc.onStats = { fps, kbps, dropped ->
                    sendEvent(mapOf(
                        "type"          to "stats",
                        "fps"           to fps,
                        "bitrateKbps"   to kbps,
                        "droppedFrames" to dropped
                    ))
                }
                svc.onError = { msg ->
                    sendEvent(mapOf("type" to "error", "message" to msg))
                }
                svc.onServerUrl = { url ->
                    sendEvent(mapOf("type" to "serverUrl", "url" to url))
                }
                svc.onViewerCount = { count ->
                    sendEvent(mapOf("type" to "viewerCount", "count" to count))
                }
                svc.onPreviewSize = { w, h, ori ->
                    sendEvent(mapOf("type" to "previewSize", "width" to w, "height" to h,
                        "sensorOrientation" to ori))
                }
            }
            serviceBound = true
            Log.d(TAG, "Service connected")

            // Re-emit current pipeline state so UI rebuilds after returning from background
            if (streamingService?.isStreaming == true) {
                sendEvent(mapOf("type" to "state", "value" to "streaming"))
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            streamingService = null
            serviceBound = false
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        bindStreamingService()
    }

    override fun onDestroy() {
        super.onDestroy()
        if (serviceBound) {
            unbindService(serviceConnection)
            serviceBound = false
        }
    }

    override fun configureFlutterEngine(flutterEngine: FlutterEngine) {
        super.configureFlutterEngine(flutterEngine)
        setupMethodChannel(flutterEngine)
        setupEventChannel(flutterEngine)
    }

    // ── Channel Setup ─────────────────────────────────────────────────────

    private fun setupMethodChannel(engine: FlutterEngine) {
        MethodChannel(engine.dartExecutor.binaryMessenger, METHOD_CHANNEL)
            .setMethodCallHandler { call, result ->
                when (call.method) {
                    "startStreaming" -> {
                        val args = call.arguments as? Map<*, *>
                        if (args == null) {
                            result.error("INVALID_ARGS", "Expected map", null)
                            return@setMethodCallHandler
                        }
                        val resolution   = args["resolution"]       as? String  ?: "720p"
                        val bitrate      = (args["bitrate"]         as? Int)    ?: 1_500_000
                        val fps          = (args["fps"]             as? Int)    ?: 25
                        val adaptive     = (args["adaptiveBitrate"] as? Boolean) ?: true
                        val backCam      = (args["useBackCamera"]   as? Boolean) ?: true
                        val port         = (args["port"]            as? Int)    ?: 8554
                        val streamPath   = args["streamPath"]       as? String  ?: "camera1"
                        val secureLink   = (args["secureLink"]      as? Boolean) ?: false
                        val username     = args["username"]         as? String
                        val password     = args["password"]         as? String
                        // Create a Flutter texture for live preview during streaming.
                        // Set it on the service BEFORE startForegroundService so that
                        // onStartCommand → startPipeline picks it up on the same thread.
                        previewTextureEntry?.release()
                        val entry = flutterEngine!!.renderer.createSurfaceTexture()
                        previewTextureEntry = entry
                        streamingService?.pendingPreviewTexture = entry.surfaceTexture()
                        // Tell Flutter which texture to display
                        sendEvent(mapOf("type" to "previewTextureId", "id" to entry.id()))

                        startStreamingService(resolution, bitrate, fps, adaptive, backCam, port,
                                              streamPath, secureLink, username, password)
                        result.success(null)
                    }

                    "stopStreaming" -> {
                        stopStreamingService()
                        result.success(null)
                    }

                    "updateBitrate" -> {
                        val bps = call.argument<Int>("bitrate") ?: 1_500_000
                        streamingService?.updateBitrate(bps)
                        result.success(null)
                    }

                    "updateFps" -> {
                        val fps = call.argument<Int>("fps") ?: 25
                        streamingService?.updateFps(fps)
                        result.success(null)
                    }

                    "getResolutions" -> {
                        val useBack = (call.arguments as? Map<*, *>)
                            ?.get("useBackCamera") as? Boolean ?: true
                        result.success(getSupportedResolutions(useBack))
                    }

                    "startPreview" -> {
                        val args       = call.arguments as? Map<*, *>
                        val useBack    = (args?.get("useBackCamera") as? Boolean) ?: true
                        val resolution = (args?.get("resolution")    as? String)  ?: "720p"

                        // Release any previous texture
                        previewTextureEntry?.release()
                        val entry = flutterEngine!!.renderer.createSurfaceTexture()
                        previewTextureEntry = entry

                        streamingService?.startPreview(
                            entry.surfaceTexture(), resolution, useBack,
                            onFrameSize = { w, h, ori ->
                                sendEvent(mapOf(
                                    "type"              to "previewSize",
                                    "width"             to w,
                                    "height"            to h,
                                    "sensorOrientation" to ori
                                ))
                            }
                        )
                        result.success(entry.id())
                    }

                    "stopPreview" -> {
                        streamingService?.stopPreview()
                        previewTextureEntry?.release()
                        previewTextureEntry = null
                        result.success(null)
                    }

                    "switchCamera" -> {
                        val useBack = (call.arguments as? Map<*, *>)
                            ?.get("useBackCamera") as? Boolean ?: true
                        streamingService?.switchCamera(useBack)
                        result.success(null)
                    }

                    else -> result.notImplemented()
                }
            }
    }

    private fun setupEventChannel(engine: FlutterEngine) {
        EventChannel(engine.dartExecutor.binaryMessenger, EVENT_CHANNEL)
            .setStreamHandler(object : EventChannel.StreamHandler {
                override fun onListen(arguments: Any?, sink: EventChannel.EventSink?) {
                    eventSink = sink
                }
                override fun onCancel(arguments: Any?) {
                    eventSink = null
                }
            })
    }

    // ── Service Control ───────────────────────────────────────────────────

    private fun bindStreamingService() {
        val intent = Intent(this, StreamingService::class.java)
        bindService(intent, serviceConnection, Context.BIND_AUTO_CREATE)
    }

    private fun startStreamingService(
        resolution: String, bitrate: Int, fps: Int,
        adaptive: Boolean, backCam: Boolean, port: Int, streamPath: String,
        secureLink: Boolean = false, username: String? = null, password: String? = null
    ) {
        val intent = Intent(this, StreamingService::class.java).apply {
            action = StreamingService.ACTION_START
            putExtra(StreamingService.EXTRA_RESOLUTION,   resolution)
            putExtra(StreamingService.EXTRA_BITRATE,      bitrate)
            putExtra(StreamingService.EXTRA_FPS,          fps)
            putExtra(StreamingService.EXTRA_ADAPTIVE,     adaptive)
            putExtra(StreamingService.EXTRA_BACK_CAM,     backCam)
            putExtra(StreamingService.EXTRA_PORT,         port)
            putExtra(StreamingService.EXTRA_STREAM_PATH,  streamPath)
            putExtra(StreamingService.EXTRA_SECURE_LINK,  secureLink)
            if (!username.isNullOrEmpty()) putExtra(StreamingService.EXTRA_USERNAME, username)
            if (!password.isNullOrEmpty()) putExtra(StreamingService.EXTRA_PASSWORD, password)
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(intent)
        } else {
            startService(intent)
        }
        // onStartCommand handles startPipeline — no direct call needed here
    }

    private fun stopStreamingService() {
        streamingService?.stopPipeline()
        val intent = Intent(this, StreamingService::class.java).apply {
            action = StreamingService.ACTION_STOP
        }
        stopService(intent)
    }

    // ── Event Dispatch ────────────────────────────────────────────────────

    private fun sendEvent(data: Map<String, Any?>) {
        runOnUiThread {
            try { eventSink?.success(data) } catch (_: Exception) {}
        }
    }

    // ── Camera capability query ───────────────────────────────────────────

    /**
     * Returns the subset of our supported resolution labels whose dimensions
     * fit within at least one output size the camera hardware reports.
     *
     * CameraX uses setTargetResolution and picks the smallest supported size
     * that is >= the requested size, so we only offer a label if the camera
     * can actually produce frames at or above those dimensions.
     */
    private fun getSupportedResolutions(useBackCamera: Boolean): List<String> {
        val targets = listOf(
            "480p"  to (640   to 480),
            "720p"  to (1280  to 720),
            "1080p" to (1920  to 1080),
            "2K"    to (2560  to 1440),
            "4K"    to (3840  to 2160)
        )
        return try {
            val cm = getSystemService(Context.CAMERA_SERVICE) as Camera2Manager
            val facing = if (useBackCamera)
                CameraCharacteristics.LENS_FACING_BACK
            else
                CameraCharacteristics.LENS_FACING_FRONT

            val cameraId = cm.cameraIdList.firstOrNull { id ->
                cm.getCameraCharacteristics(id)
                    .get(CameraCharacteristics.LENS_FACING) == facing
            } ?: return targets.map { it.first }  // fallback: show all

            val chars = cm.getCameraCharacteristics(cameraId)
            val streamMap = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                ?: return targets.map { it.first }

            val outputSizes = streamMap.getOutputSizes(android.graphics.SurfaceTexture::class.java)
                ?: return listOf("480p", "720p")

            val maxW = outputSizes.maxOf { it.width }
            val maxH = outputSizes.maxOf { it.height }
            Log.d(TAG, "Camera max output: ${maxW}x${maxH}")

            targets
                .filter { (_, dims) -> dims.first <= maxW && dims.second <= maxH }
                .map { it.first }
                .ifEmpty { listOf("480p", "720p") }
        } catch (e: Exception) {
            Log.w(TAG, "getSupportedResolutions failed: ${e.message}")
            targets.map { it.first }  // fallback: show all
        }
    }
}

package com.streamapp.mobile

import android.app.*
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.SurfaceTexture
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.lifecycle.LifecycleService
import com.streamapp.mobile.camera.CameraManager
import com.streamapp.mobile.streaming.StreamingPipeline

/**
 * Foreground Service that hosts the streaming pipeline.
 *
 * Keeps camera + network alive when the user switches to another app:
 *   • startForeground with FOREGROUND_SERVICE_TYPE_CAMERA (required API 29+)
 *   • PARTIAL_WAKE_LOCK prevents CPU from sleeping during network writes
 *   • START_STICKY so the OS restarts the service after an OOM kill
 *   • onTaskRemoved keeps streaming when the user swipes the app from recents
 */
class StreamingService : LifecycleService() {

    companion object {
        private const val TAG              = "StreamingService"
        private const val NOTIF_CHANNEL_ID = "streaming_channel"
        private const val NOTIF_ID         = 1
        private const val WAKE_TAG         = "streamapp:streaming"

        const val ACTION_START = "com.streamapp.mobile.START"
        const val ACTION_STOP  = "com.streamapp.mobile.STOP"

        const val EXTRA_RESOLUTION    = "resolution"
        const val EXTRA_BITRATE       = "bitrate"
        const val EXTRA_FPS           = "fps"
        const val EXTRA_ADAPTIVE      = "adaptive"
        const val EXTRA_BACK_CAM      = "back_camera"
        const val EXTRA_PORT          = "port"
        const val EXTRA_STREAM_PATH   = "stream_path"
        const val EXTRA_SECURE_LINK   = "secure_link"
        const val EXTRA_USERNAME      = "username"
        const val EXTRA_PASSWORD      = "password"
    }

    inner class LocalBinder : Binder() {
        val service get() = this@StreamingService
    }

    private val binder = LocalBinder()
    private var pipeline: StreamingPipeline? = null
    private var wakeLock: PowerManager.WakeLock? = null

    // Set this before calling startPipeline so the Camera2 dual-surface path
    // can keep the viewfinder live during streaming.
    var pendingPreviewTexture: SurfaceTexture? = null

    // Last pipeline config — needed for switchCamera
    private var lastConfig: Triple<String, Int, Triple<Int, Boolean, Pair<Int, String>>>? = null

    // Preview camera (viewfinder only, independent of pipeline)
    private var previewCamera: CameraManager? = null

    // Callbacks wired from MainActivity via bind
    var onState: ((String) -> Unit)?                                      = null
    var onStats: ((fps: Double, bitrateKbps: Int, dropped: Int) -> Unit)? = null
    var onError: ((String) -> Unit)?                                      = null
    var onServerUrl: ((String) -> Unit)?                                  = null
    var onViewerCount: ((Int) -> Unit)?                                   = null
    var onPreviewSize: ((Int, Int, Int) -> Unit)?                         = null

    // ── Lifecycle ─────────────────────────────────────────────────────────

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onBind(intent: Intent): IBinder {
        super.onBind(intent)
        return binder
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)

        when (intent?.action) {
            ACTION_START -> {
                promoteForeground()
                val resolution   = intent.getStringExtra(EXTRA_RESOLUTION)    ?: "720p"
                val bitrate      = intent.getIntExtra(EXTRA_BITRATE, 1_500_000)
                val fps          = intent.getIntExtra(EXTRA_FPS, 25)
                val adaptive     = intent.getBooleanExtra(EXTRA_ADAPTIVE, true)
                val backCam      = intent.getBooleanExtra(EXTRA_BACK_CAM, true)
                val port         = intent.getIntExtra(EXTRA_PORT, 8554)
                val streamPath   = intent.getStringExtra(EXTRA_STREAM_PATH)   ?: "camera1"
                val secureLink   = intent.getBooleanExtra(EXTRA_SECURE_LINK, false)
                val username     = intent.getStringExtra(EXTRA_USERNAME)
                val password     = intent.getStringExtra(EXTRA_PASSWORD)
                startPipeline(resolution, bitrate, fps, adaptive, backCam, port, streamPath,
                              secureLink, username, password)
            }
            ACTION_STOP -> stopPipeline()
        }

        // START_STICKY: if the OS kills the service (OOM), it will restart it
        // with a null intent — we simply stay in the foreground state.
        return START_STICKY
    }

    /**
     * User swiped the app from recents — keep streaming.
     * The service stays alive because it's a foreground service.
     */
    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        Log.d(TAG, "App removed from recents — streaming continues in background")
        // Intentionally do NOT stop the pipeline here.
    }

    override fun onDestroy() {
        stopPipelineInternal()
        releaseWakeLock()
        super.onDestroy()
    }

    // ── Foreground promotion ──────────────────────────────────────────────

    private fun promoteForeground() {
        val notification = buildNotification("Starting RTSP server…")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val fgType = ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA or
                if (Build.VERSION.SDK_INT >= 30)
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                else 0
            startForeground(NOTIF_ID, notification, fgType)
        } else {
            startForeground(NOTIF_ID, notification)
        }
        acquireWakeLock()
    }

    // ── WakeLock ──────────────────────────────────────────────────────────

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        val pm = getSystemService(POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKE_TAG).apply {
            // Timeout safety: 6 hours max; streaming should be stopped by then
            acquire(6 * 60 * 60 * 1_000L)
        }
        Log.d(TAG, "WakeLock acquired")
    }

    private fun releaseWakeLock() {
        if (wakeLock?.isHeld == true) {
            wakeLock?.release()
            Log.d(TAG, "WakeLock released")
        }
        wakeLock = null
    }

    // ── Preview (viewfinder) ──────────────────────────────────────────────

    fun startPreview(
        surfaceTexture: SurfaceTexture,
        resolution: String,
        useBackCamera: Boolean,
        onFrameSize: (Int, Int, Int) -> Unit = { _, _, _ -> }
    ) {
        previewCamera?.release()
        previewCamera = CameraManager(applicationContext, this).also {
            it.startPreviewCapture(surfaceTexture, resolution, useBackCamera,
                onFrameSize = onFrameSize)
        }
        Log.d(TAG, "Preview started")
    }

    fun stopPreview() {
        previewCamera?.release()
        previewCamera = null
        Log.d(TAG, "Preview stopped")
    }

    // ── Camera switch (while streaming) ──────────────────────────────────

    fun switchCamera(useBackCamera: Boolean) {
        val c = lastConfig ?: return
        val (resolution, bitrate, rest) = c
        val (fps, _, portPath) = rest
        val (port, streamPath) = portPath
        startPipeline(resolution, bitrate, fps, true, useBackCamera, port, streamPath)
    }

    // ── Pipeline ──────────────────────────────────────────────────────────

    fun startPipeline(
        resolution: String, bitrate: Int, fps: Int,
        adaptive: Boolean, useBackCamera: Boolean,
        port: Int, streamPath: String, secureLink: Boolean = false,
        username: String? = null, password: String? = null
    ) {
        lastConfig = Triple(resolution, bitrate, Triple(fps, useBackCamera, Pair(port, streamPath)))
        stopPipelineInternal()   // stop old one without stopping the service

        pipeline = StreamingPipeline(
            context        = applicationContext,
            lifecycleOwner = this,
            onState        = { state ->
                updateNotification(state)
                onState?.invoke(state)
            },
            onStats        = { f, kbps, dropped ->
                updateNotificationStats(f, kbps)
                onStats?.invoke(f, kbps, dropped)
            },
            onError        = { msg -> onError?.invoke(msg) },
            onServerUrl    = { url -> onServerUrl?.invoke(url) },
            onViewerCount  = { count -> onViewerCount?.invoke(count) },
            onPreviewSize  = { w, h, ori -> onPreviewSize?.invoke(w, h, ori) }
        )
        val pvTex = pendingPreviewTexture.also { pendingPreviewTexture = null }
        pipeline?.start(resolution, bitrate, fps, adaptive, useBackCamera, port, streamPath,
                        secureLink = secureLink, username = username, password = password,
                        previewSurfaceTexture = pvTex)
        Log.d(TAG, "Pipeline started")
    }

    fun stopPipeline() {
        stopPipelineInternal()
        releaseWakeLock()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
        Log.d(TAG, "Service stopping")
    }

    private fun stopPipelineInternal() {
        pipeline?.stop()
        pipeline = null
    }

    fun updateBitrate(bps: Int) = pipeline?.updateBitrate(bps)
    fun updateFps(fps: Int)     = pipeline?.updateFps(fps)
    val isStreaming: Boolean get() = pipeline != null

    // ── Notification ──────────────────────────────────────────────────────

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                NOTIF_CHANNEL_ID,
                "EdgeCAM Streaming",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Live RTSP streaming — tap to return to app"
                setShowBadge(false)
            }
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }

    private fun buildNotification(text: String): Notification {
        val stopIntent = PendingIntent.getService(
            this, 0,
            Intent(this, StreamingService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val openIntent = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, NOTIF_CHANNEL_ID)
            .setContentTitle("EdgeCAM — Streaming")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .setContentIntent(openIntent)
            .addAction(android.R.drawable.ic_delete, "Stop", stopIntent)
            .setOngoing(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .build()
    }

    private fun updateNotification(state: String) {
        val text = when (state) {
            "streaming" -> "Live — viewers can connect"
            "ready"     -> "RTSP server ready"
            "error"     -> "Stream error"
            else        -> "Idle"
        }
        getSystemService(NotificationManager::class.java).notify(NOTIF_ID, buildNotification(text))
    }

    private fun updateNotificationStats(fps: Double, kbps: Int) {
        val text = "Live  %.1f fps  %d kbps".format(fps, kbps)
        getSystemService(NotificationManager::class.java).notify(NOTIF_ID, buildNotification(text))
    }
}

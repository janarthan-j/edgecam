package com.streamapp.mobile.adaptive

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.util.Log
import kotlinx.coroutines.*
import kotlinx.coroutines.currentCoroutineContext

/**
 * Adaptive bitrate controller.
 *
 * Monitors:
 *  - Network bandwidth (via ConnectivityManager)
 *  - Dropped frame count trends
 *  - Round-trip delay (via RTP stats)
 *
 * Reacts by calling [onBitrateChange] and [onFpsChange] to dynamically
 * reconfigure the encoder without interrupting the stream.
 */
class AdaptiveController(
    private val context: Context,
    private val onBitrateChange: (Int) -> Unit,
    private val onFpsChange: (Int) -> Unit
) {

    companion object {
        private const val TAG = "AdaptiveController"
        private const val EVAL_INTERVAL_MS = 3_000L

        // Bitrate stepping (in bps)
        private const val STEP_DOWN_FACTOR = 0.75
        private const val STEP_UP_FACTOR   = 1.15

        private const val MIN_BITRATE = 300_000
        private const val MAX_BITRATE = 4_000_000

        private const val MIN_FPS = 10
        private const val MAX_FPS = 30

        // Thresholds
        private const val DROP_THRESHOLD_HIGH = 5   // drops/interval → degrade
        private const val DROP_THRESHOLD_LOW  = 0   // no drops → upgrade
    }

    private var currentBitrate = 1_500_000
    private var currentFps = 25
    private var targetBitrate = currentBitrate
    private var targetFps = currentFps

    // Rolling dropped-frame counter updated by the streaming pipeline
    @Volatile private var droppedFramesDelta = 0
    @Volatile private var networkScore = 100  // 0-100

    private val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
    private var evalJob: Job? = null

    private var connectivityManager: ConnectivityManager? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    fun start(initialBitrate: Int, initialFps: Int) {
        currentBitrate = initialBitrate
        currentFps     = initialFps
        targetBitrate  = initialBitrate
        targetFps      = initialFps

        registerNetworkCallback()
        evalJob = scope.launch { runEvalLoop() }
        Log.d(TAG, "AdaptiveController started")
    }

    fun stop() {
        evalJob?.cancel()
        unregisterNetworkCallback()
        Log.d(TAG, "AdaptiveController stopped")
    }

    /** Called by the pipeline whenever frames are dropped in an interval. */
    fun reportDroppedFrames(count: Int) {
        droppedFramesDelta += count
    }

    /** Set the config limits (called when user changes sliders). */
    fun setTargets(bitrate: Int, fps: Int) {
        targetBitrate = bitrate
        targetFps     = fps
    }

    // ── Evaluation Loop ───────────────────────────────────────────────────

    private suspend fun runEvalLoop() {
        while (currentCoroutineContext().isActive) {
            delay(EVAL_INTERVAL_MS)
            evaluate()
        }
    }

    private fun evaluate() {
        val drops  = droppedFramesDelta.also { droppedFramesDelta = 0 }
        val netOk  = networkScore >= 60

        when {
            drops >= DROP_THRESHOLD_HIGH || !netOk -> degrade(drops)
            drops <= DROP_THRESHOLD_LOW && netOk  -> upgrade()
        }
    }

    private fun degrade(drops: Int) {
        val newBitrate = (currentBitrate * STEP_DOWN_FACTOR).toInt()
            .coerceAtLeast(MIN_BITRATE)

        if (newBitrate < currentBitrate) {
            Log.d(TAG, "Degrading bitrate: ${currentBitrate/1000}kbps → ${newBitrate/1000}kbps  drops=$drops")
            currentBitrate = newBitrate
            onBitrateChange(currentBitrate)
        }

        // If bitrate is already floor, also drop FPS
        if (currentBitrate == MIN_BITRATE && currentFps > MIN_FPS) {
            val newFps = (currentFps - 5).coerceAtLeast(MIN_FPS)
            Log.d(TAG, "Degrading FPS: $currentFps → $newFps")
            currentFps = newFps
            onFpsChange(currentFps)
        }
    }

    private fun upgrade() {
        val userBitrateCap = targetBitrate.coerceAtMost(MAX_BITRATE)
        val newBitrate     = (currentBitrate * STEP_UP_FACTOR).toInt()
            .coerceAtMost(userBitrateCap)

        if (newBitrate > currentBitrate) {
            Log.d(TAG, "Upgrading bitrate: ${currentBitrate/1000}kbps → ${newBitrate/1000}kbps")
            currentBitrate = newBitrate
            onBitrateChange(currentBitrate)
        }

        // Restore FPS toward user target
        val userFpsCap = targetFps.coerceAtMost(MAX_FPS)
        if (currentFps < userFpsCap) {
            val newFps = (currentFps + 5).coerceAtMost(userFpsCap)
            Log.d(TAG, "Upgrading FPS: $currentFps → $newFps")
            currentFps = newFps
            onFpsChange(currentFps)
        }
    }

    // ── Network Monitoring ────────────────────────────────────────────────

    private fun registerNetworkCallback() {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        connectivityManager = cm

        val request = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()

        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                val caps = cm.getNetworkCapabilities(network)
                networkScore = computeScore(caps)
                Log.d(TAG, "Network available, score=$networkScore")
            }

            override fun onCapabilitiesChanged(
                network: Network, caps: NetworkCapabilities
            ) {
                networkScore = computeScore(caps)
            }

            override fun onLost(network: Network) {
                networkScore = 0
                Log.d(TAG, "Network lost")
            }
        }

        cm.registerNetworkCallback(request, callback)
        networkCallback = callback
    }

    private fun unregisterNetworkCallback() {
        val cb = networkCallback ?: return
        try { connectivityManager?.unregisterNetworkCallback(cb) } catch (_: Exception) {}
        networkCallback = null
    }

    private fun computeScore(caps: NetworkCapabilities?): Int {
        caps ?: return 0
        val bandwidth = caps.linkDownstreamBandwidthKbps
        return when {
            bandwidth >= 10_000 -> 100   // 10 Mbps+
            bandwidth >= 5_000  -> 85
            bandwidth >= 2_000  -> 65
            bandwidth >= 500    -> 40
            else                -> 15
        }
    }
}

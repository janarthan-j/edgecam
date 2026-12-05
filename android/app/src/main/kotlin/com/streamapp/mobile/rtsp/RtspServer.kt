package com.streamapp.mobile.rtsp

import android.util.Log
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.SocketException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * RTSP/1.0 server — implements the subscriber (DESCRIBE/SETUP/PLAY) workflow.
 *
 * Viewers (VLC, ffplay, NVR…) connect directly to the phone:
 *   rtsp://<phone-ip>:<port>/<streamPath>
 *
 * The server accepts multiple simultaneous viewers and broadcasts pre-built
 * RTP packets to all playing sessions.
 */
class RtspServer(
    val port: Int = 8554,
    val streamPath: String = "camera1",
    val username: String? = null,
    val password: String? = null,
    private val onViewerCountChanged: (Int) -> Unit = {},
    private val onBindError: (String) -> Unit = {}
) {
    companion object {
        private const val TAG = "RtspServer"

        fun getLocalIpAddress(): String {
            try {
                // Prefer WiFi / Ethernet interfaces over cellular / hotspot / VPN
                val preferred = listOf("wlan0", "wlan1", "eth0", "eth1")
                for (name in preferred) {
                    val iface = NetworkInterface.getByName(name) ?: continue
                    if (!iface.isUp || iface.isLoopback) continue
                    iface.inetAddresses.toList()
                        .firstOrNull { !it.isLoopbackAddress && !it.isLinkLocalAddress && it is Inet4Address }
                        ?.hostAddress?.let { return it }
                }
                // Fallback: any non-loopback, non-link-local IPv4 (skip cellular-style /8 addresses)
                NetworkInterface.getNetworkInterfaces()?.toList()
                    ?.filter { it.isUp && !it.isLoopback }
                    ?.flatMap { it.inetAddresses.toList() }
                    ?.firstOrNull { !it.isLoopbackAddress && !it.isLinkLocalAddress && it is Inet4Address }
                    ?.hostAddress?.let { return it }
            } catch (_: Exception) {}
            return "127.0.0.1"
        }
    }

    // Video codec info — set once SPS/PPS are available
    @Volatile var sps: ByteArray? = null
        private set
    @Volatile var pps: ByteArray? = null
        private set
    @Volatile var fps: Int = 25
        private set
    @Volatile var width: Int = 1280
        private set
    @Volatile var height: Int = 720
        private set

    // Audio codec info — set once AacEncoder is ready
    @Volatile var asc: ByteArray? = null
        private set
    @Volatile var audioSampleRate: Int = 0
        private set
    @Volatile var audioChannelCount: Int = 0
        private set

    // Condition lock: notified as soon as setCodecInfo is called so DESCRIBE
    // can respond immediately instead of polling with Thread.sleep().
    private val codecInfoLock = Object()

    private val executor = Executors.newCachedThreadPool()
    private var serverSocket: ServerSocket? = null
    private val sessions = ConcurrentHashMap<String, RtspSession>()
    private val viewerCount = AtomicInteger(0)

    @Volatile private var running = false

    // ── Public API ────────────────────────────────────────────────────────

    fun start() {
        if (running) return
        running = true
        executor.execute(::acceptLoop)
        Log.d(TAG, "Server started on :$port/$streamPath  ip=${getLocalIpAddress()}")
    }

    fun stop() {
        running = false
        sessions.values.forEach { it.close() }
        sessions.clear()
        try { serverSocket?.close() } catch (_: Exception) {}
        serverSocket = null
        viewerCount.set(0)
        Log.d(TAG, "Server stopped")
    }

    fun setCodecInfo(sps: ByteArray, pps: ByteArray, fps: Int, width: Int, height: Int) {
        this.sps = sps
        this.pps = pps
        this.fps = fps
        this.width = width
        this.height = height
        synchronized(codecInfoLock) { codecInfoLock.notifyAll() }
        Log.d(TAG, "Video codec info set — SPS/PPS ready")
    }

    fun setAudioCodecInfo(sampleRate: Int, channelCount: Int, asc: ByteArray) {
        this.audioSampleRate   = sampleRate
        this.audioChannelCount = channelCount
        this.asc               = asc
        synchronized(codecInfoLock) { codecInfoLock.notifyAll() }
        Log.d(TAG, "Audio codec info set — ${sampleRate}Hz ch=$channelCount")
    }

    /**
     * Block until SPS/PPS AND audio ASC are ready, or [timeoutMs] elapses.
     * Returns true if all codec info is available, false if timed out.
     */
    fun waitForCodecInfo(timeoutMs: Long): Boolean {
        if (sps != null && pps != null && asc != null) return true
        synchronized(codecInfoLock) {
            val deadline = System.currentTimeMillis() + timeoutMs
            while (sps == null || pps == null || asc == null) {
                val remaining = deadline - System.currentTimeMillis()
                if (remaining <= 0L) return false
                try {
                    codecInfoLock.wait(remaining)
                } catch (_: InterruptedException) {
                    return false
                }
            }
            return true
        }
    }

    /**
     * Broadcast pre-built RTP packets to all currently playing sessions.
     *
     * Single viewer → send inline on the caller thread (codec callback thread)
     *   to avoid thread-pool wakeup latency (~1-2 ms saved per frame).
     * Multiple viewers → offload each to the pool so they send in parallel
     *   and a slow viewer doesn't stall the others.
     */
    fun broadcast(packets: List<ByteArray>) {
        if (sessions.isEmpty()) return
        val playing = sessions.values.filter { it.isPlaying }
        when (playing.size) {
            0    -> return
            1    -> playing[0].sendVideoRtp(packets)
            else -> playing.forEach { session ->
                executor.execute { session.sendVideoRtp(packets) }
            }
        }
    }

    fun broadcastAudio(packets: List<ByteArray>) {
        if (sessions.isEmpty()) return
        val playing = sessions.values.filter { it.isPlaying }
        when (playing.size) {
            0    -> return
            1    -> playing[0].sendAudioRtp(packets)
            else -> playing.forEach { session ->
                executor.execute { session.sendAudioRtp(packets) }
            }
        }
    }

    fun getViewerCount(): Int = viewerCount.get()

    // ── Internal ──────────────────────────────────────────────────────────

    private fun acceptLoop() {
        try {
            // Explicitly bind to IPv4 wildcard so we don't accidentally get an
            // IPv6-only socket on devices where the JVM prefers IPv6.
            val ss = ServerSocket()
            ss.reuseAddress = true
            ss.bind(InetSocketAddress(InetAddress.getByName("0.0.0.0"), port))
            serverSocket = ss
            Log.d(TAG, "Listening on 0.0.0.0:$port")
            while (running) {
                try {
                    val socket = serverSocket!!.accept()
                    socket.tcpNoDelay = true
                    socket.soTimeout = 0   // sessions manage their own timeouts
                    val session = RtspSession(socket = socket, server = this)
                    sessions[session.id] = session
                    executor.execute {
                        session.run()
                        val wasPlaying = session.wasPlaying
                        sessions.remove(session.id)
                        if (wasPlaying) {
                            val count = viewerCount.decrementAndGet()
                            onViewerCountChanged(count)
                            Log.d(TAG, "Viewer left — active: $count")
                        }
                    }
                } catch (e: SocketException) {
                    if (running) Log.e(TAG, "Accept error: ${e.message}")
                }
            }
        } catch (e: Exception) {
            if (running) {
                Log.e(TAG, "Server fatal error: ${e.message}")
                onBindError("RTSP server failed to start on port $port: ${e.message}")
            }
        }
    }

    /** Called by [RtspSession] when client sends PLAY. */
    internal fun onSessionPlaying() {
        val count = viewerCount.incrementAndGet()
        onViewerCountChanged(count)
        Log.d(TAG, "New viewer — active: $count")
    }
}

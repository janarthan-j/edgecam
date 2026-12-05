package com.streamapp.mobile.rtsp

import android.util.Log
import kotlinx.coroutines.*
import java.io.*
import java.net.*

/**
 * RTSP/1.0 Client — implements the publisher (ANNOUNCE/SETUP/RECORD) workflow.
 *
 * Supports:
 *  - TCP transport (RTP interleaved in the RTSP control socket)
 *  - UDP transport (separate RTP/RTCP sockets)
 *  - Auto-reconnect with exponential backoff
 */
class RtspClient(
    private val url: String,
    private val transport: String = "tcp",   // "tcp" | "udp"
    private val onStateChange: (String) -> Unit,
    private val onError: (String) -> Unit
) {

    companion object {
        private const val TAG = "RtspClient"
        private const val RTSP_VERSION = "RTSP/1.0"
        private const val TIMEOUT_MS = 10_000
        private const val MAX_RECONNECT_DELAY_MS = 30_000L
        private const val INITIAL_RECONNECT_DELAY_MS = 1_000L
    }

    // Parsed URL fields
    private lateinit var host: String
    private var port: Int = 8554
    private lateinit var path: String

    // Sockets
    private var controlSocket: Socket? = null
    private var reader: BufferedReader? = null
    private var writer: PrintWriter? = null

    // UDP sockets (only used in UDP mode)
    private var rtpSocket: DatagramSocket? = null
    private var rtcpSocket: DatagramSocket? = null
    private var rtpPort: Int = 0
    private var rtcpPort: Int = 0

    // RTP packetizer — external code feeds NAL units to this
    val packetizer = RtpPacketizer()

    private var cSeq = 0
    private var session: String? = null
    private var connected = false
    private var shouldStop = false

    private var reconnectJob: Job? = null
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    // SPS/PPS for SDP re-negotiation after reconnect
    private var pendingSps: ByteArray? = null
    private var pendingPps: ByteArray? = null
    private var pendingFps: Int = 25
    private var pendingWidth: Int = 1280
    private var pendingHeight: Int = 720

    // ── Public API ───────────────────────────────────────────────────────

    /**
     * Call once the encoder has produced SPS/PPS to initiate the RTSP handshake.
     */
    fun connect(sps: ByteArray, pps: ByteArray, fps: Int, width: Int, height: Int) {
        pendingSps = sps
        pendingPps = pps
        pendingFps = fps
        pendingWidth = width
        pendingHeight = height
        shouldStop = false
        parseUrl()
        scope.launch { connectInternal() }
    }

    fun disconnect() {
        shouldStop = true
        reconnectJob?.cancel()
        scope.launch { teardown() }
    }

    fun isConnected() = connected

    // ── Connection Flow ──────────────────────────────────────────────────

    private fun parseUrl() {
        // Expected: rtsp://host:port/path
        val regex = Regex("rtsp://([^:/]+)(?::(\\d+))?(/.*)?")
        val match = regex.matchEntire(url.trim())
            ?: throw IllegalArgumentException("Invalid RTSP URL: $url")
        host  = match.groupValues[1]
        port  = match.groupValues[2].toIntOrNull() ?: 8554
        path  = match.groupValues[3].ifEmpty { "/" }
    }

    private suspend fun connectInternal() {
        var delay = INITIAL_RECONNECT_DELAY_MS
        while (!shouldStop) {
            onStateChange("connecting")
            try {
                openControlSocket()
                doAnnounce()
                doSetup()
                doRecord()
                connected = true
                onStateChange("streaming")
                delay = INITIAL_RECONNECT_DELAY_MS
                awaitDisconnect()
            } catch (e: CancellationException) {
                break
            } catch (e: Exception) {
                Log.e(TAG, "RTSP error: ${e.message}")
                connected = false
                closeTransport()
                if (shouldStop) break
                onStateChange("reconnecting")
                onError("Connection lost: ${e.message}. Reconnecting in ${delay / 1000}s…")
                delay(delay)
                delay = minOf(delay * 2, MAX_RECONNECT_DELAY_MS)
            }
        }
    }

    private fun openControlSocket() {
        val sock = Socket()
        sock.soTimeout = TIMEOUT_MS
        sock.tcpNoDelay = true
        sock.connect(InetSocketAddress(host, port), TIMEOUT_MS)
        controlSocket = sock
        reader = BufferedReader(InputStreamReader(sock.getInputStream()))
        writer = PrintWriter(BufferedWriter(OutputStreamWriter(sock.getOutputStream())), true)
        Log.d(TAG, "Control socket connected to $host:$port")
    }

    // ── RTSP Methods ─────────────────────────────────────────────────────

    private fun doAnnounce() {
        val sps = pendingSps ?: error("SPS not set")
        val pps = pendingPps ?: error("PPS not set")
        val sdp = SdpBuilder.build(
            sps = sps, pps = pps,
            fps = pendingFps,
            width = pendingWidth,
            height = pendingHeight
        )
        val sdpBytes = sdp.toByteArray()

        val resp = sendRequest(
            method = "ANNOUNCE",
            uri = "rtsp://$host:$port$path",
            headers = mapOf(
                "Content-Type" to "application/sdp",
                "Content-Length" to sdpBytes.size.toString()
            ),
            body = sdp
        )
        checkResponse(resp, 200, "ANNOUNCE")
        Log.d(TAG, "ANNOUNCE OK")
    }

    private fun doSetup() {
        val transportHeader = if (transport == "udp") {
            openUdpSockets()
            "RTP/AVP;unicast;client_port=$rtpPort-$rtcpPort"
        } else {
            "RTP/AVP/TCP;unicast;interleaved=0-1"
        }

        val resp = sendRequest(
            method = "SETUP",
            uri = "rtsp://$host:$port$path/streamid=0",
            headers = mapOf("Transport" to transportHeader)
        )
        checkResponse(resp, 200, "SETUP")

        // Extract session ID
        session = resp.headers["session"]?.split(";")?.first()?.trim()
        Log.d(TAG, "SETUP OK  session=$session")

        // Configure packetizer transport
        if (transport == "udp") {
            // Extract server RTP port from Transport header response
            val serverPort = parseServerRtpPort(resp.headers["transport"] ?: "")
            packetizer.configureUdp(
                socket  = rtpSocket!!,
                address = InetAddress.getByName(host),
                port    = serverPort
            )
        } else {
            packetizer.configureTcp(
                outputStream = controlSocket!!.getOutputStream(),
                channel      = 0
            )
        }
    }

    private fun doRecord() {
        val resp = sendRequest(
            method  = "RECORD",
            uri     = "rtsp://$host:$port$path",
            headers = mapOf("Range" to "npt=0.000-")
        )
        checkResponse(resp, 200, "RECORD")
        Log.d(TAG, "RECORD OK — streaming")
    }

    private fun teardown() {
        try {
            if (connected) {
                sendRequest(
                    method  = "TEARDOWN",
                    uri     = "rtsp://$host:$port$path",
                    headers = emptyMap()
                )
            }
        } catch (_: Exception) {}
        connected = false
        closeTransport()
        onStateChange("idle")
    }

    // ── Helpers ───────────────────────────────────────────────────────────

    data class RtspResponse(val code: Int, val headers: Map<String, String>)

    private fun sendRequest(
        method: String,
        uri: String,
        headers: Map<String, String>,
        body: String? = null
    ): RtspResponse {
        val seq = ++cSeq
        val sb = StringBuilder()
        sb.appendLine("$method $uri $RTSP_VERSION")
        sb.appendLine("CSeq: $seq")
        session?.let { sb.appendLine("Session: $it") }
        headers.forEach { (k, v) -> sb.appendLine("$k: $v") }
        sb.appendLine()
        body?.let { sb.append(it) }

        val out = writer ?: error("Not connected")
        out.print(sb.toString())
        out.flush()

        return readResponse()
    }

    private fun readResponse(): RtspResponse {
        val r = reader ?: error("Not connected")
        val statusLine = r.readLine() ?: error("Connection closed")
        val parts = statusLine.split(" ", limit = 3)
        val code = parts.getOrNull(1)?.toIntOrNull() ?: -1

        val headerMap = mutableMapOf<String, String>()
        var contentLength = 0
        while (true) {
            val line = r.readLine() ?: break
            if (line.isEmpty()) break
            val colon = line.indexOf(':')
            if (colon > 0) {
                val key   = line.substring(0, colon).trim().lowercase()
                val value = line.substring(colon + 1).trim()
                headerMap[key] = value
                if (key == "content-length") contentLength = value.toIntOrNull() ?: 0
            }
        }
        // Drain body if present
        if (contentLength > 0) {
            val buf = CharArray(contentLength)
            r.read(buf)
        }

        return RtspResponse(code, headerMap)
    }

    private fun checkResponse(resp: RtspResponse, expected: Int, method: String) {
        if (resp.code != expected) {
            error("$method failed: server responded ${resp.code}")
        }
    }

    private fun openUdpSockets() {
        val rtp  = DatagramSocket()
        val rtcp = DatagramSocket(rtp.localPort + 1)
        rtpPort   = rtp.localPort
        rtcpPort  = rtcp.localPort
        rtpSocket  = rtp
        rtcpSocket = rtcp
    }

    private fun parseServerRtpPort(transport: String): Int {
        // e.g. "RTP/AVP;unicast;server_port=1234-1235"
        val match = Regex("server_port=(\\d+)").find(transport)
        return match?.groupValues?.get(1)?.toIntOrNull() ?: 5004
    }

    private suspend fun awaitDisconnect() {
        // Keep coroutine alive; actual disconnection is detected via send errors in packetizer
        while (!shouldStop && connected) {
            delay(500)
            // Send a keepalive OPTIONS if needed (some servers timeout after 60s)
            try {
                sendRequest("OPTIONS", "rtsp://$host:$port$path", emptyMap())
            } catch (_: Exception) {
                connected = false
                break
            }
            delay(30_000) // every 30s
        }
    }

    private fun closeTransport() {
        try { controlSocket?.close() } catch (_: Exception) {}
        try { rtpSocket?.close()  }   catch (_: Exception) {}
        try { rtcpSocket?.close() }   catch (_: Exception) {}
        controlSocket = null
        rtpSocket = null
        rtcpSocket = null
        reader = null
        writer = null
        session = null
    }
}

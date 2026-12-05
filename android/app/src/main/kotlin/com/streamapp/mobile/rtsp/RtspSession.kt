package com.streamapp.mobile.rtsp

import android.util.Base64
import android.util.Log
import java.io.InputStream
import java.io.OutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.Socket
import java.util.UUID

/**
 * Handles a single RTSP client connection on behalf of [RtspServer].
 *
 * Supports:
 *  - OPTIONS / DESCRIBE / SETUP / PLAY / TEARDOWN
 *  - Two tracks: video (streamid=0) and audio (streamid=1)
 *  - UDP unicast transport
 *  - TCP interleaved transport (RFC 2326 §10.12)  ← preferred by VLC
 *    video: channels 0-1 / audio: channels 2-3
 *
 * DESCRIBE blocks up to 3 s waiting for SPS/PPS+ASC if the encoders
 * haven't produced them yet.
 */
class RtspSession(
    private val socket: Socket,
    private val server: RtspServer
) {
    companion object {
        private const val TAG = "RtspSession"
        private const val SPS_WAIT_MS = 3_000L   // must be < VLC's 5 s RTSP timeout
    }

    val id: String = UUID.randomUUID().toString().take(8)

    @Volatile var isPlaying: Boolean = false
        private set

    /** True once the client reached PLAY — used to decrement viewer count on disconnect. */
    @Volatile var wasPlaying: Boolean = false
        private set

    private val rawIn: InputStream  = socket.getInputStream()
    private val rawOut: OutputStream = socket.getOutputStream()

    // ── Per-track transport ───────────────────────────────────────────────
    // Track 0 = video, Track 1 = audio

    private var videoUseTcp = false
    private var videoTcpChannel = 0
    private var videoUdpSocket: DatagramSocket? = null
    private var clientAddress: InetAddress? = null   // shared by both UDP tracks
    private var videoClientRtpPort = -1

    private var audioSetup = false   // true once SETUP streamid=1 received
    private var audioUseTcp = false
    private var audioTcpChannel = 2
    private var audioUdpSocket: DatagramSocket? = null
    private var audioClientRtpPort = -1

    // ── Session lifecycle ─────────────────────────────────────────────────

    fun run() {
        Log.d(TAG, "[$id] connected from ${socket.inetAddress.hostAddress}")
        try {
            while (!socket.isClosed) {
                val req = readRequest() ?: break
                handleRequest(req)
                if (req.method == "TEARDOWN") break
            }
        } catch (e: Exception) {
            if (isPlaying) Log.d(TAG, "[$id] session ended: ${e.message}")
        } finally {
            close()
        }
    }

    fun close() {
        isPlaying = false
        try { videoUdpSocket?.close() } catch (_: Exception) {}
        try { audioUdpSocket?.close() } catch (_: Exception) {}
        try { socket.close()          } catch (_: Exception) {}
    }

    fun sendVideoRtp(packets: List<ByteArray>) {
        if (!isPlaying || socket.isClosed) return
        try {
            if (videoUseTcp) {
                for (packet in packets) sendTcpInterleaved(packet, videoTcpChannel)
            } else {
                val addr = clientAddress ?: return
                val udp  = videoUdpSocket ?: return
                for (packet in packets) {
                    if (packet.size > 65_507) continue
                    udp.send(DatagramPacket(packet, packet.size, addr, videoClientRtpPort))
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "[$id] video send error — closing: ${e::class.simpleName}: ${e.message}")
            close()
        }
    }

    fun sendAudioRtp(packets: List<ByteArray>) {
        if (!isPlaying || !audioSetup || socket.isClosed) return
        try {
            if (audioUseTcp) {
                for (packet in packets) sendTcpInterleaved(packet, audioTcpChannel)
            } else {
                val addr = clientAddress ?: return
                val udp  = audioUdpSocket ?: return
                for (packet in packets) {
                    if (packet.size > 65_507) continue
                    udp.send(DatagramPacket(packet, packet.size, addr, audioClientRtpPort))
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "[$id] audio send error — closing: ${e::class.simpleName}: ${e.message}")
            close()
        }
    }

    // ── Request parsing ───────────────────────────────────────────────────

    private data class RtspRequest(
        val method: String,
        val uri: String,
        val headers: Map<String, String>
    )

    private fun readRequest(): RtspRequest? {
        val firstLine = readLine() ?: return null
        val parts = firstLine.trim().split(" ")
        if (parts.size < 2) return null

        val headers = mutableMapOf<String, String>()
        var contentLength = 0
        while (true) {
            val line = readLine() ?: break
            if (line.isEmpty()) break
            val colon = line.indexOf(':')
            if (colon > 0) {
                val key   = line.substring(0, colon).trim()
                val value = line.substring(colon + 1).trim()
                headers[key.lowercase()] = value
                if (key.lowercase() == "content-length") contentLength = value.toIntOrNull() ?: 0
            }
        }
        if (contentLength > 0) {
            val buf = ByteArray(contentLength)
            var read = 0
            while (read < contentLength) {
                val n = rawIn.read(buf, read, contentLength - read)
                if (n < 0) break
                read += n
            }
        }
        return RtspRequest(parts[0], parts.getOrElse(1) { "*" }, headers)
    }

    private fun readLine(): String? {
        val sb = StringBuilder()
        var prev = -1
        while (true) {
            val b = rawIn.read()
            if (b < 0) return if (sb.isEmpty()) null else sb.toString()
            if (b == '\n'.code && prev == '\r'.code) {
                sb.deleteCharAt(sb.lastIndex)
                return sb.toString()
            }
            sb.append(b.toChar())
            prev = b
        }
    }

    // ── Request handling ──────────────────────────────────────────────────

    private fun handleRequest(req: RtspRequest) {
        val cseq = req.headers["cseq"] ?: "0"
        Log.d(TAG, "[$id] ${req.method}  CSeq=$cseq")

        when (req.method) {
            "OPTIONS"  -> handleOptions(cseq)
            "DESCRIBE" -> handleDescribe(cseq, req.uri, req.headers)
            "SETUP"    -> handleSetup(cseq, req)
            "PLAY"     -> handlePlay(cseq, req.headers)
            "TEARDOWN" -> handleTeardown(cseq)
            "GET_PARAMETER" -> sendResponse(cseq, "200 OK", mapOf("Session" to id))
            else -> sendResponse(cseq, "405 Method Not Allowed", emptyMap())
        }
    }

    /**
     * Returns true if the request is authenticated (or no auth is configured).
     * Sends a 401 with WWW-Authenticate and returns false if credentials are wrong/missing.
     */
    private fun requireAuth(cseq: String, headers: Map<String, String>): Boolean {
        val user = server.username ?: return true   // auth not configured
        val pass = server.password ?: ""
        val expected = "Basic " + Base64.encodeToString(
            "$user:$pass".toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
        val auth = headers["authorization"] ?: ""
        if (auth != expected) {
            sendResponse(cseq, "401 Unauthorized", mapOf(
                "WWW-Authenticate" to "Basic realm=\"EdgeCam\""
            ))
            Log.w(TAG, "[$id] auth failed")
            return false
        }
        return true
    }

    private fun handleOptions(cseq: String) {
        sendResponse(cseq, "200 OK", mapOf(
            "Public" to "OPTIONS, DESCRIBE, SETUP, TEARDOWN, PLAY, GET_PARAMETER"
        ))
    }

    private fun handleDescribe(cseq: String, uri: String, headers: Map<String, String>) {
        if (!requireAuth(cseq, headers)) return
        // Reject clients that don't know the secret stream path token
        if (!uri.contains(server.streamPath)) {
            sendResponse(cseq, "404 Not Found", emptyMap())
            Log.w(TAG, "[$id] DESCRIBE rejected — unknown path: $uri")
            return
        }
        if (!server.waitForCodecInfo(SPS_WAIT_MS)) {
            sendResponse(cseq, "503 Service Unavailable", mapOf("Retry-After" to "1"))
            return
        }

        val sps = server.sps!!
        val pps = server.pps!!
        val localIp = socket.localAddress.hostAddress ?: "0.0.0.0"

        val sdp = SdpBuilder.buildForServer(
            serverIp          = localIp,
            streamPath        = server.streamPath,
            sps               = sps,
            pps               = pps,
            fps               = server.fps,
            width             = server.width,
            height            = server.height,
            audioSampleRate   = server.audioSampleRate,
            audioChannelCount = server.audioChannelCount,
            asc               = server.asc
        )

        sendResponse(cseq, "200 OK", mapOf(
            "Content-Type"   to "application/sdp",
            "Content-Base"   to "rtsp://$localIp:${server.port}/${server.streamPath}/",
            "Content-Length" to sdp.toByteArray().size.toString()
        ), body = sdp)
    }

    private fun handleSetup(cseq: String, req: RtspRequest) {
        if (!requireAuth(cseq, req.headers)) return
        val transport = req.headers["transport"] ?: ""
        val isAudio   = req.uri.contains("streamid=1", ignoreCase = true)

        if (transport.contains("RTP/AVP/TCP", ignoreCase = true) ||
            transport.contains("interleaved", ignoreCase = true)) {
            // TCP interleaved — video uses channels 0-1, audio uses channels 2-3
            val defaultChannel = if (isAudio) 2 else 0
            val match   = Regex("interleaved=(\\d+)").find(transport)
            val channel = match?.groupValues?.get(1)?.toIntOrNull() ?: defaultChannel

            if (isAudio) {
                audioUseTcp    = true
                audioTcpChannel = channel
                audioSetup     = true
            } else {
                videoUseTcp    = true
                videoTcpChannel = channel
            }

            sendResponse(cseq, "200 OK", mapOf(
                "Session"   to "$id;timeout=60",
                "Transport" to "RTP/AVP/TCP;unicast;interleaved=$channel-${channel + 1}"
            ))
        } else {
            // UDP unicast
            val portMatch = Regex("client_port=(\\d+)(?:-(\\d+))?").find(transport)
            val clientRtpPort = portMatch?.groupValues?.get(1)?.toIntOrNull() ?: 5004
            clientAddress = socket.inetAddress

            if (isAudio) {
                val udp = DatagramSocket()
                audioUdpSocket    = udp
                audioClientRtpPort = clientRtpPort
                audioUseTcp       = false
                audioSetup        = true
                val serverPort = udp.localPort
                sendResponse(cseq, "200 OK", mapOf(
                    "Session"   to "$id;timeout=60",
                    "Transport" to "RTP/AVP;unicast;client_port=$clientRtpPort-${clientRtpPort + 1};server_port=$serverPort-${serverPort + 1}"
                ))
            } else {
                val udp = DatagramSocket()
                videoUdpSocket    = udp
                videoClientRtpPort = clientRtpPort
                videoUseTcp       = false
                val serverPort = udp.localPort
                sendResponse(cseq, "200 OK", mapOf(
                    "Session"   to "$id;timeout=60",
                    "Transport" to "RTP/AVP;unicast;client_port=$clientRtpPort-${clientRtpPort + 1};server_port=$serverPort-${serverPort + 1}"
                ))
            }
        }
    }

    private fun handlePlay(cseq: String, headers: Map<String, String>) {
        if (!requireAuth(cseq, headers)) return
        val localIp = socket.localAddress.hostAddress ?: "0.0.0.0"
        val base    = "rtsp://$localIp:${server.port}/${server.streamPath}"
        val rtpInfo = if (audioSetup)
            "url=$base/streamid=0,url=$base/streamid=1"
        else
            "url=$base/streamid=0"

        sendResponse(cseq, "200 OK", mapOf(
            "Session"  to "$id;timeout=60",
            "RTP-Info" to rtpInfo
        ))
        isPlaying  = true
        wasPlaying = true
        server.onSessionPlaying()
    }

    private fun handleTeardown(cseq: String) {
        sendResponse(cseq, "200 OK", mapOf("Session" to id))
        close()
    }

    // ── Transport ─────────────────────────────────────────────────────────

    private fun sendTcpInterleaved(packet: ByteArray, channel: Int) {
        val frame = ByteArray(4 + packet.size)
        frame[0] = '$'.code.toByte()
        frame[1] = channel.toByte()
        frame[2] = ((packet.size ushr 8) and 0xFF).toByte()
        frame[3] = (packet.size and 0xFF).toByte()
        System.arraycopy(packet, 0, frame, 4, packet.size)
        synchronized(rawOut) { rawOut.write(frame); rawOut.flush() }
    }

    // ── Response writer ───────────────────────────────────────────────────

    private fun sendResponse(
        cseq: String,
        status: String,
        headers: Map<String, String>,
        body: String? = null
    ) {
        val sb = StringBuilder()
        sb.append("RTSP/1.0 $status\r\n")
        sb.append("CSeq: $cseq\r\n")
        sb.append("Server: EdgeCam/1.0\r\n")
        headers.forEach { (k, v) -> sb.append("$k: $v\r\n") }
        sb.append("\r\n")
        if (body != null) sb.append(body)

        try {
            synchronized(rawOut) {
                rawOut.write(sb.toString().toByteArray(Charsets.ISO_8859_1))
                rawOut.flush()
            }
        } catch (e: Exception) {
            Log.e(TAG, "[$id] response write error: ${e.message}")
        }
    }
}

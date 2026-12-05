package com.streamapp.mobile.rtsp

import android.util.Base64

/**
 * Builds the SDP body for an RTSP ANNOUNCE request.
 * Includes H.264 codec parameters (SPS/PPS) extracted from the encoder.
 */
object SdpBuilder {

    /**
     * SDP for RTSP server (DESCRIBE response) — sent to viewers connecting to the phone.
     */
    fun buildForServer(
        serverIp: String,
        streamPath: String,
        sps: ByteArray,
        pps: ByteArray,
        fps: Int,
        width: Int,
        height: Int,
        bitrateKbps: Int = 1500,
        // Audio track — omitted from SDP when asc is null
        audioSampleRate: Int = 0,
        audioChannelCount: Int = 0,
        asc: ByteArray? = null
    ): String {
        val spsB64 = android.util.Base64.encodeToString(sps, android.util.Base64.NO_WRAP)
        val ppsB64 = android.util.Base64.encodeToString(pps, android.util.Base64.NO_WRAP)
        val profileLevelId = if (sps.size >= 4) {
            "%02X%02X%02X".format(
                sps[1].toInt() and 0xFF,
                sps[2].toInt() and 0xFF,
                sps[3].toInt() and 0xFF
            )
        } else "42001F"

        return buildString {
            appendLine("v=0")
            appendLine("o=- ${System.currentTimeMillis()} 1 IN IP4 $serverIp")
            appendLine("s=EdgeCam Live")
            appendLine("i=Live stream from $streamPath")
            appendLine("c=IN IP4 $serverIp")
            appendLine("t=0 0")
            appendLine("a=tool:EdgeCam")
            appendLine("a=type:broadcast")
            appendLine("a=control:*")        // session-level aggregate control — required by VLC/ffplay
            appendLine("a=range:npt=now-")  // live stream — no seek; tells players to minimize buffer
            // ── Video track ─────────────────────────────────────────────
            appendLine("m=video 0 RTP/AVP 96")
            appendLine("b=AS:$bitrateKbps")
            appendLine("a=rtpmap:96 H264/90000")
            appendLine("a=fmtp:96 packetization-mode=1;profile-level-id=$profileLevelId;sprop-parameter-sets=$spsB64,$ppsB64")
            appendLine("a=framerate:$fps")
            appendLine("a=cliprect:0,0,$height,$width")
            appendLine("a=framesize:96 $width-$height")
            appendLine("a=sendonly")
            // ── Audio track ─────────────────────────────────────────────
            if (asc != null && audioSampleRate > 0) {
                val ascHex = asc.joinToString("") { "%02X".format(it.toInt() and 0xFF) }
                appendLine("a=control:streamid=0")
                appendLine("m=audio 0 RTP/AVP 97")
                appendLine("a=rtpmap:97 MPEG4-GENERIC/$audioSampleRate/$audioChannelCount")
                appendLine("a=fmtp:97 streamtype=5;profile-level-id=1;mode=AAC-hbr;sizelength=13;indexlength=3;indexdeltalength=3;config=$ascHex")
                appendLine("a=sendonly")
                append("a=control:streamid=1")
            } else {
                append("a=control:streamid=0")
            }
        }
    }

    /**
     * SDP for RTSP client (ANNOUNCE) — sent to an upstream server like mediamtx.
     * @param sps  Raw SPS NAL unit (without start code)
     * @param pps  Raw PPS NAL unit (without start code)
     * @param fps  Frames per second
     */
    fun build(
        sessionName: String = "IPCamera",
        sps: ByteArray,
        pps: ByteArray,
        fps: Int,
        width: Int,
        height: Int
    ): String {
        val spsB64 = Base64.encodeToString(sps, Base64.NO_WRAP)
        val ppsB64 = Base64.encodeToString(pps, Base64.NO_WRAP)

        // Extract profile/level from SPS bytes (bytes 1-3 after NAL header)
        val profileLevelId = if (sps.size >= 4) {
            "%02X%02X%02X".format(
                sps[1].toInt() and 0xFF,
                sps[2].toInt() and 0xFF,
                sps[3].toInt() and 0xFF
            )
        } else "42001F"

        return buildString {
            appendLine("v=0")
            appendLine("o=- ${System.currentTimeMillis()} 1 IN IP4 127.0.0.1")
            appendLine("s=$sessionName")
            appendLine("i=Android IP Camera")
            appendLine("t=0 0")
            appendLine("a=tool:stream_app_mobile")
            appendLine("a=type:broadcast")
            appendLine("a=control:*")
            appendLine("a=range:npt=0-")
            appendLine("m=video 0 RTP/AVP 96")
            appendLine("c=IN IP4 0.0.0.0")
            appendLine("b=AS:${4096}") // max bandwidth hint kbps
            appendLine("a=rtpmap:96 H264/90000")
            appendLine("a=fmtp:96 packetization-mode=1;profile-level-id=$profileLevelId;sprop-parameter-sets=$spsB64,$ppsB64")
            appendLine("a=framerate:$fps")
            appendLine("a=cliprect:0,0,$height,$width")
            appendLine("a=framesize:96 $width-$height")
            appendLine("a=sendonly")
            append("a=control:streamid=0")
        }
    }
}

package com.streamapp.mobile.rtsp

import java.nio.ByteBuffer

/**
 * RFC 3640 — RTP Payload Format for MPEG-4 Audio (AAC-hbr mode)
 *
 * Each RTP packet carries exactly one AAC ES frame (Access Unit).
 *
 * Payload layout:
 *   [2 bytes]  AU-headers-length  = 0x00 0x10  (= 16 bits — one 16-bit AU-Header)
 *   [2 bytes]  AU-Header          = (frameSize << 3) | 0x00
 *              bits 15..3 = AU size in bytes (sizelength=13)
 *              bits  2..0 = AU-Index = 0  (indexlength=3)
 *   [N bytes]  Raw AAC ES frame (no ADTS header)
 *
 * SDP fmtp parameters this matches:
 *   mode=AAC-hbr;sizelength=13;indexlength=3;indexdeltalength=3
 *
 * The RTP timestamp clock equals the audio sample rate (44100, 48000, …)
 * so it differs from the video 90 kHz clock.  The SDP rtpmap clock must
 * match the clockRate passed here.
 */
class AacRtpPacketizer(
    private val payloadType: Int = 97,
    private val clockRate: Int = 44100,
    private val ssrc: Int = (Math.random() * Int.MAX_VALUE).toInt()
) {
    companion object {
        private const val RTP_HEADER_SIZE = 12
    }

    @Volatile private var sequenceNumber: Int = (Math.random() * 65535).toInt()
    @Volatile private var timestampOffset: Long = (Math.random() * 0xFFFFFFFFL).toLong()

    /**
     * Wraps one raw AAC ES frame in a single RFC 3640 RTP packet.
     * @param aacFrame   Raw AAC ES bytes (no ADTS header) — one MediaCodec output buffer
     * @param ptsMicros  Presentation timestamp in microseconds (from encoder PTS counter)
     */
    fun buildPackets(aacFrame: ByteArray, ptsMicros: Long): List<ByteArray> {
        val rtpTs   = ptsToRtpTimestamp(ptsMicros)
        val fSize   = aacFrame.size

        // AU-Header section: 2-byte length field + 2-byte AU-Header
        val payload = ByteArray(4 + fSize)
        payload[0] = 0x00                            // AU-headers-length high = 16 bits
        payload[1] = 0x10                            // AU-headers-length low  = 16 bits
        payload[2] = ((fSize shr 5) and 0xFF).toByte()   // AU-Header: top 8 of (size<<3)
        payload[3] = ((fSize shl 3) and 0xFF).toByte()   // AU-Header: bottom 8 of (size<<3) | index=0
        System.arraycopy(aacFrame, 0, payload, 4, fSize)

        // M=1: last (and only) AU in this packet — tells VLC the frame is complete
        return listOf(buildRtpPacket(marker = true, timestamp = rtpTs, payload = payload))
    }

    // ── RTP packet assembly ───────────────────────────────────────────────

    private fun buildRtpPacket(marker: Boolean, timestamp: Long, payload: ByteArray): ByteArray {
        val seq = nextSequenceNumber()
        val buf = ByteBuffer.allocate(RTP_HEADER_SIZE + payload.size)

        buf.put((2 shl 6).toByte())                                 // V=2, P=0, X=0, CC=0
        buf.put(((if (marker) 0x80 else 0x00) or (payloadType and 0x7F)).toByte())
        buf.putShort(seq.toShort())
        buf.putInt((timestamp and 0xFFFFFFFFL).toInt())
        buf.putInt(ssrc)
        buf.put(payload)

        return buf.array()
    }

    private fun nextSequenceNumber(): Int {
        sequenceNumber = (sequenceNumber + 1) and 0xFFFF
        return sequenceNumber
    }

    private fun ptsToRtpTimestamp(ptsMicros: Long): Long {
        val ticks = (ptsMicros * clockRate) / 1_000_000L
        return (timestampOffset + ticks) and 0xFFFFFFFFL
    }
}

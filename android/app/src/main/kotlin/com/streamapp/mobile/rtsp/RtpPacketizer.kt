package com.streamapp.mobile.rtsp

import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.io.OutputStream
import java.nio.ByteBuffer

/**
 * RFC 6184 — RTP Payload Format for H.264 Video
 *
 * Handles:
 *  - Single NAL unit packets  (NAL size <= MAX_PACKET)
 *  - FU-A fragmentation       (NAL size >  MAX_PACKET)
 *
 * Supports both:
 *  - UDP datagrams
 *  - TCP interleaved (RFC 2326 §10.12)
 */
class RtpPacketizer(
    private val payloadType: Int = 96,
    private val ssrc: Int = (Math.random() * Int.MAX_VALUE).toInt()
) {

    companion object {
        private const val RTP_VERSION = 2
        private const val MAX_PACKET_SIZE = 1400      // bytes, safe MTU headroom
        private const val RTP_HEADER_SIZE = 12
        private const val CLOCK_RATE = 90000           // H.264 90 kHz clock
    }

    @Volatile private var sequenceNumber: Int = (Math.random() * 65535).toInt()
    @Volatile private var timestampOffset: Long = (Math.random() * Long.MAX_VALUE).toLong()

    // UDP transport state
    private var udpSocket: DatagramSocket? = null
    private var remoteAddress: InetAddress? = null
    private var remotePort: Int = 0

    // TCP interleaved transport state
    private var tcpOutputStream: OutputStream? = null
    private var interleavedChannel: Int = 0

    // Callbacks for bytes-sent accounting
    var onBytesSent: ((Int) -> Unit)? = null

    fun configureUdp(socket: DatagramSocket, address: InetAddress, port: Int) {
        udpSocket = socket
        remoteAddress = address
        remotePort = port
        tcpOutputStream = null
    }

    fun configureTcp(outputStream: OutputStream, channel: Int = 0) {
        tcpOutputStream = outputStream
        interleavedChannel = channel
        udpSocket = null
    }

    /**
     * Packetize one complete NAL unit and **send** it via the configured transport.
     * @param nalUnit   Raw NAL unit bytes (no start code)
     * @param ptsMicros Presentation timestamp in microseconds
     */
    fun packetize(nalUnit: ByteArray, ptsMicros: Long) {
        val rtpTimestamp = ptsToRtpTimestamp(ptsMicros)
        if (nalUnit.size <= MAX_PACKET_SIZE - RTP_HEADER_SIZE) {
            sendSingleNal(nalUnit, rtpTimestamp, marker = true)
        } else {
            sendFuA(nalUnit, rtpTimestamp)
        }
    }

    /**
     * Packetize one complete NAL unit and **return** the RTP packets without sending.
     * Used by [com.streamapp.mobile.rtsp.RtspServer] to broadcast to multiple sessions.
     */
    fun buildPackets(nalUnit: ByteArray, ptsMicros: Long): List<ByteArray> {
        val rtpTimestamp = ptsToRtpTimestamp(ptsMicros)
        val packets = mutableListOf<ByteArray>()

        if (nalUnit.size <= MAX_PACKET_SIZE - RTP_HEADER_SIZE) {
            packets += buildRtpPacket(marker = true, timestamp = rtpTimestamp, payload = nalUnit)
        } else {
            // FU-A fragmentation
            val nalHeader = nalUnit[0]
            val nalType   = nalHeader.toInt() and 0x1F
            val maxPayload = MAX_PACKET_SIZE - RTP_HEADER_SIZE - 2
            var offset = 1
            var first = true
            while (offset < nalUnit.size) {
                val chunkSize = minOf(nalUnit.size - offset, maxPayload)
                val isLast    = (offset + chunkSize) >= nalUnit.size
                val fuIndicator = ((nalHeader.toInt() and 0xE0) or 28).toByte()
                val fuHeader    = buildFuHeader(
                    start = first, end = isLast, reserved = false, nalType = nalType
                )
                val payload = ByteArray(2 + chunkSize)
                payload[0] = fuIndicator
                payload[1] = fuHeader
                System.arraycopy(nalUnit, offset, payload, 2, chunkSize)
                packets += buildRtpPacket(marker = isLast, timestamp = rtpTimestamp, payload = payload)
                offset += chunkSize
                first = false
            }
        }
        return packets
    }

    // ── Single NAL Unit Packet ─────────────────────────────────────────────

    private fun sendSingleNal(nal: ByteArray, timestamp: Long, marker: Boolean) {
        val packet = buildRtpPacket(
            marker = marker,
            timestamp = timestamp,
            payload = nal
        )
        send(packet)
    }

    // ── FU-A Fragmentation ────────────────────────────────────────────────

    private fun sendFuA(nal: ByteArray, timestamp: Long) {
        val nalHeader = nal[0]
        val nalType   = nalHeader.toInt() and 0x1F
        val nri       = (nalHeader.toInt() and 0x60) ushr 5

        val maxPayload = MAX_PACKET_SIZE - RTP_HEADER_SIZE - 2 // 2 = FU indicator + FU header
        var offset = 1 // skip original NAL header
        var first = true

        while (offset < nal.size) {
            val remaining = nal.size - offset
            val chunkSize = minOf(remaining, maxPayload)
            val isLast = (offset + chunkSize) >= nal.size

            // FU indicator byte
            val fuIndicator = ((nalHeader.toInt() and 0xE0) or 28).toByte() // type = 28 (FU-A)
            // FU header byte
            val fuHeader = buildFuHeader(
                start = first,
                end = isLast,
                reserved = false,
                nalType = nalType
            )

            val payload = ByteArray(2 + chunkSize)
            payload[0] = fuIndicator
            payload[1] = fuHeader
            System.arraycopy(nal, offset, payload, 2, chunkSize)

            val packet = buildRtpPacket(
                marker = isLast,
                timestamp = timestamp,
                payload = payload
            )
            send(packet)

            offset += chunkSize
            first = false
        }
    }

    private fun buildFuHeader(start: Boolean, end: Boolean, reserved: Boolean, nalType: Int): Byte {
        var b = nalType and 0x1F
        if (reserved) b = b or 0x20
        if (end)      b = b or 0x40
        if (start)    b = b or 0x80
        return b.toByte()
    }

    // ── RTP Packet Assembly ───────────────────────────────────────────────

    private fun buildRtpPacket(marker: Boolean, timestamp: Long, payload: ByteArray): ByteArray {
        val seq = nextSequenceNumber()
        val buf = ByteBuffer.allocate(RTP_HEADER_SIZE + payload.size)

        // Byte 0: V=2, P=0, X=0, CC=0
        buf.put(((RTP_VERSION shl 6)).toByte())
        // Byte 1: M bit + PT
        val m = if (marker) 0x80 else 0x00
        buf.put((m or (payloadType and 0x7F)).toByte())
        // Bytes 2-3: Sequence number
        buf.putShort(seq.toShort())
        // Bytes 4-7: Timestamp
        buf.putInt((timestamp and 0xFFFFFFFFL).toInt())
        // Bytes 8-11: SSRC
        buf.putInt(ssrc)
        // Payload
        buf.put(payload)

        return buf.array()
    }

    // ── Transport ─────────────────────────────────────────────────────────

    private fun send(packet: ByteArray) {
        try {
            val udp = udpSocket
            val tcp = tcpOutputStream

            if (udp != null && remoteAddress != null) {
                udp.send(DatagramPacket(packet, packet.size, remoteAddress, remotePort))
            } else if (tcp != null) {
                // RFC 2326 interleaved framing: $ channel length[2] data
                val frame = ByteArray(4 + packet.size)
                frame[0] = '$'.code.toByte()
                frame[1] = interleavedChannel.toByte()
                frame[2] = ((packet.size ushr 8) and 0xFF).toByte()
                frame[3] = (packet.size and 0xFF).toByte()
                System.arraycopy(packet, 0, frame, 4, packet.size)
                synchronized(tcp) { tcp.write(frame); tcp.flush() }
            }

            onBytesSent?.invoke(packet.size)
        } catch (_: Exception) { /* swallowed — pipeline will notice via disconnect */ }
    }

    // ── Utilities ─────────────────────────────────────────────────────────

    private fun nextSequenceNumber(): Int {
        sequenceNumber = (sequenceNumber + 1) and 0xFFFF
        return sequenceNumber
    }

    private fun ptsToRtpTimestamp(ptsMicros: Long): Long {
        // H.264 RTP timestamp units = 90000 Hz
        val ticks = (ptsMicros * CLOCK_RATE) / 1_000_000L
        return (timestampOffset + ticks) and 0xFFFFFFFFL
    }
}

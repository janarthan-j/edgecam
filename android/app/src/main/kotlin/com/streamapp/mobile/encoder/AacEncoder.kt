package com.streamapp.mobile.encoder

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaRecorder
import android.util.Log

/**
 * AAC-LC audio encoder.
 *
 * Pipeline:
 *   Microphone → AudioRecord (PCM 16-bit) → MediaCodec (AAC-LC) → raw AAC ES → callback
 *
 * Runs a synchronous encode loop on a dedicated thread:
 *   1. AudioRecord.read() fills a PCM buffer
 *   2. MediaCodec.dequeueInputBuffer / queueInputBuffer feeds PCM to the encoder
 *   3. MediaCodec.dequeueOutputBuffer drains AAC frames to onAacFrame callback
 *
 * PTS is computed from a sample-count accumulator (not System.nanoTime()) for
 * jitter-free A/V sync.
 */
class AacEncoder(
    private val sampleRate: Int = 44100,
    private val channelCount: Int = 1,
    private val bitrate: Int = 64_000,
    private val onAacFrame: (ByteArray, Long) -> Unit,
    private val onError: (String) -> Unit
) {
    companion object {
        private const val TAG = "AacEncoder"
        private const val MIME = MediaFormat.MIMETYPE_AUDIO_AAC
        private const val DEQUEUE_TIMEOUT_US = 10_000L
    }

    private var audioRecord: AudioRecord? = null
    private var codec: MediaCodec? = null
    private var encodeThread: Thread? = null

    // Actual values reported by AudioRecord after construction
    var actualSampleRate: Int = sampleRate; private set
    var actualChannelCount: Int = channelCount; private set

    private var minBufSize: Int = 0

    @Volatile private var running = false

    @SuppressLint("MissingPermission")
    fun prepare() {
        val channelConfig = if (channelCount == 1)
            AudioFormat.CHANNEL_IN_MONO
        else
            AudioFormat.CHANNEL_IN_STEREO

        minBufSize = maxOf(
            AudioRecord.getMinBufferSize(sampleRate, channelConfig, AudioFormat.ENCODING_PCM_16BIT),
            sampleRate * channelCount * 2 / 10   // at least 100 ms of PCM
        )

        val rec = AudioRecord(
            MediaRecorder.AudioSource.MIC,
            sampleRate,
            channelConfig,
            AudioFormat.ENCODING_PCM_16BIT,
            minBufSize * 2
        )

        if (rec.state != AudioRecord.STATE_INITIALIZED) {
            rec.release()
            onError("AudioRecord init failed — check RECORD_AUDIO permission")
            return
        }

        audioRecord = rec
        actualSampleRate   = rec.sampleRate
        actualChannelCount = if (channelCount == 1) 1 else 2

        val format = MediaFormat.createAudioFormat(MIME, actualSampleRate, actualChannelCount).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, minBufSize * 2)
        }

        val enc = MediaCodec.createEncoderByType(MIME)
        enc.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        enc.start()
        codec = enc

        Log.d(TAG, "AacEncoder prepared  ${actualSampleRate}Hz  ch=$actualChannelCount  ${bitrate/1000}kbps")
    }

    fun start() {
        if (codec == null || audioRecord == null) {
            onError("AacEncoder.start() called before prepare()")
            return
        }
        running = true
        encodeThread = Thread(::encodeLoop, "AacEncoder").also { it.start() }
    }

    fun stop() {
        running = false
        encodeThread?.join(3_000)
        encodeThread = null
        try { audioRecord?.stop();   audioRecord?.release() } catch (e: Exception) { Log.e(TAG, "AudioRecord stop: ${e.message}") }
        try { codec?.stop();         codec?.release()       } catch (e: Exception) { Log.e(TAG, "Codec stop: ${e.message}") }
        audioRecord = null
        codec = null
        Log.d(TAG, "AacEncoder stopped")
    }

    // ── Encode loop ───────────────────────────────────────────────────────

    private fun encodeLoop() {
        val pcmBuf = ByteArray(minBufSize)
        val bufInfo = MediaCodec.BufferInfo()
        var ptsUs = 0L
        val bytesPerSample = 2 * actualChannelCount   // PCM_16BIT = 2 bytes

        try {
            audioRecord?.startRecording()

            while (running) {
                // 1. Read PCM from mic
                val bytesRead = audioRecord?.read(pcmBuf, 0, pcmBuf.size) ?: break
                if (bytesRead < 0) {
                    Log.w(TAG, "AudioRecord.read returned $bytesRead — stopping")
                    break
                }
                if (bytesRead == 0) continue

                // 2. Feed PCM to encoder
                val inIdx = codec?.dequeueInputBuffer(DEQUEUE_TIMEOUT_US) ?: break
                if (inIdx >= 0) {
                    val inBuf = codec?.getInputBuffer(inIdx) ?: break
                    inBuf.clear()
                    inBuf.put(pcmBuf, 0, bytesRead)
                    codec?.queueInputBuffer(inIdx, 0, bytesRead, ptsUs, 0)
                    // Advance PTS by the exact number of samples just encoded
                    val samples = bytesRead / bytesPerSample
                    ptsUs += samples * 1_000_000L / actualSampleRate
                }

                // 3. Drain encoded output
                var outIdx = codec?.dequeueOutputBuffer(bufInfo, 0) ?: break
                while (outIdx >= 0) {
                    if (bufInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0 && bufInfo.size > 0) {
                        val outBuf = codec?.getOutputBuffer(outIdx)
                        if (outBuf != null) {
                            val frame = ByteArray(bufInfo.size)
                            outBuf.position(bufInfo.offset)
                            outBuf.get(frame)
                            onAacFrame(frame, bufInfo.presentationTimeUs)
                        }
                    }
                    codec?.releaseOutputBuffer(outIdx, false)
                    outIdx = codec?.dequeueOutputBuffer(bufInfo, 0) ?: break
                }
            }
        } catch (e: Exception) {
            if (running) {
                Log.e(TAG, "Encode loop error: ${e.message}", e)
                onError("AAC encoder error: ${e.message}")
            }
        } finally {
            try { audioRecord?.stop() } catch (_: Exception) {}
        }
    }
}

package com.kidwatch.mirror.capture

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.projection.MediaProjection
import android.os.Build
import androidx.core.content.ContextCompat
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Captures internal playback audio (YouTube, games, media) on Android 10+ (API 29+)
 * using official AudioPlaybackCaptureConfiguration tied to MediaProjection.
 *
 * Captures at native 48 kHz AudioFlinger rate (universal across Samsung/Xiaomi/Oppo/Pixel)
 * and downsamples 3:1 to 16 kHz Mono 16-bit PCM (~32 KB/s) for low-bandwidth streaming.
 */
class AudioPlaybackCaptureEngine(
    private val context: Context,
    private val mediaProjection: MediaProjection,
    private val onAudioPacket: (ByteArray) -> Unit
) {
    private val isRunning = AtomicBoolean(false)
    private var captureThread: Thread? = null
    private var audioRecord: AudioRecord? = null

    fun setEnabled(enabled: Boolean) {
        if (enabled) {
            start()
        } else {
            stop()
        }
    }

    @SuppressLint("MissingPermission")
    fun start() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        if (ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.RECORD_AUDIO
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        if (!isRunning.compareAndSet(false, true)) return

        captureThread = Thread({
            try {
                val config = AudioPlaybackCaptureConfiguration.Builder(mediaProjection)
                    .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                    .addMatchingUsage(AudioAttributes.USAGE_GAME)
                    .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                    .build()

                // Try native 48kHz first (downsample 3:1 -> 16kHz), fallback to direct 16kHz
                val (record, decimationFactor) = createBestAudioRecord(config) ?: return@Thread
                audioRecord = record
                record.startRecording()

                val captureShortsPerChunk = OUT_SAMPLES_PER_CHUNK * decimationFactor
                val captureBuf = ShortArray(captureShortsPerChunk)

                while (isRunning.get()) {
                    val shortsRead = record.read(captureBuf, 0, captureBuf.size)
                    if (shortsRead <= 0) continue

                    val outSamples = shortsRead / decimationFactor
                    if (outSamples <= 0) continue

                    // Framed packet: byte[0] = 0x03, followed by little-endian 16-bit mono PCM @ 16kHz
                    val packet = ByteArray(1 + outSamples * 2)
                    packet[0] = FRAME_TYPE_AUDIO_PCM
                    var outIdx = 1
                    var inIdx = 0
                    while (inIdx + decimationFactor <= shortsRead && outIdx + 1 < packet.size) {
                        // Simple box-filter average over decimationFactor samples to reduce aliasing
                        var sum = 0
                        for (k in 0 until decimationFactor) {
                            sum += captureBuf[inIdx + k].toInt()
                        }
                        val avg = (sum / decimationFactor).coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                        packet[outIdx] = (avg and 0xff).toByte()
                        packet[outIdx + 1] = ((avg shr 8) and 0xff).toByte()
                        outIdx += 2
                        inIdx += decimationFactor
                    }
                    onAudioPacket(packet)
                }
            } catch (_: Throwable) {
                // Gracefully stop if device OEM restricts internal audio capture
            } finally {
                releaseAudioRecord()
                isRunning.set(false)
            }
        }, "ScrMirrorAudioCapture").apply { start() }
    }

    @SuppressLint("MissingPermission")
    private fun createBestAudioRecord(config: AudioPlaybackCaptureConfiguration): Pair<AudioRecord, Int>? {
        val candidates = listOf(
            Pair(48_000, 3), // 48kHz / 3 = exact 16kHz
            Pair(16_000, 1)  // direct 16kHz fallback
        )
        for ((rate, factor) in candidates) {
            try {
                val minBuf = AudioRecord.getMinBufferSize(
                    rate,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT
                )
                if (minBuf <= 0) continue

                val desiredBuf = maxOf(minBuf * 2, OUT_SAMPLES_PER_CHUNK * factor * 4)
                val audioFormat = AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(rate)
                    .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                    .build()

                val rec = AudioRecord.Builder()
                    .setAudioFormat(audioFormat)
                    .setBufferSizeInBytes(desiredBuf)
                    .setAudioPlaybackCaptureConfig(config)
                    .build()

                if (rec.state == AudioRecord.STATE_INITIALIZED) {
                    return Pair(rec, factor)
                }
                rec.release()
            } catch (_: Throwable) {
                // Try next candidate
            }
        }
        return null
    }

    fun stop() {
        isRunning.set(false)
        releaseAudioRecord()
        captureThread?.interrupt()
        captureThread = null
    }

    private fun releaseAudioRecord() {
        try {
            audioRecord?.stop()
        } catch (_: Exception) {
        }
        try {
            audioRecord?.release()
        } catch (_: Exception) {
        }
        audioRecord = null
    }

    companion object {
        const val FRAME_TYPE_AUDIO_PCM: Byte = 0x03
        const val SAMPLE_RATE = 16_000
        // 40 ms @ 16kHz = 640 samples = 1280 bytes
        private const val OUT_SAMPLES_PER_CHUNK = 640
    }
}

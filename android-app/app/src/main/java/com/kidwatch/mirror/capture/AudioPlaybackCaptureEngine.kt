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
 * Runs ONLY when parent enables audio; 0% CPU and 0 bytes when muted.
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

                val audioFormat = AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(SAMPLE_RATE)
                    .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                    .build()

                val minBuf = AudioRecord.getMinBufferSize(
                    SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT
                ).coerceAtLeast(CHUNK_BYTES * 2)

                val record = AudioRecord.Builder()
                    .setAudioFormat(audioFormat)
                    .setBufferSizeInBytes(minBuf)
                    .setAudioPlaybackCaptureConfig(config)
                    .build()

                audioRecord = record
                record.startRecording()

                val pcmBuffer = ByteArray(CHUNK_BYTES)
                while (isRunning.get()) {
                    val read = record.read(pcmBuffer, 0, pcmBuffer.size)
                    if (read > 0) {
                        val packet = ByteArray(1 + read)
                        packet[0] = FRAME_TYPE_AUDIO_PCM
                        System.arraycopy(pcmBuffer, 0, packet, 1, read)
                        onAudioPacket(packet)
                    }
                }
            } catch (_: Throwable) {
                // Gracefully stop if device OEM restricts internal audio capture
            } finally {
                releaseAudioRecord()
                isRunning.set(false)
            }
        }, "KidWatchAudioCapture").apply { start() }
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
        // 40 ms of 16kHz 16-bit mono PCM = 1280 bytes
        private const val CHUNK_BYTES = 1280
    }
}

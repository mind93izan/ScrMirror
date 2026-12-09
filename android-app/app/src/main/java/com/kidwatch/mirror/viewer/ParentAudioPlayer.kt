package com.kidwatch.mirror.viewer

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import com.kidwatch.mirror.capture.AudioPlaybackCaptureEngine
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Low-latency PCM AudioTrack player for playing internal screen audio
 * streamed from the child's device (16kHz Mono 16-bit PCM).
 */
class ParentAudioPlayer {

    private val isPlaying = AtomicBoolean(false)
    private val queue = LinkedBlockingQueue<ByteArray>(24)
    private var playThread: Thread? = null
    private var audioTrack: AudioTrack? = null

    fun setEnabled(enabled: Boolean) {
        if (enabled) start() else stop()
    }

    fun enqueuePcm(pcmBytes: ByteArray) {
        if (!isPlaying.get() || pcmBytes.isEmpty()) return
        if (!queue.offer(pcmBytes)) {
            // Drop oldest chunk to keep audio latency low
            queue.poll()
            queue.offer(pcmBytes)
        }
    }

    fun start() {
        if (!isPlaying.compareAndSet(false, true)) return
        queue.clear()

        playThread = Thread({
            try {
                val sampleRate = AudioPlaybackCaptureEngine.SAMPLE_RATE
                val minBuf = AudioTrack.getMinBufferSize(
                    sampleRate,
                    AudioFormat.CHANNEL_OUT_MONO,
                    AudioFormat.ENCODING_PCM_16BIT
                ).coerceAtLeast(2560)

                val track = AudioTrack.Builder()
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                            .build()
                    )
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(sampleRate)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                            .build()
                    )
                    .setBufferSizeInBytes(minBuf)
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .build()

                audioTrack = track
                track.play()

                while (isPlaying.get()) {
                    val chunk = queue.take()
                    if (!isPlaying.get()) break
                    track.write(chunk, 0, chunk.size)
                }
            } catch (_: InterruptedException) {
                // Normal stop
            } catch (_: Throwable) {
                // Ignore audio output error
            } finally {
                releaseTrack()
                isPlaying.set(false)
            }
        }, "KidWatchParentAudio").apply { start() }
    }

    fun stop() {
        isPlaying.set(false)
        queue.clear()
        playThread?.interrupt()
        playThread = null
        releaseTrack()
    }

    private fun releaseTrack() {
        try {
            audioTrack?.pause()
            audioTrack?.flush()
            audioTrack?.stop()
        } catch (_: Exception) {
        }
        try {
            audioTrack?.release()
        } catch (_: Exception) {
        }
        audioTrack = null
    }
}

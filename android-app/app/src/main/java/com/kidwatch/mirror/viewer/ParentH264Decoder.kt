package com.kidwatch.mirror.viewer

import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Handler
import android.os.HandlerThread
import android.view.Surface

/**
 * Hardware-accelerated H.264 MediaCodec decoder rendering directly to a SurfaceView's Surface
 * for smooth 24-30 FPS low-latency mirroring on the Parent's Android phone.
 */
class ParentH264Decoder(
    private val onVideoSizeChanged: (width: Int, height: Int) -> Unit,
    private val onFrameRendered: () -> Unit,
    private val onNeedKeyframe: () -> Unit
) {
    private val decodeThread = HandlerThread("KidWatchParentDecoder").apply { start() }
    private val decodeHandler = Handler(decodeThread.looper)
    private val bufferInfo = MediaCodec.BufferInfo()

    private var surface: Surface? = null
    private var codec: MediaCodec? = null
    private var waitingForKeyframe: Boolean = true
    private var pendingKeyframe: ByteArray? = null
    private var presentationTimeUs: Long = 0L

    fun attachSurface(newSurface: Surface) {
        decodeHandler.post {
            surface = newSurface
            startCodecLocked()
            pendingKeyframe?.let { cachedKey ->
                pendingKeyframe = null
                decodeFrameLocked(cachedKey, isKeyframe = true)
            }
        }
    }

    fun detachSurface() {
        decodeHandler.post {
            releaseCodecLocked()
            surface = null
        }
    }

    fun resetForReconnect() {
        decodeHandler.post {
            waitingForKeyframe = true
            pendingKeyframe = null
            releaseCodecLocked()
            if (surface != null) {
                startCodecLocked()
            }
        }
    }

    fun submitPacket(payload: ByteArray, isKeyframe: Boolean) {
        decodeHandler.post {
            if (surface == null) {
                if (isKeyframe) {
                    pendingKeyframe = payload
                }
                return@post
            }

            if (codec == null) {
                startCodecLocked()
            }

            if (waitingForKeyframe) {
                if (!isKeyframe) return@post
                waitingForKeyframe = false
            }

            decodeFrameLocked(payload, isKeyframe)
        }
    }

    fun release() {
        decodeHandler.post {
            releaseCodecLocked()
            surface = null
        }
        decodeThread.quitSafely()
    }

    private fun startCodecLocked() {
        val targetSurface = surface ?: return
        if (!targetSurface.isValid) return
        releaseCodecLocked()

        try {
            val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, 540, 960)
            val decoder = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            decoder.configure(format, targetSurface, null, 0)
            decoder.start()
            codec = decoder
            waitingForKeyframe = true
            presentationTimeUs = 0L
        } catch (_: Throwable) {
            releaseCodecLocked()
        }
    }

    private fun decodeFrameLocked(payload: ByteArray, isKeyframe: Boolean) {
        val decoder = codec ?: return
        try {
            val inputIndex = decoder.dequeueInputBuffer(15_000L)
            if (inputIndex >= 0) {
                val inputBuffer = decoder.getInputBuffer(inputIndex)
                if (inputBuffer != null) {
                    inputBuffer.clear()
                    inputBuffer.put(payload)
                    presentationTimeUs += 33_333L
                    val flags = if (isKeyframe) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
                    decoder.queueInputBuffer(inputIndex, 0, payload.size, presentationTimeUs, flags)
                }
            }

            // Drain all available output frames immediately to keep latency minimal
            var outputIndex = decoder.dequeueOutputBuffer(bufferInfo, 0L)
            while (outputIndex >= 0 || outputIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                if (outputIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    val outFmt = decoder.outputFormat
                    val w = extractFormatWidth(outFmt)
                    val h = extractFormatHeight(outFmt)
                    if (w > 0 && h > 0) {
                        onVideoSizeChanged(w, h)
                    }
                } else if (outputIndex >= 0) {
                    decoder.releaseOutputBuffer(outputIndex, true)
                    onFrameRendered()
                }
                outputIndex = decoder.dequeueOutputBuffer(bufferInfo, 0L)
            }
        } catch (_: Throwable) {
            // Decoder encountered resolution/SPS change or corrupted stream -> cleanly restart
            waitingForKeyframe = true
            releaseCodecLocked()
            startCodecLocked()
            onNeedKeyframe()
        }
    }

    private fun extractFormatWidth(format: MediaFormat): Int {
        return if (format.containsKey("crop-right") && format.containsKey("crop-left")) {
            format.getInteger("crop-right") - format.getInteger("crop-left") + 1
        } else if (format.containsKey(MediaFormat.KEY_WIDTH)) {
            format.getInteger(MediaFormat.KEY_WIDTH)
        } else {
            0
        }
    }

    private fun extractFormatHeight(format: MediaFormat): Int {
        return if (format.containsKey("crop-bottom") && format.containsKey("crop-top")) {
            format.getInteger("crop-bottom") - format.getInteger("crop-top") + 1
        } else if (format.containsKey(MediaFormat.KEY_HEIGHT)) {
            format.getInteger(MediaFormat.KEY_HEIGHT)
        } else {
            0
        }
    }

    private fun releaseCodecLocked() {
        try {
            codec?.stop()
        } catch (_: Exception) {
        }
        try {
            codec?.release()
        } catch (_: Exception) {
        }
        codec = null
    }
}

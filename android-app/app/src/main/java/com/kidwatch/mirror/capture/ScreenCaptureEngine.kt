package com.kidwatch.mirror.capture

import android.content.Context
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.projection.MediaProjection
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.util.DisplayMetrics
import android.view.Surface
import android.view.WindowManager
import java.io.ByteArrayOutputStream
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Dual-mode capture engine adopting scrcpy's hardware H.264 MediaCodec pipeline
 * (VirtualDisplay -> MediaCodec InputSurface -> Annex-B H.264) for 24-30 FPS low-bandwidth
 * streaming, with automatic fallback to ImageReader JPEG for legacy browsers/devices.
 */
class ScreenCaptureEngine(
    private val context: Context,
    private val mediaProjection: MediaProjection,
    private val onEncodedPacket: (packet: ByteArray, isKeyframe: Boolean) -> Unit,
    private val onProjectionStopped: () -> Unit
) {
    private val captureThread = HandlerThread("KidWatchCaptureThread").apply { start() }
    private val captureHandler = Handler(captureThread.looper)

    private var virtualDisplay: VirtualDisplay? = null

    // Hardware H.264 encoder resources
    private var mediaCodec: MediaCodec? = null
    private var encoderInputSurface: Surface? = null
    private var spsPpsBytes: ByteArray? = null

    // JPEG fallback resources
    private var imageReader: ImageReader? = null
    private var lastJpegSentAtMs: Long = 0L

    private var isStreamingEnabled: Boolean = false
    private var activeCodecMode: String = "h264" // "h264" | "jpeg"
    private var targetFps: Int = 24
    private var jpegQuality: Int = 60
    private var targetMaxWidth: Int = 540
    private var targetBitrateKbps: Int = 900

    private var currentWidth: Int = 0
    private var currentHeight: Int = 0
    private var currentDensityDpi: Int = DisplayMetrics.DENSITY_HIGH

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            onProjectionStopped()
        }
    }

    fun start() {
        captureHandler.post {
            // Android 14+ REQUIRES registering callback BEFORE createVirtualDisplay
            mediaProjection.registerCallback(projectionCallback, captureHandler)
            ensureVirtualDisplayCreatedLocked()
        }
    }

    fun updateStreamConfig(
        streaming: Boolean,
        codec: String,
        fps: Int,
        quality: Int,
        maxWidth: Int,
        bitrateKbps: Int,
        requestKeyframe: Boolean
    ) {
        captureHandler.post {
            val normalizedCodec = if (codec == "jpeg") "jpeg" else "h264"
            val wasStreaming = isStreamingEnabled
            val pipelineChanged =
                activeCodecMode != normalizedCodec ||
                targetMaxWidth != maxWidth ||
                (normalizedCodec == "h264" && (targetFps != fps || targetBitrateKbps != bitrateKbps))

            isStreamingEnabled = streaming
            activeCodecMode = normalizedCodec
            targetFps = fps.coerceIn(2, 30)
            jpegQuality = quality.coerceIn(20, 85)
            targetMaxWidth = maxWidth.coerceIn(320, 1080)
            targetBitrateKbps = bitrateKbps.coerceIn(250, 4000)

            if (!isStreamingEnabled) {
                // Detach surface & release encoder -> 0% GPU/CPU usage in standby
                enterStandbyLocked()
                return@post
            }

            if (!wasStreaming || pipelineChanged || (mediaCodec == null && imageReader == null)) {
                startActivePipelineLocked()
            } else if (requestKeyframe && mediaCodec != null) {
                requestH264SyncFrameLocked()
            }
        }
    }

    fun onDisplayOrientationOrSizeChanged() {
        captureHandler.post {
            if (isStreamingEnabled) {
                startActivePipelineLocked()
            }
        }
    }

    fun getRawScreenDimensions(): Pair<Int, Int> {
        val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = wm.maximumWindowMetrics.bounds
            Pair(bounds.width(), bounds.height())
        } else {
            val metrics = DisplayMetrics()
            @Suppress("DEPRECATION")
            wm.defaultDisplay.getRealMetrics(metrics)
            Pair(metrics.widthPixels, metrics.heightPixels)
        }
    }

    fun stop() {
        isStreamingEnabled = false
        captureHandler.post {
            releaseEncoderAndReaderLocked()
            try {
                mediaProjection.unregisterCallback(projectionCallback)
            } catch (_: Exception) {
            }
            try {
                virtualDisplay?.release()
            } catch (_: Exception) {
            }
            virtualDisplay = null
            try {
                mediaProjection.stop()
            } catch (_: Exception) {
            }
        }
        captureThread.quitSafely()
    }

    private fun ensureVirtualDisplayCreatedLocked() {
        if (virtualDisplay != null) return
        val (scaledW, scaledH, dpi) = computeScaledDimensions()
        currentWidth = scaledW
        currentHeight = scaledH
        currentDensityDpi = dpi

        // Create VirtualDisplay ONCE per MediaProjection session (Android 14+ requirement)
        // Starts with null surface in zero-cost standby until a parent viewer joins.
        virtualDisplay = mediaProjection.createVirtualDisplay(
            "KidWatchMirrorDisplay",
            scaledW,
            scaledH,
            dpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            null,
            null,
            captureHandler
        )
    }

    private fun enterStandbyLocked() {
        try {
            virtualDisplay?.surface = null
        } catch (_: Exception) {
        }
        releaseEncoderAndReaderLocked()
    }

    private fun startActivePipelineLocked() {
        ensureVirtualDisplayCreatedLocked()
        releaseEncoderAndReaderLocked()

        val (scaledW, scaledH, dpi) = computeScaledDimensions()
        currentWidth = scaledW
        currentHeight = scaledH
        currentDensityDpi = dpi

        if (activeCodecMode == "h264") {
            val startedH264 = startH264EncoderLocked(scaledW, scaledH, dpi)
            if (startedH264) return
            // Automatic fallback to JPEG if device H.264 encoder fails to initialize
            activeCodecMode = "jpeg"
        }
        startJpegReaderLocked(scaledW, scaledH, dpi)
    }

    private fun startH264EncoderLocked(width: Int, height: Int, dpi: Int): Boolean {
        return try {
            val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
                setInteger(
                    MediaFormat.KEY_COLOR_FORMAT,
                    MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface
                )
                setInteger(MediaFormat.KEY_BIT_RATE, targetBitrateKbps * 1000)
                setInteger(MediaFormat.KEY_FRAME_RATE, targetFps)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
                // scrcpy trick: repeat previous frame after 100ms so static screens still emit keyframes
                setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 100_000L)
                setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline)
                setInteger(MediaFormat.KEY_LEVEL, MediaCodecInfo.CodecProfileLevel.AVCLevel31)
            }

            val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            codec.setCallback(object : MediaCodec.Callback() {
                override fun onInputBufferAvailable(mc: MediaCodec, index: Int) {
                    // Unused when using Surface input
                }

                override fun onOutputBufferAvailable(
                    mc: MediaCodec,
                    index: Int,
                    info: MediaCodec.BufferInfo
                ) {
                    if (mc !== mediaCodec) {
                        try {
                            mc.releaseOutputBuffer(index, false)
                        } catch (_: Exception) {
                        }
                        return
                    }

                    try {
                        val outputBuffer = mc.getOutputBuffer(index)
                        if (outputBuffer != null && info.size > 0) {
                            outputBuffer.position(info.offset)
                            outputBuffer.limit(info.offset + info.size)

                            val rawBytes = ByteArray(info.size)
                            outputBuffer.get(rawBytes)

                            val isConfig = (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                            val isKey = (info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0

                            if (isConfig) {
                                spsPpsBytes = rawBytes
                            } else if (isStreamingEnabled) {
                                if (isKey) {
                                    val config = spsPpsBytes ?: ByteArray(0)
                                    val packet = ByteArray(1 + config.size + rawBytes.size)
                                    packet[0] = FRAME_TYPE_H264_KEY
                                    System.arraycopy(config, 0, packet, 1, config.size)
                                    System.arraycopy(rawBytes, 0, packet, 1 + config.size, rawBytes.size)
                                    onEncodedPacket(packet, true)
                                } else {
                                    val packet = ByteArray(1 + rawBytes.size)
                                    packet[0] = FRAME_TYPE_H264_DELTA
                                    System.arraycopy(rawBytes, 0, packet, 1, rawBytes.size)
                                    onEncodedPacket(packet, false)
                                }
                            }
                        }
                    } catch (_: Exception) {
                    } finally {
                        try {
                            mc.releaseOutputBuffer(index, false)
                        } catch (_: Exception) {
                        }
                    }
                }

                override fun onError(mc: MediaCodec, e: MediaCodec.CodecException) {
                    if (mc === mediaCodec && isStreamingEnabled) {
                        activeCodecMode = "jpeg"
                        startActivePipelineLocked()
                    }
                }

                override fun onOutputFormatChanged(mc: MediaCodec, format: MediaFormat) {
                    // SPS/PPS also delivered via BUFFER_FLAG_CODEC_CONFIG
                }
            }, captureHandler)

            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            val surface = codec.createInputSurface()
            codec.start()

            mediaCodec = codec
            encoderInputSurface = surface
            spsPpsBytes = null

            virtualDisplay?.resize(width, height, dpi)
            virtualDisplay?.surface = surface
            true
        } catch (_: Throwable) {
            releaseEncoderAndReaderLocked()
            false
        }
    }

    private fun requestH264SyncFrameLocked() {
        val codec = mediaCodec ?: return
        try {
            val params = Bundle().apply {
                putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
            }
            codec.setParameters(params)
        } catch (_: Exception) {
        }
    }

    private fun startJpegReaderLocked(width: Int, height: Int, dpi: Int) {
        val reader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2)
        reader.setOnImageAvailableListener({ r ->
            handleJpegImageLocked(r)
        }, captureHandler)

        imageReader = reader
        lastJpegSentAtMs = 0L

        virtualDisplay?.resize(width, height, dpi)
        virtualDisplay?.surface = reader.surface
    }

    private fun handleJpegImageLocked(reader: ImageReader) {
        val image = try {
            reader.acquireLatestImage()
        } catch (_: Exception) {
            null
        } ?: return

        try {
            if (!isStreamingEnabled) return
            val now = System.currentTimeMillis()
            val minIntervalMs = 1000L / max(1, targetFps.coerceAtMost(15))
            if (now - lastJpegSentAtMs < minIntervalMs) return

            val jpeg = encodeImageToJpeg(image, jpegQuality) ?: return
            lastJpegSentAtMs = now

            val packet = ByteArray(1 + jpeg.size)
            packet[0] = FRAME_TYPE_JPEG
            System.arraycopy(jpeg, 0, packet, 1, jpeg.size)
            onEncodedPacket(packet, true)
        } finally {
            try {
                image.close()
            } catch (_: Exception) {
            }
        }
    }

    private fun encodeImageToJpeg(image: Image, quality: Int): ByteArray? {
        val plane = image.planes.firstOrNull() ?: return null
        val buffer = plane.buffer ?: return null
        val width = image.width
        val height = image.height
        val pixelStride = plane.pixelStride
        val rowStride = plane.rowStride
        val rowPadding = rowStride - pixelStride * width
        val paddedWidth = width + (rowPadding / pixelStride)
        if (paddedWidth <= 0 || height <= 0) return null

        var paddedBitmap: Bitmap? = null
        var croppedBitmap: Bitmap? = null
        return try {
            buffer.rewind()
            paddedBitmap = Bitmap.createBitmap(paddedWidth, height, Bitmap.Config.ARGB_8888)
            paddedBitmap.copyPixelsFromBuffer(buffer)

            val finalBitmap = if (rowPadding == 0) {
                paddedBitmap
            } else {
                croppedBitmap = Bitmap.createBitmap(paddedBitmap, 0, 0, width, height)
                croppedBitmap
            }

            val out = ByteArrayOutputStream(32 * 1024)
            finalBitmap.compress(Bitmap.CompressFormat.JPEG, quality, out)
            out.toByteArray()
        } catch (_: Throwable) {
            null
        } finally {
            if (croppedBitmap != null && croppedBitmap != paddedBitmap) {
                croppedBitmap.recycle()
            }
            paddedBitmap?.recycle()
        }
    }

    private fun releaseEncoderAndReaderLocked() {
        try {
            mediaCodec?.stop()
        } catch (_: Exception) {
        }
        try {
            mediaCodec?.release()
        } catch (_: Exception) {
        }
        mediaCodec = null
        spsPpsBytes = null

        try {
            encoderInputSurface?.release()
        } catch (_: Exception) {
        }
        encoderInputSurface = null

        try {
            imageReader?.setOnImageAvailableListener(null, null)
            imageReader?.close()
        } catch (_: Exception) {
        }
        imageReader = null
    }

    private fun computeScaledDimensions(): Triple<Int, Int, Int> {
        val (rawW, rawH) = getRawScreenDimensions()
        val dpi = context.resources.displayMetrics.densityDpi
        val isLandscape = rawW > rawH
        val baseReference = if (isLandscape) rawH else rawW
        val scale = (targetMaxWidth.toFloat() / max(1, baseReference).toFloat()).coerceAtMost(1.0f)

        // Align to multiples of 16 for universal MediaCodec H.264 hardware compatibility
        val scaledW = align16((rawW * scale).roundToInt().coerceAtLeast(240))
        val scaledH = align16((rawH * scale).roundToInt().coerceAtLeast(240))
        return Triple(scaledW, scaledH, dpi)
    }

    private fun align16(value: Int): Int {
        val aligned = ((value + 8) / 16) * 16
        return aligned.coerceAtLeast(240)
    }

    companion object {
        const val FRAME_TYPE_JPEG: Byte = 0x00
        const val FRAME_TYPE_H264_KEY: Byte = 0x01
        const val FRAME_TYPE_H264_DELTA: Byte = 0x02
    }
}

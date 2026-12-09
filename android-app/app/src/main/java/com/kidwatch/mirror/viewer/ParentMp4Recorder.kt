package com.kidwatch.mirror.viewer

import android.content.ContentValues
import android.content.Context
import android.media.MediaCodec
import android.media.MediaFormat
import android.media.MediaMuxer
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import java.io.File
import java.io.FileInputStream
import java.nio.ByteBuffer

/**
 * Zero-reencode H.264 MP4 recorder using Android MediaMuxer.
 * Wraps incoming Annex-B H.264 stream directly into Movies/KidWatch MP4 files with ~0% CPU overhead.
 */
class ParentMp4Recorder(private val context: Context) {

    @Volatile
    var isRecording: Boolean = false
        private set

    private val lock = Any()
    private var tempFile: File? = null
    private var muxer: MediaMuxer? = null
    private var videoTrackIndex: Int = -1
    private var muxerStarted: Boolean = false
    private var width: Int = 540
    private var height: Int = 960
    private var startTimeUs: Long = 0L
    private var lastPtsUs: Long = 0L

    fun start(videoWidth: Int, videoHeight: Int): Boolean {
        synchronized(lock) {
            if (isRecording) return true
            width = videoWidth.coerceAtLeast(240)
            height = videoHeight.coerceAtLeast(240)
            val file = File(context.cacheDir, "kidwatch_rec_${System.currentTimeMillis()}.mp4")
            tempFile = file
            muxer = null
            videoTrackIndex = -1
            muxerStarted = false
            startTimeUs = 0L
            lastPtsUs = 0L
            isRecording = true
            return true
        }
    }

    fun writeH264Packet(payload: ByteArray, isKeyframe: Boolean) {
        if (!isRecording || payload.isEmpty()) return
        synchronized(lock) {
            if (!isRecording) return
            val file = tempFile ?: return

            try {
                if (!muxerStarted) {
                    if (!isKeyframe) return
                    val (sps, pps) = extractSpsPps(payload)
                    if (sps == null || pps == null) return

                    val format = MediaFormat.createVideoFormat(
                        MediaFormat.MIMETYPE_VIDEO_AVC,
                        width,
                        height
                    ).apply {
                        setByteBuffer("csd-0", ByteBuffer.wrap(sps))
                        setByteBuffer("csd-1", ByteBuffer.wrap(pps))
                    }

                    val m = MediaMuxer(file.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
                    videoTrackIndex = m.addTrack(format)
                    m.start()
                    muxer = m
                    muxerStarted = true
                    startTimeUs = System.nanoTime() / 1000L
                    lastPtsUs = 0L
                }

                val m = muxer ?: return
                val nowUs = (System.nanoTime() / 1000L) - startTimeUs
                val ptsUs = if (nowUs <= lastPtsUs) lastPtsUs + 33_333L else nowUs
                lastPtsUs = ptsUs

                val info = MediaCodec.BufferInfo().apply {
                    offset = 0
                    size = payload.size
                    presentationTimeUs = ptsUs
                    flags = if (isKeyframe) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
                }
                m.writeSampleData(videoTrackIndex, ByteBuffer.wrap(payload), info)
            } catch (_: Throwable) {
                // Ignore transient muxer errors
            }
        }
    }

    fun stopAndSaveToGallery(): Boolean {
        val finishedFile: File?
        val hadFrames: Boolean
        synchronized(lock) {
            isRecording = false
            hadFrames = muxerStarted
            try {
                if (muxerStarted) muxer?.stop()
            } catch (_: Exception) {
            }
            try {
                muxer?.release()
            } catch (_: Exception) {
            }
            muxer = null
            muxerStarted = false
            videoTrackIndex = -1
            finishedFile = tempFile
            tempFile = null
        }

        if (!hadFrames || finishedFile == null || !finishedFile.exists() || finishedFile.length() == 0L) {
            finishedFile?.delete()
            return false
        }

        val saved = exportMp4ToGallery(finishedFile)
        finishedFile.delete()
        return saved
    }

    private fun exportMp4ToGallery(source: File): Boolean {
        return try {
            val filename = "KidWatch_REC_${System.currentTimeMillis()}.mp4"
            val values = ContentValues().apply {
                put(MediaStore.Video.Media.DISPLAY_NAME, filename)
                put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    put(
                        MediaStore.Video.Media.RELATIVE_PATH,
                        "${Environment.DIRECTORY_MOVIES}/KidWatch"
                    )
                }
            }
            val uri = context.contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
                ?: return false
            context.contentResolver.openOutputStream(uri)?.use { out ->
                FileInputStream(source).use { input ->
                    input.copyTo(out)
                }
            }
            true
        } catch (_: Throwable) {
            false
        }
    }

    private fun extractSpsPps(data: ByteArray): Pair<ByteArray?, ByteArray?> {
        val starts = mutableListOf<Int>()
        var i = 0
        while (i < data.size - 3) {
            if (data[i] == 0.toByte() && data[i + 1] == 0.toByte() &&
                data[i + 2] == 0.toByte() && data[i + 3] == 1.toByte()
            ) {
                starts.add(i)
                i += 4
            } else if (data[i] == 0.toByte() && data[i + 1] == 0.toByte() && data[i + 2] == 1.toByte()) {
                starts.add(i)
                i += 3
            } else {
                i += 1
            }
        }

        var sps: ByteArray? = null
        var pps: ByteArray? = null
        for (idx in starts.indices) {
            val start = starts[idx]
            val end = if (idx + 1 < starts.size) starts[idx + 1] else data.size
            val scLen = if (start + 3 < data.size && data[start + 2] == 0.toByte() && data[start + 3] == 1.toByte()) 4 else 3
            if (start + scLen >= end) continue
            val nalType = data[start + scLen].toInt() and 0x1f
            if (nalType == 7) sps = data.copyOfRange(start, end)
            if (nalType == 8) pps = data.copyOfRange(start, end)
        }
        return Pair(sps, pps)
    }
}

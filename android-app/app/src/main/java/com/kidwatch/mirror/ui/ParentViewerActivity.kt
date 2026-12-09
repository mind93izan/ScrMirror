package com.kidwatch.mirror.ui

import android.graphics.BitmapFactory
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.SurfaceHolder
import android.view.View
import android.view.WindowManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.button.MaterialButton
import com.kidwatch.mirror.R
import com.kidwatch.mirror.capture.AudioPlaybackCaptureEngine
import com.kidwatch.mirror.capture.ScreenCaptureEngine
import com.kidwatch.mirror.data.AppPrefs
import com.kidwatch.mirror.data.SavedChildProfile
import com.kidwatch.mirror.databinding.ActivityParentViewerBinding
import com.kidwatch.mirror.network.ChildDeviceInfo
import com.kidwatch.mirror.network.ParentViewerSocketClient
import com.kidwatch.mirror.network.ViewerStreamConfig
import com.kidwatch.mirror.viewer.ParentAudioPlayer
import com.kidwatch.mirror.viewer.ParentH264Decoder
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class ParentViewerActivity : AppCompatActivity() {

    private lateinit var binding: ActivityParentViewerBinding
    private lateinit var prefs: AppPrefs

    private var socketClient: ParentViewerSocketClient? = null
    private var h264Decoder: ParentH264Decoder? = null
    private var audioPlayer: ParentAudioPlayer? = null

    private val mainHandler = Handler(Looper.getMainLooper())
    private val framesCounter = AtomicInteger(0)
    private val bytesCounter = AtomicLong(0)

    private var currentVideoWidth = 540
    private var currentVideoHeight = 1200
    private var isPaused = false
    private var isAudioEnabled = false
    private var isRestLocked = false
    private var isFullscreenBarsHidden = false
    private var latestDeviceInfo: ChildDeviceInfo? = null
    private var latestCodecLabel = "H.264"
    private var isDeviceOnline = false

    private val metricsRunnable = object : Runnable {
        override fun run() {
            val fps = framesCounter.getAndSet(0)
            val bytes = bytesCounter.getAndSet(0)
            val kbps = bytes / 1024.0
            updateMetricsBanner(fps, kbps)
            mainHandler.postDelayed(this, 1000L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityParentViewerBinding.inflate(layoutInflater)
        setContentView(binding.root)

        prefs = AppPrefs(this)
        binding.etParentServerUrl.setText(prefs.parentServerUrl)
        binding.etParentDeviceId.setText(prefs.parentTargetDeviceId)
        binding.etParentPin.setText(prefs.parentTargetPin)

        audioPlayer = ParentAudioPlayer()
        setupSurfaceAndDecoder()
        setupControls()
        renderFamilyHubList()
    }

    override fun onDestroy() {
        disconnectAndReset(returnToLogin = false)
        audioPlayer?.stop()
        audioPlayer = null
        h264Decoder?.release()
        h264Decoder = null
        super.onDestroy()
    }

    private fun setupSurfaceAndDecoder() {
        h264Decoder = ParentH264Decoder(
            onVideoSizeChanged = { w, h ->
                mainHandler.post {
                    currentVideoWidth = w
                    currentVideoHeight = h
                    fitSurfaceAspectRatio()
                }
            },
            onFrameRendered = {
                framesCounter.incrementAndGet()
                mainHandler.post {
                    if (!isPaused) {
                        binding.tvStageOverlay.visibility = View.GONE
                    }
                }
            },
            onNeedKeyframe = {
                socketClient?.requestKeyframe()
            }
        )

        binding.surfaceViewer.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) {
                h264Decoder?.attachSurface(holder.surface)
                socketClient?.requestKeyframe()
            }

            override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
                fitSurfaceAspectRatio()
            }

            override fun surfaceDestroyed(holder: SurfaceHolder) {
                h264Decoder?.detachSurface()
            }
        })

        binding.videoContainer.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            fitSurfaceAspectRatio()
        }

        // Tap video area to toggle fullscreen (hide/show top & bottom bars)
        binding.videoContainer.setOnClickListener {
            isFullscreenBarsHidden = !isFullscreenBarsHidden
            val vis = if (isFullscreenBarsHidden) View.GONE else View.VISIBLE
            binding.barTopTelemetry.visibility = vis
            binding.barBottomControls.visibility = vis
        }
    }

    private fun setupControls() {
        binding.btnParentConnect.setOnClickListener {
            startViewerSession()
        }

        binding.btnParentDisconnect.setOnClickListener {
            disconnectAndReset(returnToLogin = true)
        }

        binding.btnPresetEco.setOnClickListener {
            socketClient?.updateStreamConfig(
                maxWidth = 360,
                fps = 15,
                quality = 45,
                bitrateKbps = 400,
                paused = false
            )
        }

        binding.btnPresetBalanced.setOnClickListener {
            socketClient?.updateStreamConfig(
                maxWidth = 540,
                fps = 24,
                quality = 60,
                bitrateKbps = 900,
                paused = false
            )
        }

        binding.btnPresetHd.setOnClickListener {
            socketClient?.updateStreamConfig(
                maxWidth = 720,
                fps = 30,
                quality = 75,
                bitrateKbps = 1800,
                paused = false
            )
        }

        binding.btnPauseStream.setOnClickListener {
            socketClient?.updateStreamConfig(paused = !isPaused)
        }

        binding.btnParentAudio.setOnClickListener {
            val nextAudio = !isAudioEnabled
            socketClient?.updateStreamConfig(audioEnabled = nextAudio)
        }

        binding.btnParentNotify.setOnClickListener {
            showSendNoticeDialog()
        }

        binding.btnParentRestLock.setOnClickListener {
            val nextLock = !isRestLocked
            socketClient?.sendRestLock(
                enabled = nextLock,
                message = "Waktunya istirahat / belajar dulu ya!"
            )
            Toast.makeText(
                this,
                if (nextLock) "Mengaktifkan Mode Istirahat di HP anak..." else "Membuka Mode Istirahat...",
                Toast.LENGTH_SHORT
            ).show()
        }

        binding.btnParentScreenTime.setOnClickListener {
            showScreenTimeDialog()
        }
    }

    private fun renderFamilyHubList() {
        val saved = prefs.getSavedChildren()
        binding.containerSavedChildren.removeAllViews()
        if (saved.isEmpty()) {
            binding.layoutFamilyHub.visibility = View.GONE
            return
        }

        binding.layoutFamilyHub.visibility = View.VISIBLE
        val marginBottom = (8 * resources.displayMetrics.density).toInt()
        for (profile in saved) {
            val btn = MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
                text = "${profile.label}  (#${profile.deviceId})"
                isAllCaps = false
                setTextColor(getColor(R.color.text_primary))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    bottomMargin = marginBottom
                }
                setOnClickListener {
                    binding.etParentServerUrl.setText(profile.serverUrl)
                    binding.etParentDeviceId.setText(profile.deviceId)
                    binding.etParentPin.setText(profile.pin)
                    startViewerSession()
                }
                setOnLongClickListener {
                    AlertDialog.Builder(this@ParentViewerActivity)
                        .setTitle("Hapus dari Family Hub?")
                        .setMessage("Hapus ${profile.label} (#${profile.deviceId}) dari daftar cepat?")
                        .setPositiveButton("Hapus") { _, _ ->
                            prefs.removeChildProfile(profile.deviceId)
                            renderFamilyHubList()
                        }
                        .setNegativeButton("Batal", null)
                        .show()
                    true
                }
            }
            binding.containerSavedChildren.addView(btn)
        }
    }

    private fun showSendNoticeDialog() {
        val input = EditText(this).apply {
            hint = "Contoh: Makan dulu yuk!"
            setSingleLine(true)
        }
        val container = FrameLayout(this).apply {
            val pad = (20 * resources.displayMetrics.density).toInt()
            setPadding(pad, pad / 2, pad, 0)
            addView(input)
        }
        AlertDialog.Builder(this)
            .setTitle("Kirim Pesan ke HP Anak")
            .setMessage("Pesan akan muncul di layar HP anak disertai suara notifikasi.")
            .setView(container)
            .setPositiveButton("Kirim") { _, _ ->
                val text = input.text.toString().trim().ifEmpty { "Orang tua memanggilmu!" }
                socketClient?.sendParentNotice(text)
                Toast.makeText(this, "Pesan dikirim ke HP anak.", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Batal", null)
            .show()
    }

    private fun showScreenTimeDialog() {
        val info = latestDeviceInfo
        val sb = StringBuilder()
        sb.append("Sedang dibuka: ")
        sb.append(if (info?.currentApp.isNullOrBlank()) "-" else info?.currentApp)
        sb.append("\n\nScreen Time Hari Ini:\n")
        val apps = info?.topApps.orEmpty()
        if (apps.isEmpty()) {
            sb.append("Belum ada data (pastikan Izin Screen Time diaktifkan di HP anak).")
        } else {
            for (app in apps) {
                sb.append("• ${app.name}: ${app.minutes} menit\n")
            }
        }
        AlertDialog.Builder(this)
            .setTitle("Aktivitas & Screen Time")
            .setMessage(sb.toString().trim())
            .setPositiveButton("Tutup", null)
            .show()
    }

    private fun startViewerSession() {
        val rawUrl = binding.etParentServerUrl.text.toString().trim()
        val deviceId = binding.etParentDeviceId.text.toString().trim().uppercase()
        val pin = binding.etParentPin.text.toString().trim()

        if (rawUrl.isEmpty()) {
            showLoginError("Masukkan Alamat Server Relay terlebih dahulu.")
            return
        }
        if (deviceId.length < 4) {
            showLoginError("Masukkan Kode Perangkat Anak minimal 4 karakter.")
            return
        }
        if (pin.length < 4) {
            showLoginError("Masukkan PIN minimal 4 karakter.")
            return
        }

        prefs.parentServerUrl = rawUrl
        prefs.parentTargetDeviceId = deviceId
        prefs.parentTargetPin = pin

        val wsUrl = AppPrefs.toWebSocketUrl(rawUrl)
        showLoginError(null)
        binding.btnParentConnect.isEnabled = false
        binding.btnParentConnect.text = "Menghubungkan..."

        socketClient?.stop()
        h264Decoder?.resetForReconnect()

        val client = ParentViewerSocketClient(
            wsUrl = wsUrl,
            deviceId = deviceId,
            pin = pin,
            onJoined = { online, info, cfg ->
                binding.btnParentConnect.isEnabled = true
                binding.btnParentConnect.text = "Mulai Pantau Layar"
                binding.layoutParentLogin.visibility = View.GONE
                binding.layoutParentStage.visibility = View.VISIBLE
                window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

                isDeviceOnline = online
                latestDeviceInfo = info
                latestCodecLabel = if (cfg.codec == "h264") "H.264" else "JPEG"
                prefs.saveChildProfile(
                    SavedChildProfile(
                        deviceId = deviceId,
                        label = info.deviceName.ifBlank { "HP Anak" },
                        serverUrl = rawUrl,
                        pin = pin
                    )
                )
                applyDeviceInfo(info)
                applyStreamConfig(cfg)

                if (online && !isPaused) {
                    binding.tvStageOverlay.visibility = View.VISIBLE
                    binding.tvStageOverlay.text = "Memulai stream layar HP anak..."
                } else if (!online) {
                    binding.tvStageOverlay.visibility = View.VISIBLE
                    binding.tvStageOverlay.text = "HP anak sedang offline. Menunggu koneksi ulang..."
                }

                mainHandler.removeCallbacks(metricsRunnable)
                mainHandler.postDelayed(metricsRunnable, 1000L)
            },
            onDeviceStatus = { online, info ->
                isDeviceOnline = online
                latestDeviceInfo = info
                applyDeviceInfo(info)
                if (!online) {
                    h264Decoder?.resetForReconnect()
                    binding.tvStageOverlay.visibility = View.VISIBLE
                    binding.tvStageOverlay.text = "Sinyal HP anak terputus sementara. Menunggu..."
                } else if (!isPaused) {
                    binding.tvStageOverlay.text = "Menerima gambar layar..."
                }
            },
            onConfigUpdated = { cfg ->
                latestCodecLabel = if (cfg.codec == "h264") "H.264" else "JPEG"
                applyStreamConfig(cfg)
            },
            onChildAck = { message, restLocked ->
                isRestLocked = restLocked
                binding.btnParentRestLock.text = if (isRestLocked) "Buka Kunci" else "Istirahat"
                Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
            },
            onBinaryFrame = { frameType, payload, totalBytes ->
                bytesCounter.addAndGet(totalBytes.toLong())
                when (frameType) {
                    ScreenCaptureEngine.FRAME_TYPE_H264_KEY -> {
                        mainHandler.post {
                            if (binding.ivJpegFallback.visibility == View.VISIBLE) {
                                binding.ivJpegFallback.visibility = View.GONE
                                binding.surfaceViewer.visibility = View.VISIBLE
                            }
                        }
                        h264Decoder?.submitPacket(payload, isKeyframe = true)
                    }

                    ScreenCaptureEngine.FRAME_TYPE_H264_DELTA -> {
                        h264Decoder?.submitPacket(payload, isKeyframe = false)
                    }

                    ScreenCaptureEngine.FRAME_TYPE_JPEG -> {
                        val bmp = BitmapFactory.decodeByteArray(payload, 0, payload.size)
                        if (bmp != null) {
                            framesCounter.incrementAndGet()
                            mainHandler.post {
                                binding.surfaceViewer.visibility = View.GONE
                                binding.ivJpegFallback.visibility = View.VISIBLE
                                binding.ivJpegFallback.setImageBitmap(bmp)
                                if (!isPaused) {
                                    binding.tvStageOverlay.visibility = View.GONE
                                }
                            }
                        }
                    }

                    AudioPlaybackCaptureEngine.FRAME_TYPE_AUDIO_PCM -> {
                        audioPlayer?.enqueuePcm(payload)
                    }
                }
            },
            onJoinError = { message ->
                disconnectAndReset(returnToLogin = true)
                showLoginError(message)
            },
            onDisconnected = { _, message ->
                h264Decoder?.resetForReconnect()
                binding.tvStageOverlay.visibility = View.VISIBLE
                binding.tvStageOverlay.text = message
            }
        )

        socketClient = client
        client.start()
    }

    private fun applyDeviceInfo(info: ChildDeviceInfo) {
        val activeAppSuffix = if (info.currentApp.isNotBlank()) " • ${info.currentApp}" else ""
        binding.tvChildTitle.text = "${info.deviceName}$activeAppSuffix"
        binding.tvScreenOffBadge.visibility = if (info.screenOn) View.GONE else View.VISIBLE
        isRestLocked = info.restLocked
        binding.btnParentRestLock.text = if (isRestLocked) "Buka Kunci" else "Istirahat"
        if (info.width > 0 && info.height > 0 && currentVideoWidth == 540 && currentVideoHeight == 1200) {
            currentVideoWidth = info.width
            currentVideoHeight = info.height
            fitSurfaceAspectRatio()
        }
    }

    private fun applyStreamConfig(cfg: ViewerStreamConfig) {
        isPaused = cfg.paused
        isAudioEnabled = cfg.audioEnabled
        audioPlayer?.setEnabled(!isPaused && isAudioEnabled)
        binding.btnPauseStream.text = if (isPaused) "Lanjut" else "Jeda"
        binding.btnParentAudio.text = if (isAudioEnabled) "Suara: On" else "Suara: Off"
        if (isPaused) {
            binding.tvStageOverlay.visibility = View.VISIBLE
            binding.tvStageOverlay.text = "Stream dijeda (kuota HP anak hemat 100%)."
        }
    }

    private fun updateMetricsBanner(fps: Int, kbps: Double) {
        val info = latestDeviceInfo
        val statusText = if (isDeviceOnline) "LIVE $latestCodecLabel" else "OFFLINE"
        val battText = if (info != null) {
            val bolt = if (info.charging) " ⚡" else ""
            "Baterai ${info.battery}%$bolt"
        } else {
            "Baterai --%"
        }
        val kbpsFormatted = String.format("%.1f", kbps)
        binding.tvChildMetrics.text = "$statusText • $battText • $fps FPS • $kbpsFormatted KB/s"
    }

    private fun fitSurfaceAspectRatio() {
        val containerW = binding.videoContainer.width
        val containerH = binding.videoContainer.height
        if (containerW <= 0 || containerH <= 0 || currentVideoWidth <= 0 || currentVideoHeight <= 0) {
            return
        }

        val videoRatio = currentVideoWidth.toFloat() / currentVideoHeight.toFloat()
        val containerRatio = containerW.toFloat() / containerH.toFloat()

        val targetW: Int
        val targetH: Int
        if (videoRatio > containerRatio) {
            targetW = containerW
            targetH = (containerW / videoRatio).toInt()
        } else {
            targetH = containerH
            targetW = (containerH * videoRatio).toInt()
        }

        val lp = binding.surfaceViewer.layoutParams as FrameLayout.LayoutParams
        if (lp.width != targetW || lp.height != targetH) {
            lp.width = targetW
            lp.height = targetH
            lp.gravity = Gravity.CENTER
            binding.surfaceViewer.layoutParams = lp
        }
    }

    private fun disconnectAndReset(returnToLogin: Boolean) {
        mainHandler.removeCallbacks(metricsRunnable)
        audioPlayer?.stop()
        socketClient?.stop()
        socketClient = null
        h264Decoder?.resetForReconnect()
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        binding.btnParentConnect.isEnabled = true
        binding.btnParentConnect.text = "Mulai Pantau Layar"

        if (returnToLogin) {
            isFullscreenBarsHidden = false
            binding.barTopTelemetry.visibility = View.VISIBLE
            binding.barBottomControls.visibility = View.VISIBLE
            binding.layoutParentStage.visibility = View.GONE
            binding.layoutParentLogin.visibility = View.VISIBLE
            renderFamilyHubList()
        }
    }

    private fun showLoginError(message: String?) {
        if (message.isNullOrBlank()) {
            binding.tvParentLoginError.visibility = View.GONE
            binding.tvParentLoginError.text = ""
        } else {
            binding.tvParentLoginError.text = message
            binding.tvParentLoginError.visibility = View.VISIBLE
        }
    }
}

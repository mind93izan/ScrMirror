package com.kidwatch.mirror.ui

import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.view.GestureDetector
import android.view.Gravity
import android.view.MotionEvent
import android.view.PixelCopy
import android.view.ScaleGestureDetector
import android.view.SurfaceHolder
import android.view.View
import android.view.WindowManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.graphics.drawable.toBitmap
import com.google.android.material.button.MaterialButton
import com.kidwatch.mirror.R
import com.kidwatch.mirror.capture.AudioPlaybackCaptureEngine
import com.kidwatch.mirror.capture.ScreenCaptureEngine
import com.kidwatch.mirror.data.AppPrefs
import com.kidwatch.mirror.data.SavedChildProfile
import com.kidwatch.mirror.databinding.ActivityParentViewerBinding
import com.kidwatch.mirror.network.ChildDeviceInfo
import com.kidwatch.mirror.network.NetworkClientFactory
import com.kidwatch.mirror.network.ParentViewerSocketClient
import com.kidwatch.mirror.network.ViewerStreamConfig
import com.kidwatch.mirror.viewer.ParentAudioPlayer
import com.kidwatch.mirror.viewer.ParentH264Decoder
import com.kidwatch.mirror.viewer.ParentMp4Recorder
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Request
import okhttp3.Response
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class ParentViewerActivity : AppCompatActivity() {

    private lateinit var binding: ActivityParentViewerBinding
    private lateinit var prefs: AppPrefs

    private var socketClient: ParentViewerSocketClient? = null
    private var h264Decoder: ParentH264Decoder? = null
    private var audioPlayer: ParentAudioPlayer? = null
    private var mp4Recorder: ParentMp4Recorder? = null
    private val statusHttpClient by lazy { NetworkClientFactory.createWebSocketClient(30) }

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
    private var isE2eeActive = false
    private var isDeviceOnline = false
    private var hasShownLowBatteryWarning = false

    // Pinch-to-zoom & pan state
    private var zoomScale = 1.0f
    private var panX = 0f
    private var panY = 0f
    private var lastTouchX = 0f
    private var lastTouchY = 0f
    private var isDraggingPan = false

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
        mp4Recorder = ParentMp4Recorder(applicationContext)
        setupSurfaceAndDecoder()
        setupControls()
        renderFamilyHubList()
    }

    override fun onDestroy() {
        if (mp4Recorder?.isRecording == true) {
            mp4Recorder?.stopAndSaveToGallery()
        }
        disconnectAndReset(returnToLogin = false)
        audioPlayer?.stop()
        audioPlayer = null
        mp4Recorder = null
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

        setupVideoGestures()
    }

    private fun setupVideoGestures() {
        val scaleDetector = ScaleGestureDetector(
            this,
            object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
                override fun onScale(detector: ScaleGestureDetector): Boolean {
                    zoomScale = (zoomScale * detector.scaleFactor).coerceIn(1.0f, 3.5f)
                    if (zoomScale <= 1.01f) {
                        zoomScale = 1.0f
                        panX = 0f
                        panY = 0f
                    }
                    applyVideoTransform()
                    return true
                }
            }
        )

        val gestureDetector = GestureDetector(
            this,
            object : GestureDetector.SimpleOnGestureListener() {
                override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                    isFullscreenBarsHidden = !isFullscreenBarsHidden
                    val vis = if (isFullscreenBarsHidden) View.GONE else View.VISIBLE
                    binding.barTopTelemetry.visibility = vis
                    binding.barBottomControls.visibility = vis
                    return true
                }

                override fun onDoubleTap(e: MotionEvent): Boolean {
                    if (zoomScale > 1.05f) {
                        zoomScale = 1.0f
                        panX = 0f
                        panY = 0f
                    } else {
                        zoomScale = 2.2f
                    }
                    applyVideoTransform()
                    return true
                }

                override fun onLongPress(e: MotionEvent) {
                    // Long-press on video sends Remote Guidance Pointer to target phone
                    val target = if (binding.ivJpegFallback.visibility == View.VISIBLE) {
                        binding.ivJpegFallback
                    } else {
                        binding.surfaceViewer
                    }
                    if (target.width <= 0 || target.height <= 0) return
                    val relX = ((e.x - target.left) / target.width).coerceIn(0f, 1f)
                    val relY = ((e.y - target.top) / target.height).coerceIn(0f, 1f)
                    socketClient?.sendPointer(relX, relY)
                    Toast.makeText(
                        this@ParentViewerActivity,
                        "Pointer bantuan ditampilkan di layar target!",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
        )

        binding.videoContainer.setOnTouchListener { _, event ->
            scaleDetector.onTouchEvent(event)
            gestureDetector.onTouchEvent(event)

            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    lastTouchX = event.x
                    lastTouchY = event.y
                    isDraggingPan = true
                }

                MotionEvent.ACTION_MOVE -> {
                    if (isDraggingPan && !scaleDetector.isInProgress && zoomScale > 1.0f) {
                        panX += (event.x - lastTouchX)
                        panY += (event.y - lastTouchY)
                        applyVideoTransform()
                    }
                    lastTouchX = event.x
                    lastTouchY = event.y
                }

                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    isDraggingPan = false
                }
            }
            true
        }
    }

    private fun applyVideoTransform() {
        val target = if (binding.ivJpegFallback.visibility == View.VISIBLE) {
            binding.ivJpegFallback
        } else {
            binding.surfaceViewer
        }
        val maxPanX = (target.width * (zoomScale - 1f)) / 2f
        val maxPanY = (target.height * (zoomScale - 1f)) / 2f
        panX = panX.coerceIn(-maxPanX, maxPanX)
        panY = panY.coerceIn(-maxPanY, maxPanY)

        binding.surfaceViewer.scaleX = zoomScale
        binding.surfaceViewer.scaleY = zoomScale
        binding.surfaceViewer.translationX = panX
        binding.surfaceViewer.translationY = panY

        binding.ivJpegFallback.scaleX = zoomScale
        binding.ivJpegFallback.scaleY = zoomScale
        binding.ivJpegFallback.translationX = panX
        binding.ivJpegFallback.translationY = panY
    }

    private fun setupControls() {
        binding.btnParentConnect.setOnClickListener {
            startViewerSession()
        }

        binding.btnPastePairingLink.setOnClickListener {
            pastePairingLinkFromClipboard()
        }

        binding.btnParentScreenshot.setOnClickListener {
            captureScreenshotToGallery()
        }

        binding.btnParentRecord.setOnClickListener {
            toggleMp4Recording()
        }

        binding.btnParentDisconnect.setOnClickListener {
            disconnectAndReset(returnToLogin = true)
        }

        // Tap title bar to quick-switch between saved devices (multi-device)
        binding.tvChildTitle.setOnClickListener {
            showQuickDeviceSwitcher()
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
            if (isRestLocked) {
                socketClient?.sendRestLock(
                    enabled = false,
                    message = "Mode Istirahat dibuka.",
                    durationMin = 0
                )
                Toast.makeText(this, "Membuka Mode Istirahat...", Toast.LENGTH_SHORT).show()
            } else {
                showRestTimerDialog()
            }
        }

        binding.btnParentScreenTime.setOnClickListener {
            showScreenTimeDialog()
        }
    }

    private fun pastePairingLinkFromClipboard() {
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val text = clipboard.primaryClip?.getItemAt(0)?.coerceToText(this)?.toString()
        val parsed = AppPrefs.parsePairingLink(text)
        if (parsed == null) {
            Toast.makeText(
                this,
                "Tidak ditemukan link pairing kidwatch:// di clipboard.",
                Toast.LENGTH_SHORT
            ).show()
            return
        }
        binding.etParentServerUrl.setText(parsed.serverUrl)
        binding.etParentDeviceId.setText(parsed.deviceId)
        binding.etParentPin.setText(parsed.pin)
        Toast.makeText(this, "Link Pairing berhasil ditempel! Menghubungkan...", Toast.LENGTH_SHORT).show()
        startViewerSession()
    }

    private fun showRestTimerDialog() {
        val options = arrayOf(
            "Aktifkan Mode Fokus Sekarang",
            "Timer 15 Menit lalu Kunci",
            "Timer 30 Menit lalu Kunci",
            "Timer 60 Menit lalu Kunci"
        )
        val durations = intArrayOf(0, 15, 30, 60)

        AlertDialog.Builder(this)
            .setTitle("Mode Fokus")
            .setItems(options) { _, which ->
                val mins = durations[which]
                socketClient?.sendRestLock(
                    enabled = true,
                    message = "Mode fokus sedang aktif.",
                    durationMin = mins
                )
                val toastMsg = if (mins == 0) {
                    "Mengaktifkan Mode Fokus sekarang..."
                } else {
                    "Timer fokus $mins menit dikirim ke perangkat."
                }
                Toast.makeText(this, toastMsg, Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Batal", null)
            .show()
    }

    private fun captureScreenshotToGallery() {
        if (binding.ivJpegFallback.visibility == View.VISIBLE) {
            val drawable = binding.ivJpegFallback.drawable
            if (drawable == null) {
                Toast.makeText(this, "Belum ada gambar untuk disimpan.", Toast.LENGTH_SHORT).show()
                return
            }
            saveBitmapToGallery(drawable.toBitmap())
            return
        }

        val w = binding.surfaceViewer.width
        val h = binding.surfaceViewer.height
        if (w <= 0 || h <= 0) {
            Toast.makeText(this, "Layar video belum siap.", Toast.LENGTH_SHORT).show()
            return
        }

        val bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        try {
            PixelCopy.request(
                binding.surfaceViewer,
                bitmap,
                { copyResult ->
                    if (copyResult == PixelCopy.SUCCESS) {
                        saveBitmapToGallery(bitmap)
                    } else {
                        bitmap.recycle()
                        Toast.makeText(this, "Gagal mengambil screenshot.", Toast.LENGTH_SHORT).show()
                    }
                },
                mainHandler
            )
        } catch (_: Throwable) {
            bitmap.recycle()
            Toast.makeText(this, "Gagal mengambil screenshot.", Toast.LENGTH_SHORT).show()
        }
    }

    private fun saveBitmapToGallery(bitmap: Bitmap) {
        try {
            val filename = "KidWatch_${System.currentTimeMillis()}.png"
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, filename)
                put(MediaStore.Images.Media.MIME_TYPE, "image/png")
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    put(
                        MediaStore.Images.Media.RELATIVE_PATH,
                        "${Environment.DIRECTORY_PICTURES}/KidWatch"
                    )
                }
            }
            val uri = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
            if (uri != null) {
                contentResolver.openOutputStream(uri)?.use { out ->
                    bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
                }
                Toast.makeText(this, "Screenshot disimpan ke Galeri (Pictures/KidWatch).", Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(this, "Gagal menyimpan ke Galeri.", Toast.LENGTH_SHORT).show()
            }
        } catch (_: Throwable) {
            Toast.makeText(this, "Gagal menyimpan screenshot.", Toast.LENGTH_SHORT).show()
        } finally {
            bitmap.recycle()
        }
    }

    private fun showQuickDeviceSwitcher() {
        val saved = prefs.getSavedChildren()
        if (saved.size < 2) return
        val labels = saved.map { "${it.label} (#${it.deviceId})" }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Pindah Perangkat")
            .setItems(labels) { _, which ->
                val target = saved[which]
                disconnectAndReset(returnToLogin = false)
                binding.etParentServerUrl.setText(target.serverUrl)
                binding.etParentDeviceId.setText(target.deviceId)
                binding.etParentPin.setText(target.pin)
                startViewerSession()
            }
            .setNegativeButton("Batal", null)
            .show()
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
        val buttonMap = HashMap<String, Pair<SavedChildProfile, MaterialButton>>()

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
                        .setTitle("Hapus Perangkat Tersimpan?")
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
            buttonMap[profile.deviceId.uppercase()] = Pair(profile, btn)
        }

        refreshSavedDevicesStatus(saved, buttonMap)
    }

    private fun refreshSavedDevicesStatus(
        saved: List<SavedChildProfile>,
        buttonMap: Map<String, Pair<SavedChildProfile, MaterialButton>>
    ) {
        val byServer = saved.groupBy { toHttpBaseUrl(it.serverUrl) }
        for ((baseUrl, profiles) in byServer) {
            if (baseUrl.isBlank()) continue
            val idsParam = profiles.joinToString(",") { it.deviceId.uppercase() }
            val req = try {
                Request.Builder().url("$baseUrl/status?ids=$idsParam").build()
            } catch (_: Exception) {
                continue
            }
            statusHttpClient.newCall(req).enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    // Leave default labels
                }

                override fun onResponse(call: Call, response: Response) {
                    response.use { resp ->
                        if (!resp.isSuccessful) return
                        val body = resp.body?.string() ?: return
                        try {
                            val statuses = JSONObject(body).optJSONObject("statuses") ?: return
                            mainHandler.post {
                                for (p in profiles) {
                                    val entry = buttonMap[p.deviceId.uppercase()] ?: continue
                                    val st = statuses.optJSONObject(p.deviceId.uppercase()) ?: continue
                                    val online = st.optBoolean("online", false)
                                    val batt = st.optInt("battery", -1)
                                    val dot = if (online) "● Online" else "○ Offline"
                                    val battPart = if (online && batt >= 0) " • $batt%" else ""
                                    entry.second.text = "${p.label} (#${p.deviceId})  $dot$battPart"
                                }
                            }
                        } catch (_: Exception) {
                        }
                    }
                }
            })
        }
    }

    private fun toHttpBaseUrl(rawUrl: String): String {
        val cleaned = rawUrl.trim().trimEnd('/')
        if (cleaned.isEmpty()) return ""
        return when {
            cleaned.startsWith("https://", ignoreCase = true) ||
                cleaned.startsWith("http://", ignoreCase = true) -> cleaned.removeSuffix("/ws")
            cleaned.startsWith("wss://", ignoreCase = true) ->
                ("https://" + cleaned.substringAfter("://")).removeSuffix("/ws")
            cleaned.startsWith("ws://", ignoreCase = true) ->
                ("http://" + cleaned.substringAfter("://")).removeSuffix("/ws")
            else -> "https://$cleaned".removeSuffix("/ws")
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
            .setTitle("Kirim Pesan Layar")
            .setMessage("Pesan akan muncul di layar perangkat target disertai notifikasi.")
            .setView(container)
            .setPositiveButton("Kirim") { _, _ ->
                val text = input.text.toString().trim().ifEmpty { "Halo, cek pesan ini!" }
                socketClient?.sendParentNotice(text)
                Toast.makeText(this, "Pesan dikirim ke perangkat.", Toast.LENGTH_SHORT).show()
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
            showLoginError("Masukkan Kode Perangkat minimal 4 karakter.")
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
                binding.btnParentConnect.text = "Mulai Tampilkan Layar"
                binding.layoutParentLogin.visibility = View.GONE
                binding.layoutParentStage.visibility = View.VISIBLE
                window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

                isDeviceOnline = online
                latestDeviceInfo = info
                latestCodecLabel = if (cfg.codec == "h264") "H.264" else "JPEG"
                isE2eeActive = cfg.e2ee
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
                    binding.tvStageOverlay.text = "Memulai stream layar..."
                } else if (!online) {
                    binding.tvStageOverlay.visibility = View.VISIBLE
                    binding.tvStageOverlay.text = "Perangkat sedang offline. Menunggu koneksi ulang..."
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
                isE2eeActive = cfg.e2ee
                applyStreamConfig(cfg)
            },
            onChildAck = { message, restLocked ->
                isRestLocked = restLocked
                binding.btnParentRestLock.text = if (isRestLocked) "Buka Kunci" else "Fokus"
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
                        mp4Recorder?.writeH264Packet(payload, isKeyframe = true)
                        h264Decoder?.submitPacket(payload, isKeyframe = true)
                    }

                    ScreenCaptureEngine.FRAME_TYPE_H264_DELTA -> {
                        mp4Recorder?.writeH264Packet(payload, isKeyframe = false)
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
        binding.btnParentRestLock.text = if (isRestLocked) "Buka Kunci" else "Fokus"

        // Low battery alert (<15% and not charging) shown once per drop
        if (info.battery in 1..15 && !info.charging) {
            if (!hasShownLowBatteryWarning) {
                hasShownLowBatteryWarning = true
                Toast.makeText(
                    this,
                    "Peringatan: Baterai ${info.deviceName} tinggal ${info.battery}%!",
                    Toast.LENGTH_LONG
                ).show()
            }
        } else if (info.battery > 20 || info.charging) {
            hasShownLowBatteryWarning = false
        }

        if (info.width > 0 && info.height > 0 && currentVideoWidth == 540 && currentVideoHeight == 1200) {
            currentVideoWidth = info.width
            currentVideoHeight = info.height
            fitSurfaceAspectRatio()
        }
    }

    private fun applyStreamConfig(cfg: ViewerStreamConfig) {
        isPaused = cfg.paused
        isAudioEnabled = cfg.audioEnabled
        // Allow screen playback audio even when video is paused (Audio-Only low-data mode)
        audioPlayer?.setEnabled(isAudioEnabled)
        binding.btnPauseStream.text = if (isPaused) "Lanjut" else "Jeda"
        binding.btnParentAudio.text = if (isAudioEnabled) "Suara: On" else "Suara: Off"
        if (isPaused) {
            binding.tvStageOverlay.visibility = View.VISIBLE
            binding.tvStageOverlay.text = if (isAudioEnabled) {
                "Video dijeda (Mode Suara Saja aktif — hemat kuota)."
            } else {
                "Stream dijeda (hemat kuota 100%)."
            }
        }
    }

    private fun toggleMp4Recording() {
        val recorder = mp4Recorder ?: return
        if (recorder.isRecording) {
            val saved = recorder.stopAndSaveToGallery()
            binding.btnParentRecord.text = "REC"
            Toast.makeText(
                this,
                if (saved) "Rekaman MP4 disimpan ke Galeri (Movies/KidWatch)." else "Rekaman kosong / gagal disimpan.",
                Toast.LENGTH_LONG
            ).show()
        } else {
            recorder.start(currentVideoWidth, currentVideoHeight)
            socketClient?.requestKeyframe()
            binding.btnParentRecord.text = "Stop"
            Toast.makeText(this, "Merekam video MP4...", Toast.LENGTH_SHORT).show()
        }
    }

    private fun updateMetricsBanner(fps: Int, kbps: Double) {
        val info = latestDeviceInfo
        val e2eeTag = if (isE2eeActive) " E2EE" else ""
        val statusText = if (isDeviceOnline) "LIVE $latestCodecLabel$e2eeTag" else "OFFLINE"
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
        if (mp4Recorder?.isRecording == true) {
            mp4Recorder?.stopAndSaveToGallery()
            binding.btnParentRecord.text = "REC"
        }
        zoomScale = 1.0f
        panX = 0f
        panY = 0f
        applyVideoTransform()
        audioPlayer?.stop()
        socketClient?.stop()
        socketClient = null
        h264Decoder?.resetForReconnect()
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        binding.btnParentConnect.isEnabled = true
        binding.btnParentConnect.text = "Mulai Tampilkan Layar"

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

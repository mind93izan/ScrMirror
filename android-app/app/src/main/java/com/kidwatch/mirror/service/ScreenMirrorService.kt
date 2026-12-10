package com.kidwatch.mirror.service

import android.Manifest
import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.media.projection.MediaProjectionManager
import android.os.BatteryManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.kidwatch.mirror.R
import com.kidwatch.mirror.capture.AudioPlaybackCaptureEngine
import com.kidwatch.mirror.capture.ScreenCaptureEngine
import com.kidwatch.mirror.crypto.E2eeCrypto
import com.kidwatch.mirror.data.AppPrefs
import com.kidwatch.mirror.data.UsageStatsHelper
import com.kidwatch.mirror.network.DeviceTelemetrySnapshot
import com.kidwatch.mirror.network.ParentCommandMessage
import com.kidwatch.mirror.network.RelaySocketClient
import com.kidwatch.mirror.ui.MainActivity
import com.kidwatch.mirror.ui.RemotePointerOverlay
import com.kidwatch.mirror.ui.RestLockActivity

class ScreenMirrorService : Service() {

    private var captureEngine: ScreenCaptureEngine? = null
    private var audioEngine: AudioPlaybackCaptureEngine? = null
    private var socketClient: RelaySocketClient? = null
    private var e2eeCrypto: E2eeCrypto? = null
    private var pointerOverlay: RemotePointerOverlay? = null
    private var isReceiverRegistered = false

    @Volatile
    private var isE2eeActive = false

    @Volatile
    private var isRestLocked = false

    @Volatile
    private var isScreenInteractive = true

    @Volatile
    private var lastStreamControl: com.kidwatch.mirror.network.StreamControlConfig? = null

    private val mainHandler = Handler(Looper.getMainLooper())
    private val telemetryRunnable = object : Runnable {
        override fun run() {
            // Skip periodic UsageStats polling while screen is OFF to save battery
            if (isScreenInteractive) {
                socketClient?.sendTelemetryUpdate()
            }
            val nextIntervalMs = if (lastStreamControl?.streaming == true) 30_000L else 60_000L
            mainHandler.postDelayed(this, nextIntervalMs)
        }
    }

    private val restTimerRunnable = Runnable {
        handleParentCommand(
            ParentCommandMessage(
                command = "lock_rest",
                message = "Waktu pemakaian habis. Waktunya istirahat dulu ya!",
                enabled = true,
                durationMin = 0
            )
        )
    }

    private val systemEventsReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_SCREEN_OFF -> {
                    isScreenInteractive = false
                    // Immediately sleep hardware encoder & audio when screen turns off -> 0% drain
                    audioEngine?.setEnabled(false)
                    captureEngine?.updateStreamConfig(
                        streaming = false,
                        codec = lastStreamControl?.codec ?: "h264",
                        fps = lastStreamControl?.fps ?: 24,
                        quality = lastStreamControl?.quality ?: 60,
                        maxWidth = lastStreamControl?.maxWidth ?: 540,
                        bitrateKbps = lastStreamControl?.bitrateKbps ?: 900,
                        requestKeyframe = false
                    )
                    socketClient?.sendTelemetryUpdate()
                }

                Intent.ACTION_SCREEN_ON -> {
                    isScreenInteractive = true
                    socketClient?.sendTelemetryUpdate()
                    lastStreamControl?.let { cfg ->
                        if (cfg.streaming) {
                            captureEngine?.updateStreamConfig(
                                streaming = true,
                                codec = cfg.codec,
                                fps = cfg.fps,
                                quality = cfg.quality,
                                maxWidth = cfg.maxWidth,
                                bitrateKbps = cfg.bitrateKbps,
                                requestKeyframe = true
                            )
                            audioEngine?.setEnabled(cfg.audioEnabled)
                        }
                    }
                }
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_CHILD_ACK) {
            val event = intent.getStringExtra(EXTRA_ACK_EVENT) ?: "ack"
            val message = intent.getStringExtra(EXTRA_ACK_MESSAGE) ?: ""
            val restLocked = intent.getBooleanExtra(EXTRA_ACK_REST_LOCKED, false)
            isRestLocked = restLocked
            socketClient?.sendChildAck(event, message, restLocked)
            socketClient?.sendTelemetryUpdate()
            return START_STICKY
        }

        if (intent?.action == ACTION_STOP) {
            stopMirroringAndSelf(
                MirrorUiState(
                    status = MirrorStatus.IDLE,
                    detailMessage = "Berbagi layar telah dihentikan."
                )
            )
            return START_NOT_STICKY
        }

        // Step 1: Must promote to Foreground Service BEFORE getMediaProjection()
        // Include FOREGROUND_SERVICE_TYPE_MICROPHONE when RECORD_AUDIO is granted so Android 11-14
        // does not silence AudioPlaybackCapture when the user switches to YouTube/games.
        ensureNotificationChannel()
        val initialNotification = buildNotification(getString(R.string.notif_standby))
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val hasRecordAudio = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.RECORD_AUDIO
            ) == PackageManager.PERMISSION_GRANTED
            val fgsType = if (hasRecordAudio) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION or
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            } else {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            }
            startForeground(NOTIFICATION_ID, initialNotification, fgsType)
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                initialNotification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            )
        } else {
            startForeground(NOTIFICATION_ID, initialNotification)
        }

        val resultCode = intent?.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
            ?: Activity.RESULT_CANCELED
        val resultData: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent?.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent?.getParcelableExtra(EXTRA_RESULT_DATA)
        }

        if (resultCode != Activity.RESULT_OK || resultData == null) {
            stopMirroringAndSelf(
                MirrorUiState(
                    status = MirrorStatus.ERROR,
                    detailMessage = "Izin tangkap layar tidak diberikan."
                )
            )
            return START_NOT_STICKY
        }

        // Clean up any previous session before starting fresh
        cleanupResources()

        val prefs = AppPrefs(this)
        val wsUrl = AppPrefs.toWebSocketUrl(prefs.serverUrl)
        if (wsUrl.isBlank()) {
            stopMirroringAndSelf(
                MirrorUiState(
                    status = MirrorStatus.ERROR,
                    detailMessage = "Alamat server belum diisi."
                )
            )
            return START_NOT_STICKY
        }

        val projectionManager =
            getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val mediaProjection = try {
            projectionManager.getMediaProjection(resultCode, resultData)
        } catch (e: SecurityException) {
            null
        }

        if (mediaProjection == null) {
            stopMirroringAndSelf(
                MirrorUiState(
                    status = MirrorStatus.ERROR,
                    detailMessage = "Gagal menginisialisasi MediaProjection Android."
                )
            )
            return START_NOT_STICKY
        }

        MirrorStateStore.update(
            MirrorUiState(
                status = MirrorStatus.CONNECTING,
                detailMessage = "Menghubungkan ke server $wsUrl ..."
            )
        )

        val crypto = E2eeCrypto(prefs.deviceId, prefs.pin)
        e2eeCrypto = crypto
        pointerOverlay = RemotePointerOverlay(applicationContext)

        val engine = ScreenCaptureEngine(
            context = applicationContext,
            mediaProjection = mediaProjection,
            onEncodedPacket = { packetBytes, isKeyframe ->
                val outBytes = if (isE2eeActive) crypto.encryptFramedPacket(packetBytes) else packetBytes
                socketClient?.sendBinaryPacket(outBytes, isKeyframe)
            },
            onProjectionStopped = {
                stopMirroringAndSelf(
                    MirrorUiState(
                        status = MirrorStatus.IDLE,
                        detailMessage = "Izin berbagi layar dihentikan oleh sistem."
                    )
                )
            }
        )
        captureEngine = engine
        engine.start()

        val audio = AudioPlaybackCaptureEngine(
            context = applicationContext,
            mediaProjection = mediaProjection,
            onAudioPacket = { audioPacket ->
                val outBytes = if (isE2eeActive) crypto.encryptFramedPacket(audioPacket) else audioPacket
                socketClient?.sendBinaryPacket(outBytes, isKeyframe = false)
            }
        )
        audioEngine = audio

        val relay = RelaySocketClient(
            wsUrl = wsUrl,
            deviceId = prefs.deviceId,
            pin = prefs.pin,
            deviceName = prefs.deviceName,
            telemetryProvider = { readDeviceTelemetry(engine) },
            onConnectedStandby = { viewerCount ->
                if (viewerCount == 0) {
                    updateNotification(getString(R.string.notif_standby))
                    MirrorStateStore.update(
                        MirrorUiState(
                            status = MirrorStatus.STANDBY,
                            detailMessage = "Terhubung (Standby Hemat Kuota — 0 KB/s sampai Orang Tua membuka pemantau).",
                            viewerCount = 0
                        )
                    )
                }
            },
            onStreamControl = { cfg ->
                lastStreamControl = cfg
                isE2eeActive = cfg.e2ee
                val effectiveStreaming = cfg.streaming && isScreenInteractive
                val effectiveAudio = cfg.audioEnabled && cfg.viewerCount > 0 && isScreenInteractive
                engine.updateStreamConfig(
                    streaming = effectiveStreaming,
                    codec = cfg.codec,
                    fps = cfg.fps,
                    quality = cfg.quality,
                    maxWidth = cfg.maxWidth,
                    bitrateKbps = cfg.bitrateKbps,
                    requestKeyframe = cfg.requestKeyframe
                )
                audio.setEnabled(effectiveAudio)

                if (effectiveStreaming || effectiveAudio) {
                    val modeLabel = if (!effectiveStreaming) "Audio Saja" else if (cfg.codec == "h264") "H.264" else "JPEG"
                    val e2eeLabel = if (cfg.e2ee) " E2EE" else ""
                    val audioLabel = if (effectiveStreaming && effectiveAudio) " + Audio" else ""
                    updateNotification(getString(R.string.notif_streaming))
                    MirrorStateStore.update(
                        MirrorUiState(
                            status = MirrorStatus.STREAMING,
                            detailMessage = "LIVE ($modeLabel$e2eeLabel$audioLabel): ${cfg.fps} FPS • ${cfg.maxWidth}p.",
                            viewerCount = cfg.viewerCount
                        )
                    )
                } else {
                    updateNotification(getString(R.string.notif_standby))
                    MirrorStateStore.update(
                        MirrorUiState(
                            status = MirrorStatus.STANDBY,
                            detailMessage = "Terhubung (Standby Hemat Baterai & Kuota — 0 KB/s).",
                            viewerCount = cfg.viewerCount
                        )
                    )
                }
            },
            onParentCommand = { cmd ->
                mainHandler.post { handleParentCommand(cmd) }
            },
            onReconnecting = { reason ->
                // Pause hardware encoder & audio while offline to save battery
                audio.setEnabled(false)
                engine.updateStreamConfig(
                    streaming = false,
                    codec = "h264",
                    fps = 24,
                    quality = 60,
                    maxWidth = 540,
                    bitrateKbps = 900,
                    requestKeyframe = false
                )
                updateNotification(getString(R.string.notif_reconnecting))
                MirrorStateStore.update(
                    MirrorUiState(
                        status = MirrorStatus.RECONNECTING,
                        detailMessage = reason
                    )
                )
            },
            onFatalError = { errMsg ->
                stopMirroringAndSelf(
                    MirrorUiState(
                        status = MirrorStatus.ERROR,
                        detailMessage = errMsg
                    )
                )
            }
        )
        socketClient = relay
        relay.start()

        registerSystemEvents()
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        isScreenInteractive = pm.isInteractive
        mainHandler.removeCallbacks(telemetryRunnable)
        mainHandler.postDelayed(telemetryRunnable, 30_000L)
        return START_REDELIVER_INTENT
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        captureEngine?.onDisplayOrientationOrSizeChanged()
        socketClient?.sendTelemetryUpdate()
    }

    override fun onDestroy() {
        cleanupResources()
        super.onDestroy()
    }

    private fun readDeviceTelemetry(engine: ScreenCaptureEngine): DeviceTelemetrySnapshot {
        val batteryManager = getSystemService(Context.BATTERY_SERVICE) as BatteryManager
        val batteryPct = batteryManager
            .getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
            .coerceIn(0, 100)

        val batteryStatusIntent = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val status = batteryStatusIntent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        val isCharging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
            status == BatteryManager.BATTERY_STATUS_FULL

        val powerManager = getSystemService(Context.POWER_SERVICE) as PowerManager
        val isScreenOn = powerManager.isInteractive

        val (width, height) = engine.getRawScreenDimensions()
        val usage = UsageStatsHelper.readTodayScreenTime(applicationContext)
        return DeviceTelemetrySnapshot(
            battery = batteryPct,
            charging = isCharging,
            screenOn = isScreenOn,
            width = width,
            height = height,
            currentApp = usage.currentApp,
            topApps = usage.topApps,
            restLocked = isRestLocked
        )
    }

    private fun handleParentCommand(cmd: ParentCommandMessage) {
        when (cmd.command) {
            "notify" -> {
                showParentAlertNotification("Pesan Orang Tua", cmd.message, RestLockActivity.MODE_NOTIFY)
                launchRestLockScreen(RestLockActivity.MODE_NOTIFY, cmd.message)
            }

            "lock_rest" -> {
                mainHandler.removeCallbacks(restTimerRunnable)
                if (cmd.enabled && cmd.durationMin > 0) {
                    // Countdown timer mode: notify user now, then lock automatically after durationMin
                    val warnMsg = "Pengingat: Mode Istirahat akan aktif otomatis dalam ${cmd.durationMin} menit."
                    showParentAlertNotification("Timer Istirahat (${cmd.durationMin} mnt)", warnMsg, RestLockActivity.MODE_NOTIFY)
                    socketClient?.sendChildAck("timer_started", "Timer istirahat ${cmd.durationMin} menit dimulai.", false)
                    mainHandler.postDelayed(restTimerRunnable, cmd.durationMin * 60_000L)
                } else {
                    isRestLocked = cmd.enabled
                    if (cmd.enabled) {
                        showParentAlertNotification("Mode Istirahat Aktif", cmd.message, RestLockActivity.MODE_LOCK_REST)
                        launchRestLockScreen(RestLockActivity.MODE_LOCK_REST, cmd.message)
                    } else {
                        sendBroadcast(
                            Intent(RestLockActivity.ACTION_DISMISS_REST_LOCK).setPackage(packageName)
                        )
                        socketClient?.sendChildAck("rest_unlocked", "Mode Istirahat dibuka oleh pemantau.", false)
                    }
                    socketClient?.sendTelemetryUpdate()
                }
            }

            "pointer" -> {
                val dims = captureEngine?.getRawScreenDimensions() ?: Pair(1080, 2400)
                pointerOverlay?.showAtNormalized(cmd.x, cmd.y, dims.first, dims.second)
            }
        }
    }

    private fun launchRestLockScreen(mode: String, message: String) {
        val intent = Intent(this, RestLockActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            putExtra(RestLockActivity.EXTRA_MODE, mode)
            putExtra(RestLockActivity.EXTRA_MESSAGE, message)
        }
        try {
            startActivity(intent)
        } catch (_: Exception) {
        }
    }

    private fun showParentAlertNotification(title: String, message: String, mode: String) {
        val alertChannelId = "kidwatch_parent_alerts"
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(
                alertChannelId,
                "Pesan & Mode Istirahat Orang Tua",
                NotificationManager.IMPORTANCE_HIGH
            )
            nm.createNotificationChannel(ch)
        }

        val intent = Intent(this, RestLockActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            putExtra(RestLockActivity.EXTRA_MODE, mode)
            putExtra(RestLockActivity.EXTRA_MESSAGE, message)
        }
        val pi = PendingIntent.getActivity(
            this,
            2042,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notif = NotificationCompat.Builder(this, alertChannelId)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(title)
            .setContentText(message)
            .setStyle(NotificationCompat.BigTextStyle().bigText(message))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .setContentIntent(pi)
            .setFullScreenIntent(pi, true)
            .build()

        nm.notify(2042, notif)
    }

    private fun registerSystemEvents() {
        if (isReceiverRegistered) return
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_SCREEN_OFF)
        }
        registerReceiver(systemEventsReceiver, filter)
        isReceiverRegistered = true
    }

    private fun cleanupResources() {
        mainHandler.removeCallbacks(telemetryRunnable)
        mainHandler.removeCallbacks(restTimerRunnable)
        if (isReceiverRegistered) {
            try {
                unregisterReceiver(systemEventsReceiver)
            } catch (_: Exception) {
            }
            isReceiverRegistered = false
        }
        audioEngine?.stop()
        audioEngine = null
        pointerOverlay?.dismiss()
        pointerOverlay = null
        e2eeCrypto = null
        isE2eeActive = false
        socketClient?.stop()
        socketClient = null
        captureEngine?.stop()
        captureEngine = null
    }

    private fun stopMirroringAndSelf(finalState: MirrorUiState) {
        cleanupResources()
        MirrorStateStore.update(finalState)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
            @Suppress("DEPRECATION")
            stopForeground(true)
        }
        stopSelf()
    }

    private fun ensureNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.notif_channel_name),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Menjaga koneksi berbagi layar KidWatch tetap berjalan di latar belakang"
                setShowBadge(false)
            }
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(contentText: String): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pendingOpen = PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(getString(R.string.notif_title))
            .setContentText(contentText)
            .setContentIntent(pendingOpen)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }

    private fun updateNotification(contentText: String) {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIFICATION_ID, buildNotification(contentText))
    }

    companion object {
        private const val CHANNEL_ID = "kidwatch_mirror_channel"
        private const val NOTIFICATION_ID = 1042

        const val ACTION_START = "com.kidwatch.mirror.ACTION_START"
        const val ACTION_STOP = "com.kidwatch.mirror.ACTION_STOP"
        const val ACTION_CHILD_ACK = "com.kidwatch.mirror.ACTION_CHILD_ACK"
        const val EXTRA_RESULT_CODE = "extra_result_code"
        const val EXTRA_RESULT_DATA = "extra_result_data"
        const val EXTRA_ACK_EVENT = "extra_ack_event"
        const val EXTRA_ACK_MESSAGE = "extra_ack_message"
        const val EXTRA_ACK_REST_LOCKED = "extra_ack_rest_locked"
    }
}

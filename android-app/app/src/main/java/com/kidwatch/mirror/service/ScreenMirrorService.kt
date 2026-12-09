package com.kidwatch.mirror.service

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
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.media.projection.MediaProjectionManager
import android.os.BatteryManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import com.kidwatch.mirror.R
import com.kidwatch.mirror.capture.ScreenCaptureEngine
import com.kidwatch.mirror.data.AppPrefs
import com.kidwatch.mirror.network.DeviceTelemetrySnapshot
import com.kidwatch.mirror.network.RelaySocketClient
import com.kidwatch.mirror.ui.MainActivity

class ScreenMirrorService : Service() {

    private var captureEngine: ScreenCaptureEngine? = null
    private var socketClient: RelaySocketClient? = null
    private var isReceiverRegistered = false

    private val systemEventsReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_SCREEN_ON,
                Intent.ACTION_SCREEN_OFF -> {
                    socketClient?.sendTelemetryUpdate()
                }
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopMirroringAndSelf(
                MirrorUiState(
                    status = MirrorStatus.IDLE,
                    detailMessage = "Berbagi layar telah dihentikan."
                )
            )
            return START_NOT_STICKY
        }

        // Step 1: Must promote to Foreground Service with MEDIA_PROJECTION type BEFORE getMediaProjection()
        ensureNotificationChannel()
        val initialNotification = buildNotification(getString(R.string.notif_standby))
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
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

        val engine = ScreenCaptureEngine(
            context = applicationContext,
            mediaProjection = mediaProjection,
            onEncodedPacket = { packetBytes, isKeyframe ->
                socketClient?.sendBinaryPacket(packetBytes, isKeyframe)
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
                            detailMessage = "Terhubung (Standby Hemat Kuota — 0 KB/s sampai Orang Tua membuka browser).",
                            viewerCount = 0
                        )
                    )
                }
            },
            onStreamControl = { cfg ->
                engine.updateStreamConfig(
                    streaming = cfg.streaming,
                    codec = cfg.codec,
                    fps = cfg.fps,
                    quality = cfg.quality,
                    maxWidth = cfg.maxWidth,
                    bitrateKbps = cfg.bitrateKbps,
                    requestKeyframe = cfg.requestKeyframe
                )

                if (cfg.streaming) {
                    val modeLabel = if (cfg.codec == "h264") "H.264" else "JPEG"
                    updateNotification(getString(R.string.notif_streaming))
                    MirrorStateStore.update(
                        MirrorUiState(
                            status = MirrorStatus.STREAMING,
                            detailMessage = "LIVE ($modeLabel): Layar sedang dipantau (${cfg.fps} FPS • ${cfg.maxWidth}p).",
                            viewerCount = cfg.viewerCount
                        )
                    )
                } else {
                    updateNotification(getString(R.string.notif_standby))
                    MirrorStateStore.update(
                        MirrorUiState(
                            status = MirrorStatus.STANDBY,
                            detailMessage = "Terhubung (Standby Hemat Kuota — menunggu Orang Tua membuka dashboard).",
                            viewerCount = cfg.viewerCount
                        )
                    )
                }
            },
            onReconnecting = { reason ->
                // Pause hardware encoder while offline to save battery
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
        return DeviceTelemetrySnapshot(
            battery = batteryPct,
            charging = isCharging,
            screenOn = isScreenOn,
            width = width,
            height = height
        )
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
        if (isReceiverRegistered) {
            try {
                unregisterReceiver(systemEventsReceiver)
            } catch (_: Exception) {
            }
            isReceiverRegistered = false
        }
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
        const val EXTRA_RESULT_CODE = "extra_result_code"
        const val EXTRA_RESULT_DATA = "extra_result_data"
    }
}

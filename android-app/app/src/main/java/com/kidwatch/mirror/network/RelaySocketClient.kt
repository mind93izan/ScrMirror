package com.kidwatch.mirror.network

import android.os.Build
import android.os.Handler
import android.os.Looper
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONObject
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

data class StreamControlConfig(
    val streaming: Boolean,
    val viewerCount: Int,
    val codec: String,
    val e2ee: Boolean,
    val fps: Int,
    val quality: Int,
    val maxWidth: Int,
    val bitrateKbps: Int,
    val audioEnabled: Boolean,
    val requestKeyframe: Boolean
)

data class ParentCommandMessage(
    val command: String,
    val message: String,
    val enabled: Boolean,
    val durationMin: Int,
    val x: Float = 0.5f,
    val y: Float = 0.5f
)

data class DeviceTelemetrySnapshot(
    val battery: Int,
    val charging: Boolean,
    val screenOn: Boolean,
    val width: Int,
    val height: Int,
    val currentApp: String = "",
    val topApps: List<com.kidwatch.mirror.data.AppUsageEntry> = emptyList(),
    val restLocked: Boolean = false
)

class RelaySocketClient(
    private val wsUrl: String,
    private val deviceId: String,
    private val pin: String,
    private val deviceName: String,
    private val telemetryProvider: () -> DeviceTelemetrySnapshot,
    private val onConnectedStandby: (viewerCount: Int) -> Unit,
    private val onStreamControl: (StreamControlConfig) -> Unit,
    private val onParentCommand: (ParentCommandMessage) -> Unit,
    private val onReconnecting: (reason: String) -> Unit,
    private val onFatalError: (message: String) -> Unit
) {
    private val client = OkHttpClient.Builder()
        .pingInterval(30, TimeUnit.SECONDS)
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .build()

    private val mainHandler = Handler(Looper.getMainLooper())
    private val isStopped = AtomicBoolean(false)

    @Volatile
    private var webSocket: WebSocket? = null
    private var reconnectAttempt = 0

    fun start() {
        isStopped.set(false)
        reconnectAttempt = 0
        connectInternal()
    }

    fun stop() {
        isStopped.set(true)
        mainHandler.removeCallbacksAndMessages(null)
        try {
            webSocket?.close(1000, "Service stopped")
        } catch (_: Exception) {
        }
        webSocket = null
        client.dispatcher.executorService.shutdown()
    }

    /**
     * Sends a framed binary packet (byte 0 = frame type: 0x00 JPEG, 0x01 H.264 Key, 0x02 H.264 Delta).
     * Keyframes get a higher queue allowance so viewers recover immediately after network congestion.
     */
    fun sendBinaryPacket(packetBytes: ByteArray, isKeyframe: Boolean): Boolean {
        val ws = webSocket ?: return false
        val limit = if (isKeyframe) MAX_QUEUE_KEYFRAME_BYTES else MAX_QUEUE_DELTA_BYTES
        if (ws.queueSize() > limit) {
            return false
        }
        return ws.send(ByteString.of(*packetBytes))
    }

    fun sendTelemetryUpdate() {
        val ws = webSocket ?: return
        val snap = telemetryProvider()
        val appsArray = org.json.JSONArray()
        for (entry in snap.topApps) {
            appsArray.put(JSONObject().apply {
                put("name", entry.name)
                put("minutes", entry.minutes)
            })
        }
        val payload = JSONObject().apply {
            put("type", "device_telemetry")
            put("battery", snap.battery)
            put("charging", snap.charging)
            put("screenOn", snap.screenOn)
            put("width", snap.width)
            put("height", snap.height)
            put("currentApp", snap.currentApp)
            put("topApps", appsArray)
            put("restLocked", snap.restLocked)
        }
        ws.send(payload.toString())
    }

    fun sendChildAck(event: String, message: String, restLocked: Boolean) {
        val ws = webSocket ?: return
        val payload = JSONObject().apply {
            put("type", "child_ack")
            put("event", event)
            put("message", message)
            put("restLocked", restLocked)
        }
        ws.send(payload.toString())
    }

    private fun sendPing() {
        val ws = webSocket ?: return
        val payload = JSONObject().apply {
            put("type", "ping")
            put("ts", System.currentTimeMillis())
        }
        ws.send(payload.toString())
    }

    private fun connectInternal() {
        if (isStopped.get()) return

        val request = try {
            Request.Builder().url(wsUrl).build()
        } catch (e: IllegalArgumentException) {
            onFatalError("Format URL Server tidak valid: $wsUrl")
            return
        }

        webSocket = client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (isStopped.get()) return
                reconnectAttempt = 0

                val snap = telemetryProvider()
                val appsArray = org.json.JSONArray()
                for (entry in snap.topApps) {
                    appsArray.put(JSONObject().apply {
                        put("name", entry.name)
                        put("minutes", entry.minutes)
                    })
                }
                val registerMsg = JSONObject().apply {
                    put("type", "register_device")
                    put("deviceId", deviceId)
                    put("pin", pin)
                    put("deviceName", deviceName)
                    put("model", "${Build.MANUFACTURER} ${Build.MODEL}".trim())
                    put("androidVersion", Build.VERSION.RELEASE ?: "${Build.VERSION.SDK_INT}")
                    put("battery", snap.battery)
                    put("charging", snap.charging)
                    put("screenOn", snap.screenOn)
                    put("width", snap.width)
                    put("height", snap.height)
                    put("currentApp", snap.currentApp)
                    put("topApps", appsArray)
                    put("restLocked", snap.restLocked)
                }
                webSocket.send(registerMsg.toString())
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (isStopped.get()) return
                try {
                    val json = JSONObject(text)
                    when (json.optString("type")) {
                        "registered" -> {
                            val viewers = json.optInt("viewerCount", 0)
                            onConnectedStandby(viewers)
                        }

                        "register_error" -> {
                            val errMsg = json.optString("message", "Registrasi perangkat ditolak server.")
                            isStopped.set(true)
                            onFatalError(errMsg)
                        }

                        "stream_control" -> {
                            val config = StreamControlConfig(
                                streaming = json.optBoolean("streaming", false),
                                viewerCount = json.optInt("viewerCount", 0),
                                codec = json.optString("codec", "h264"),
                                e2ee = json.optBoolean("e2ee", false),
                                fps = json.optInt("fps", 24).coerceIn(2, 30),
                                quality = json.optInt("quality", 60).coerceIn(20, 85),
                                maxWidth = json.optInt("maxWidth", 540).coerceIn(320, 1080),
                                bitrateKbps = json.optInt("bitrateKbps", 900).coerceIn(250, 4000),
                                audioEnabled = json.optBoolean("audioEnabled", false),
                                requestKeyframe = json.optBoolean("requestKeyframe", false)
                            )
                            onStreamControl(config)
                        }

                        "parent_command" -> {
                            val cmd = ParentCommandMessage(
                                command = json.optString("command", ""),
                                message = json.optString("message", ""),
                                enabled = json.optBoolean("enabled", false),
                                durationMin = json.optInt("durationMin", 0),
                                x = json.optDouble("x", 0.5).toFloat(),
                                y = json.optDouble("y", 0.5).toFloat()
                            )
                            onParentCommand(cmd)
                        }
                    }
                } catch (_: Exception) {
                }
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(code, reason)
                if (code == 4001) return
                scheduleReconnect("Koneksi ditutup ($code)")
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                scheduleReconnect(t.localizedMessage ?: "Jaringan terputus")
            }
        })
    }

    private fun scheduleReconnect(reason: String) {
        if (isStopped.get()) return

        reconnectAttempt += 1
        // Battery-friendly exponential backoff so cellular radio isn't hammered when offline
        val delayMs = when (reconnectAttempt) {
            1 -> 2_000L
            2 -> 5_000L
            3 -> 15_000L
            else -> 30_000L
        }

        onReconnecting("Menyambung ulang ke server... ($reason)")
        mainHandler.postDelayed({
            if (!isStopped.get()) {
                connectInternal()
            }
        }, delayMs)
    }

    companion object {
        private const val MAX_QUEUE_DELTA_BYTES = 512L * 1024L
        private const val MAX_QUEUE_KEYFRAME_BYTES = 1024L * 1024L
    }
}

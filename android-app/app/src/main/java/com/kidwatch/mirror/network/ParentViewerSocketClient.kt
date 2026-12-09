package com.kidwatch.mirror.network

import android.os.Handler
import android.os.Looper
import com.kidwatch.mirror.crypto.E2eeCrypto
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONObject
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

data class ChildDeviceInfo(
    val deviceName: String,
    val model: String,
    val androidVersion: String,
    val battery: Int,
    val charging: Boolean,
    val screenOn: Boolean,
    val width: Int,
    val height: Int,
    val currentApp: String = "",
    val topApps: List<com.kidwatch.mirror.data.AppUsageEntry> = emptyList(),
    val restLocked: Boolean = false
)

data class ViewerStreamConfig(
    val codec: String,
    val e2ee: Boolean,
    val fps: Int,
    val quality: Int,
    val maxWidth: Int,
    val bitrateKbps: Int,
    val audioEnabled: Boolean,
    val paused: Boolean
)

class ParentViewerSocketClient(
    private val wsUrl: String,
    private val deviceId: String,
    private val pin: String,
    private val onJoined: (online: Boolean, info: ChildDeviceInfo, cfg: ViewerStreamConfig) -> Unit,
    private val onDeviceStatus: (online: Boolean, info: ChildDeviceInfo) -> Unit,
    private val onConfigUpdated: (cfg: ViewerStreamConfig) -> Unit,
    private val onChildAck: (message: String, restLocked: Boolean) -> Unit,
    private val onBinaryFrame: (frameType: Byte, payload: ByteArray, totalBytes: Int) -> Unit,
    private val onJoinError: (message: String) -> Unit,
    private val onDisconnected: (reconnecting: Boolean, message: String) -> Unit
) {
    private val client = OkHttpClient.Builder()
        .pingInterval(20, TimeUnit.SECONDS)
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .build()

    private val mainHandler = Handler(Looper.getMainLooper())
    private val isStopped = AtomicBoolean(false)
    private val e2eeCrypto = E2eeCrypto(deviceId, pin)

    @Volatile
    private var webSocket: WebSocket? = null
    private var hasJoinedOnce = false

    private val heartbeatRunnable = object : Runnable {
        override fun run() {
            if (isStopped.get()) return
            sendJson(JSONObject().apply {
                put("type", "ping")
                put("ts", System.currentTimeMillis())
            })
            mainHandler.postDelayed(this, 20_000L)
        }
    }

    fun start() {
        isStopped.set(false)
        hasJoinedOnce = false
        connectInternal()
    }

    fun stop() {
        isStopped.set(true)
        mainHandler.removeCallbacksAndMessages(null)
        try {
            webSocket?.close(1000, "Viewer closed")
        } catch (_: Exception) {
        }
        webSocket = null
        client.dispatcher.executorService.shutdown()
    }

    fun updateStreamConfig(
        fps: Int? = null,
        quality: Int? = null,
        maxWidth: Int? = null,
        bitrateKbps: Int? = null,
        audioEnabled: Boolean? = null,
        paused: Boolean? = null
    ) {
        val json = JSONObject().apply {
            put("type", "update_stream_config")
            fps?.let { put("fps", it) }
            quality?.let { put("quality", it) }
            maxWidth?.let { put("maxWidth", it) }
            bitrateKbps?.let { put("bitrateKbps", it) }
            audioEnabled?.let { put("audioEnabled", it) }
            paused?.let { put("paused", it) }
        }
        sendJson(json)
    }

    fun sendParentNotice(message: String) {
        sendJson(JSONObject().apply {
            put("type", "parent_command")
            put("command", "notify")
            put("message", message)
        })
    }

    fun sendRestLock(enabled: Boolean, message: String, durationMin: Int = 0) {
        sendJson(JSONObject().apply {
            put("type", "parent_command")
            put("command", "lock_rest")
            put("enabled", enabled)
            put("message", message)
            put("durationMin", durationMin)
        })
    }

    fun sendPointer(xNorm: Float, yNorm: Float) {
        sendJson(JSONObject().apply {
            put("type", "parent_command")
            put("command", "pointer")
            put("x", xNorm.coerceIn(0f, 1f))
            put("y", yNorm.coerceIn(0f, 1f))
        })
    }

    fun requestKeyframe() {
        sendJson(JSONObject().apply {
            put("type", "request_keyframe")
        })
    }

    private fun sendJson(obj: JSONObject) {
        try {
            webSocket?.send(obj.toString())
        } catch (_: Exception) {
        }
    }

    private fun connectInternal() {
        if (isStopped.get()) return

        val request = try {
            Request.Builder().url(wsUrl).build()
        } catch (_: IllegalArgumentException) {
            mainHandler.post { onJoinError("Format URL Server tidak valid: $wsUrl") }
            return
        }

        webSocket = client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (isStopped.get()) return
                val joinMsg = JSONObject().apply {
                    put("type", "join_viewer")
                    put("deviceId", deviceId)
                    put("pin", pin)
                    put("supportsH264", true)
                    put("supportsE2ee", true)
                }
                webSocket.send(joinMsg.toString())

                mainHandler.removeCallbacks(heartbeatRunnable)
                mainHandler.postDelayed(heartbeatRunnable, 20_000L)
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                if (isStopped.get() || bytes.size < 2) return
                val raw = bytes.toByteArray()
                val decoded = e2eeCrypto.decryptFramedPacket(raw) ?: return
                onBinaryFrame(decoded.first, decoded.second, raw.size)
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (isStopped.get()) return
                try {
                    val json = JSONObject(text)
                    when (json.optString("type")) {
                        "join_error" -> {
                            isStopped.set(true)
                            val msg = json.optString("message", "Gagal masuk ke perangkat anak.")
                            mainHandler.post { onJoinError(msg) }
                            webSocket.close(1000, "Join rejected")
                        }

                        "joined" -> {
                            hasJoinedOnce = true
                            val online = json.optBoolean("online", false)
                            val info = parseDeviceInfo(json.optJSONObject("deviceInfo"))
                            val cfg = parseStreamConfig(json.optJSONObject("streamConfig"))
                            mainHandler.post { onJoined(online, info, cfg) }
                        }

                        "device_status" -> {
                            val online = json.optBoolean("online", false)
                            val info = parseDeviceInfo(json.optJSONObject("deviceInfo"))
                            mainHandler.post { onDeviceStatus(online, info) }
                        }

                        "stream_config_updated" -> {
                            val cfg = parseStreamConfig(json.optJSONObject("streamConfig"))
                            mainHandler.post { onConfigUpdated(cfg) }
                        }

                        "child_ack" -> {
                            val msg = json.optString("message", "Konfirmasi diterima dari HP anak.")
                            val locked = json.optBoolean("restLocked", false)
                            mainHandler.post { onChildAck(msg, locked) }
                        }

                        "force_disconnect" -> {
                            isStopped.set(true)
                            val msg = json.optString("message", "Sesi berakhir. Silakan masuk ulang.")
                            mainHandler.post { onJoinError(msg) }
                        }
                    }
                } catch (_: Exception) {
                }
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(code, reason)
                handleDisconnect("Koneksi ditutup ($code)")
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                val reason = t.localizedMessage ?: "Gagal terhubung ke server"
                if (!hasJoinedOnce) {
                    isStopped.set(true)
                    mainHandler.post { onJoinError("Tidak dapat terhubung ke server: $reason") }
                } else {
                    handleDisconnect(reason)
                }
            }
        })
    }

    private fun handleDisconnect(reason: String) {
        if (isStopped.get()) return
        mainHandler.removeCallbacks(heartbeatRunnable)
        mainHandler.post { onDisconnected(true, "Menyambung ulang... ($reason)") }
        mainHandler.postDelayed({
            if (!isStopped.get()) connectInternal()
        }, 2500L)
    }

    private fun parseDeviceInfo(obj: JSONObject?): ChildDeviceInfo {
        if (obj == null) {
            return ChildDeviceInfo("HP Anak", "Android", "-", 0, false, true, 540, 1200)
        }
        val apps = mutableListOf<com.kidwatch.mirror.data.AppUsageEntry>()
        val arr = obj.optJSONArray("topApps")
        if (arr != null) {
            for (i in 0 until arr.length()) {
                val item = arr.optJSONObject(i) ?: continue
                apps.add(
                    com.kidwatch.mirror.data.AppUsageEntry(
                        name = item.optString("name", "Aplikasi"),
                        minutes = item.optInt("minutes", 0)
                    )
                )
            }
        }
        return ChildDeviceInfo(
            deviceName = obj.optString("deviceName", "HP Anak"),
            model = obj.optString("model", "Android"),
            androidVersion = obj.optString("androidVersion", "-"),
            battery = obj.optInt("battery", 0),
            charging = obj.optBoolean("charging", false),
            screenOn = obj.optBoolean("screenOn", true),
            width = obj.optInt("width", 540),
            height = obj.optInt("height", 1200),
            currentApp = obj.optString("currentApp", ""),
            topApps = apps,
            restLocked = obj.optBoolean("restLocked", false)
        )
    }

    private fun parseStreamConfig(obj: JSONObject?): ViewerStreamConfig {
        if (obj == null) {
            return ViewerStreamConfig("h264", true, 24, 60, 540, 900, false, false)
        }
        return ViewerStreamConfig(
            codec = obj.optString("codec", "h264"),
            e2ee = obj.optBoolean("e2ee", false),
            fps = obj.optInt("fps", 24),
            quality = obj.optInt("quality", 60),
            maxWidth = obj.optInt("maxWidth", 540),
            bitrateKbps = obj.optInt("bitrateKbps", 900),
            audioEnabled = obj.optBoolean("audioEnabled", false),
            paused = obj.optBoolean("paused", false)
        )
    }
}

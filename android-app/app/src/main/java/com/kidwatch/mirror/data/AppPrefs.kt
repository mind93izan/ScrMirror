package com.kidwatch.mirror.data

import android.content.Context
import android.os.Build
import kotlin.random.Random

class AppPrefs(context: Context) {

    private val prefs = context.getSharedPreferences("kidwatch_prefs", Context.MODE_PRIVATE)

    var deviceId: String
        get() {
            var current = prefs.getString(KEY_DEVICE_ID, null)
            if (current.isNullOrBlank()) {
                current = generateSixDigitCode()
                prefs.edit().putString(KEY_DEVICE_ID, current).apply()
            }
            return current
        }
        set(value) {
            prefs.edit().putString(KEY_DEVICE_ID, value.trim().uppercase()).apply()
        }

    var serverUrl: String
        get() = prefs.getString(KEY_SERVER_URL, "") ?: ""
        set(value) {
            prefs.edit().putString(KEY_SERVER_URL, value.trim()).apply()
        }

    var deviceName: String
        get() = prefs.getString(KEY_DEVICE_NAME, "HP ${Build.MODEL}") ?: "HP Anak"
        set(value) {
            prefs.edit().putString(KEY_DEVICE_NAME, value.trim()).apply()
        }

    var pin: String
        get() = prefs.getString(KEY_PIN, "") ?: ""
        set(value) {
            prefs.edit().putString(KEY_PIN, value.trim()).apply()
        }

    var parentServerUrl: String
        get() = prefs.getString(KEY_PARENT_SERVER_URL, serverUrl) ?: ""
        set(value) {
            prefs.edit().putString(KEY_PARENT_SERVER_URL, value.trim()).apply()
        }

    var parentTargetDeviceId: String
        get() = prefs.getString(KEY_PARENT_TARGET_DEVICE, "") ?: ""
        set(value) {
            prefs.edit().putString(KEY_PARENT_TARGET_DEVICE, value.trim().uppercase()).apply()
        }

    var parentTargetPin: String
        get() = prefs.getString(KEY_PARENT_TARGET_PIN, "") ?: ""
        set(value) {
            prefs.edit().putString(KEY_PARENT_TARGET_PIN, value.trim()).apply()
        }

    fun regenerateDeviceCode(): String {
        val next = generateSixDigitCode()
        deviceId = next
        return next
    }

    companion object {
        private const val KEY_DEVICE_ID = "device_id"
        private const val KEY_SERVER_URL = "server_url"
        private const val KEY_DEVICE_NAME = "device_name"
        private const val KEY_PIN = "parent_pin"
        private const val KEY_PARENT_SERVER_URL = "parent_server_url"
        private const val KEY_PARENT_TARGET_DEVICE = "parent_target_device_id"
        private const val KEY_PARENT_TARGET_PIN = "parent_target_pin"

        fun generateSixDigitCode(): String {
            return Random.nextInt(100_000, 999_999).toString()
        }

        /**
         * Normalizes any user-entered URL into a valid WebSocket endpoint ending with `/ws`.
         * Examples:
         * - https://kidwatch.onrender.com -> wss://kidwatch.onrender.com/ws
         * - http://192.168.1.10:3000      -> ws://192.168.1.10:3000/ws
         * - kidwatch.onrender.com         -> wss://kidwatch.onrender.com/ws
         */
        fun toWebSocketUrl(rawUrl: String): String {
            var cleaned = rawUrl.trim().trimEnd('/')
            if (cleaned.isEmpty()) return ""

            cleaned = when {
                cleaned.startsWith("https://", ignoreCase = true) ->
                    "wss://" + cleaned.substringAfter("://")
                cleaned.startsWith("http://", ignoreCase = true) ->
                    "ws://" + cleaned.substringAfter("://")
                cleaned.startsWith("wss://", ignoreCase = true) ||
                    cleaned.startsWith("ws://", ignoreCase = true) -> cleaned
                else -> {
                    // Default to ws:// for local IPs, wss:// for internet domains
                    val hostPart = cleaned.substringBefore('/').substringBefore(':')
                    val isLocal = hostPart == "localhost" ||
                        hostPart.startsWith("192.168.") ||
                        hostPart.startsWith("10.") ||
                        hostPart.startsWith("172.")
                    if (isLocal) "ws://$cleaned" else "wss://$cleaned"
                }
            }

            return if (cleaned.endsWith("/ws", ignoreCase = true)) {
                cleaned
            } else {
                "$cleaned/ws"
            }
        }
    }
}

package com.kidwatch.mirror.data

import android.content.Context
import android.net.Uri
import android.os.Build
import org.json.JSONArray
import org.json.JSONObject
import kotlin.random.Random

data class SavedChildProfile(
    val deviceId: String,
    val label: String,
    val serverUrl: String,
    val pin: String
)

data class PairingLinkData(
    val serverUrl: String,
    val deviceId: String,
    val pin: String
)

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

    /**
     * Universal user profile: "child" (Anak), "teen" (Remaja), "adult" (Dewasa / Umum).
     * Child & Teen lock the Stop button behind PIN; Adult/Universal allows stopping anytime.
     */
    var usageProfile: String
        get() = prefs.getString(KEY_USAGE_PROFILE, PROFILE_CHILD) ?: PROFILE_CHILD
        set(value) {
            prefs.edit().putString(KEY_USAGE_PROFILE, value).apply()
        }

    val requiresPinToStop: Boolean
        get() = usageProfile != PROFILE_ADULT && pin.isNotBlank()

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

    fun getSavedChildren(): List<SavedChildProfile> {
        val raw = prefs.getString(KEY_FAMILY_HUB_LIST, null) ?: return emptyList()
        return try {
            val arr = JSONArray(raw)
            val result = mutableListOf<SavedChildProfile>()
            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                result.add(
                    SavedChildProfile(
                        deviceId = obj.optString("deviceId", ""),
                        label = obj.optString("label", "HP Anak"),
                        serverUrl = obj.optString("serverUrl", ""),
                        pin = obj.optString("pin", "")
                    )
                )
            }
            result.filter { it.deviceId.isNotBlank() }
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun saveChildProfile(profile: SavedChildProfile) {
        val list = getSavedChildren().toMutableList()
        list.removeAll { it.deviceId.equals(profile.deviceId, ignoreCase = true) }
        list.add(0, profile)
        writeSavedChildren(list.take(10))
    }

    fun removeChildProfile(deviceId: String) {
        val list = getSavedChildren().filterNot { it.deviceId.equals(deviceId, ignoreCase = true) }
        writeSavedChildren(list)
    }

    private fun writeSavedChildren(list: List<SavedChildProfile>) {
        val arr = JSONArray()
        for (item in list) {
            arr.put(JSONObject().apply {
                put("deviceId", item.deviceId)
                put("label", item.label)
                put("serverUrl", item.serverUrl)
                put("pin", item.pin)
            })
        }
        prefs.edit().putString(KEY_FAMILY_HUB_LIST, arr.toString()).apply()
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
        private const val KEY_USAGE_PROFILE = "usage_profile"
        private const val KEY_PARENT_SERVER_URL = "parent_server_url"
        private const val KEY_PARENT_TARGET_DEVICE = "parent_target_device_id"
        private const val KEY_PARENT_TARGET_PIN = "parent_target_pin"
        private const val KEY_FAMILY_HUB_LIST = "family_hub_children"

        const val PROFILE_CHILD = "child"
        const val PROFILE_TEEN = "teen"
        const val PROFILE_ADULT = "adult"

        fun buildPairingLink(serverUrl: String, deviceId: String, pin: String): String {
            return Uri.Builder()
                .scheme("kidwatch")
                .authority("pair")
                .appendQueryParameter("u", serverUrl.trim())
                .appendQueryParameter("d", deviceId.trim().uppercase())
                .appendQueryParameter("p", pin.trim())
                .build()
                .toString()
        }

        fun parsePairingLink(rawText: String?): PairingLinkData? {
            if (rawText.isNullOrBlank()) return null
            val trimmed = rawText.trim()
            val startIdx = trimmed.indexOf("kidwatch://pair", ignoreCase = true)
            if (startIdx < 0) return null
            val linkPart = trimmed.substring(startIdx).substringBefore(' ').substringBefore('\n')
            return try {
                val uri = Uri.parse(linkPart)
                val u = uri.getQueryParameter("u").orEmpty().trim()
                val d = uri.getQueryParameter("d").orEmpty().trim().uppercase()
                val p = uri.getQueryParameter("p").orEmpty().trim()
                if (u.isNotEmpty() && d.length >= 4 && p.length >= 4) {
                    PairingLinkData(u, d, p)
                } else {
                    null
                }
            } catch (_: Exception) {
                null
            }
        }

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

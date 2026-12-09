package com.kidwatch.mirror.data

import android.app.AppOpsManager
import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Process
import java.util.Calendar

data class AppUsageEntry(
    val name: String,
    val minutes: Int
)

data class ScreenTimeSnapshot(
    val currentApp: String,
    val topApps: List<AppUsageEntry>
)

object UsageStatsHelper {

    fun hasUsagePermission(context: Context): Boolean {
        val appOps = context.getSystemService(Context.APP_OPS_SERVICE) as? AppOpsManager
            ?: return false
        val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            appOps.unsafeCheckOpNoThrow(
                AppOpsManager.OPSTR_GET_USAGE_STATS,
                Process.myUid(),
                context.packageName
            )
        } else {
            @Suppress("DEPRECATION")
            appOps.checkOpNoThrow(
                AppOpsManager.OPSTR_GET_USAGE_STATS,
                Process.myUid(),
                context.packageName
            )
        }
        return mode == AppOpsManager.MODE_ALLOWED
    }

    fun readTodayScreenTime(context: Context): ScreenTimeSnapshot {
        if (!hasUsagePermission(context)) {
            return ScreenTimeSnapshot(currentApp = "", topApps = emptyList())
        }

        return try {
            val usm = context.getSystemService(Context.USAGE_STATS_SERVICE) as UsageStatsManager
            val now = System.currentTimeMillis()
            val startOfDay = Calendar.getInstance().apply {
                set(Calendar.HOUR_OF_DAY, 0)
                set(Calendar.MINUTE, 0)
                set(Calendar.SECOND, 0)
                set(Calendar.MILLISECOND, 0)
            }.timeInMillis

            val stats = usm.queryUsageStats(UsageStatsManager.INTERVAL_DAILY, startOfDay, now)
                ?: return ScreenTimeSnapshot("", emptyList())

            val pm = context.packageManager

            // Find most recently used foreground app
            val latestUsed = stats
                .filter { it.lastTimeUsed > 0 && it.totalTimeInForeground > 0 }
                .maxByOrNull { it.lastTimeUsed }
            val currentAppName = latestUsed?.packageName?.let { resolveAppLabel(pm, it) } ?: ""

            // Aggregate foreground minutes per package
            val grouped = HashMap<String, Long>()
            for (item in stats) {
                if (item.totalTimeInForeground < 30_000L) continue
                grouped[item.packageName] =
                    (grouped[item.packageName] ?: 0L) + item.totalTimeInForeground
            }

            val topList = grouped.entries
                .sortedByDescending { it.value }
                .take(6)
                .map { (pkg, ms) ->
                    AppUsageEntry(
                        name = resolveAppLabel(pm, pkg),
                        minutes = (ms / 60_000L).toInt().coerceAtLeast(1)
                    )
                }

            ScreenTimeSnapshot(currentApp = currentAppName, topApps = topList)
        } catch (_: Throwable) {
            ScreenTimeSnapshot(currentApp = "", topApps = emptyList())
        }
    }

    private fun resolveAppLabel(pm: PackageManager, packageName: String): String {
        return try {
            val info = pm.getApplicationInfo(packageName, 0)
            pm.getApplicationLabel(info).toString()
        } catch (_: Exception) {
            packageName.substringAfterLast('.')
        }
    }
}

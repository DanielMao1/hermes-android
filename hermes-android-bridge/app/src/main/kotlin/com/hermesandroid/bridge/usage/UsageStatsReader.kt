package com.hermesandroid.bridge.usage

import android.app.AppOpsManager
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Process
import com.hermesandroid.bridge.BridgeApplication
import com.hermesandroid.bridge.model.ActionResult

/**
 * Reads device app-usage from [UsageStatsManager] and reconstructs a foreground
 * session timeline by pairing RESUMED/PAUSED events.
 *
 * Requires the special PACKAGE_USAGE_STATS "Usage access" grant, which the user
 * must toggle manually in Settings (it cannot be requested at runtime). When the
 * grant is missing, [query] returns a failed [ActionResult] carrying
 * `needsPermission = true` and the exact settings path, so callers can surface a
 * clear instruction instead of an empty report.
 *
 * Granularity is app-level only: package name + foreground time windows. There is
 * no visibility into in-app content. The OS keeps detailed events for ~7 days.
 */
object UsageStatsReader {

    private const val SETTINGS_HINT =
        "Open Settings > Apps > Special app access > Usage access > Hermes Bridge and turn it on."

    /** True when this app currently holds the Usage access grant. */
    fun hasPermission(context: Context): Boolean {
        val appOps = context.getSystemService(Context.APP_OPS_SERVICE) as AppOpsManager
        val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            appOps.unsafeCheckOpNoThrow(
                AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), context.packageName
            )
        } else {
            @Suppress("DEPRECATION")
            appOps.checkOpNoThrow(
                AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), context.packageName
            )
        }
        return mode == AppOpsManager.MODE_ALLOWED
    }

    /**
     * Returns foreground usage between [since] and [until] (epoch millis) as a
     * session timeline plus per-app rollups.
     *
     * data = {
     *   since, until,
     *   sessions: [{ package, label, start, end, durationMs, ongoing }, ...] (start asc),
     *   byApp:    [{ package, label, totalMs, sessions }, ...]               (totalMs desc),
     *   totalForegroundMs, sessionCount, appCount
     * }
     */
    fun query(since: Long, until: Long): ActionResult {
        val context = BridgeApplication.appContext
        if (!hasPermission(context)) {
            return ActionResult(
                false,
                "Usage access not granted. $SETTINGS_HINT",
                mapOf("needsPermission" to true, "settingsHint" to SETTINGS_HINT)
            )
        }
        if (until <= since) {
            return ActionResult(false, "Invalid window: until ($until) must be after since ($since)")
        }

        val usm = context.getSystemService(Context.USAGE_STATS_SERVICE) as UsageStatsManager
        val pm = context.packageManager
        val labelCache = HashMap<String, String>()
        fun labelOf(pkg: String): String = labelCache.getOrPut(pkg) {
            try {
                pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
            } catch (_: PackageManager.NameNotFoundException) {
                pkg
            }
        }

        // Pair RESUMED -> PAUSED per package into foreground sessions.
        // Constants ACTIVITY_RESUMED/PAUSED (API 29) share the integer values of the
        // legacy MOVE_TO_FOREGROUND/BACKGROUND, so both are matched for API 26+.
        val openSince = HashMap<String, Long>()      // package -> resume time
        val sessions = ArrayList<Map<String, Any>>()
        val events = usm.queryEvents(since, until)
        val event = UsageEvents.Event()
        while (events.getNextEvent(event)) {
            val pkg = event.packageName ?: continue
            when (event.eventType) {
                UsageEvents.Event.ACTIVITY_RESUMED -> openSince[pkg] = event.timeStamp
                UsageEvents.Event.ACTIVITY_PAUSED -> {
                    val start = openSince.remove(pkg) ?: continue
                    val end = event.timeStamp
                    if (end > start) sessions.add(session(pkg, labelOf(pkg), start, end, false))
                }
            }
        }
        // Apps still in the foreground at window end: close at `until`.
        for ((pkg, start) in openSince) {
            if (until > start) sessions.add(session(pkg, labelOf(pkg), start, until, true))
        }

        sessions.sortBy { it["start"] as Long }

        // Per-app rollup.
        val byApp = sessions
            .groupBy { it["package"] as String }
            .map { (pkg, group) ->
                mapOf(
                    "package" to pkg,
                    "label" to (group.first()["label"] as String),
                    "totalMs" to group.sumOf { it["durationMs"] as Long },
                    "sessions" to group.size
                )
            }
            .sortedByDescending { it["totalMs"] as Long }

        val totalForegroundMs = sessions.sumOf { it["durationMs"] as Long }

        return ActionResult(
            true,
            "Usage stats for window",
            mapOf(
                "since" to since,
                "until" to until,
                "sessions" to sessions,
                "byApp" to byApp,
                "totalForegroundMs" to totalForegroundMs,
                "sessionCount" to sessions.size,
                "appCount" to byApp.size
            )
        )
    }

    private fun session(pkg: String, label: String, start: Long, end: Long, ongoing: Boolean) =
        mapOf(
            "package" to pkg,
            "label" to label,
            "start" to start,
            "end" to end,
            "durationMs" to (end - start),
            "ongoing" to ongoing
        )
}

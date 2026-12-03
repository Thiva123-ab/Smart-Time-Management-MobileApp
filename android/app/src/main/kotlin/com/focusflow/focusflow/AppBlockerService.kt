package com.focusflow.focusflow

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.Intent
import android.database.sqlite.SQLiteDatabase
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import androidx.core.app.NotificationCompat
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale

class AppBlockerService : java.lang.Runnable, Service() {

    private val handler = Handler(Looper.getMainLooper())
    private var isRunning = false
    private val checkIntervalMs = 800L

    companion object {
        const val CHANNEL_ID = "focusflow_blocker_channel"
        const val NOTIFICATION_ID = 1001
        const val PREFS_NAME = "focusflow_limits"
        const val TASK_STATE_PREFS = "focusflow_task_state"
        const val KEY_TASK_RUNNING = "focus_task_running"
        const val KEY_TASK_NAME = "focus_task_name"

        private val FOCUS_BLOCKED_PACKAGES = setOf(
            "com.google.android.youtube",
            "com.google.android.youtube.tv",
            "com.google.android.apps.youtube.music",
            "app.revanced.android.youtube",
            "com.vanced.android.youtube",
            "com.facebook.katana",
            "com.facebook.lite",
            "com.instagram.android",
            "com.zhiliaoapp.musically",
            "com.ss.android.ugc.trill",
            "com.twitter.android",
            "com.x.android",
            "com.snapchat.android",
            "com.reddit.frontpage",
            "com.netflix.mediaclient",
            "tv.twitch.android.app"
        )

        fun startService(context: Context) {
            val intent = Intent(context, AppBlockerService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stopService(context: Context) {
            val intent = Intent(context, AppBlockerService::class.java)
            context.stopService(intent)
        }
    }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        startForeground(NOTIFICATION_ID, buildForegroundNotification())
        isRunning = true
        handler.post(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        return START_STICKY
    }

    override fun onDestroy() {
        isRunning = false
        handler.removeCallbacks(this)
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun run() {
        if (!isRunning) return

        try {
            checkCurrentForegroundApp()
        } catch (_: Exception) {}

        if (isRunning) {
            handler.postDelayed(this, checkIntervalMs)
        }
    }

    private fun checkCurrentForegroundApp() {
        val usageStatsManager = getSystemService(Context.USAGE_STATS_SERVICE) as? UsageStatsManager
            ?: return

        val now = System.currentTimeMillis()
        // Query events in recent 10 seconds to find latest foreground app
        val events = usageStatsManager.queryEvents(now - 10000, now) ?: return
        val event = UsageEvents.Event()
        var currentForegroundPackage: String? = null

        while (events.hasNextEvent()) {
            events.getNextEvent(event)
            if (event.eventType == UsageEvents.Event.ACTIVITY_RESUMED ||
                event.eventType == UsageEvents.Event.MOVE_TO_FOREGROUND) {
                currentForegroundPackage = event.packageName
            }
        }

        if (currentForegroundPackage == null ||
            currentForegroundPackage == packageName ||
            currentForegroundPackage == "com.android.systemui" ||
            currentForegroundPackage == "android") {
            return
        }

        // 1. Check if a task is currently running (Focus session or scheduled TimeBlock)
        val activeTaskName = getRunningTaskName()
        if (activeTaskName != null && isDistractingAppDuringTask(currentForegroundPackage)) {
            val appName = getAppDisplayName(currentForegroundPackage)
            val lockIntent = Intent(this, BlockedAppActivity::class.java).apply {
                putExtra("blockedPackage", currentForegroundPackage)
                putExtra("blockedAppName", appName)
                putExtra("isTaskFocusBlock", true)
                putExtra("activeTaskName", activeTaskName)
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
            }
            startActivity(lockIntent)
            return
        }

        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

        // Check if temporary emergency pass is currently active for this package
        val tempUnlockExpiry = prefs.getLong("temp_unlock_$currentForegroundPackage", 0L)
        if (now < tempUnlockExpiry) {
            return
        }

        val limitMinutes = prefs.getInt(currentForegroundPackage, -1)

        if (limitMinutes > 0) {
            // Check today's total usage for this app strictly since 12:00 midnight
            val calendar = Calendar.getInstance().apply {
                set(Calendar.HOUR_OF_DAY, 0)
                set(Calendar.MINUTE, 0)
                set(Calendar.SECOND, 0)
                set(Calendar.MILLISECOND, 0)
            }
            val startOfDay = calendar.timeInMillis
            val appUsage = getTodayAppUsageMillis(usageStatsManager, currentForegroundPackage, startOfDay, now)
            val usedMinutes = (appUsage / 60000L).toInt()

            if (usedMinutes >= limitMinutes) {
                // Prevent opening / launch lock screen
                val appName = getAppDisplayName(currentForegroundPackage)

                val lockIntent = Intent(this, BlockedAppActivity::class.java).apply {
                    putExtra("blockedPackage", currentForegroundPackage)
                    putExtra("blockedAppName", appName)
                    putExtra("usedMinutes", usedMinutes)
                    putExtra("limitMinutes", limitMinutes)
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
                }
                startActivity(lockIntent)
            }
        }
    }

    private fun getAppDisplayName(pkg: String): String {
        return try {
            val appInfo = packageManager.getApplicationInfo(pkg, 0)
            packageManager.getApplicationLabel(appInfo).toString()
        } catch (_: Exception) {
            pkg
        }
    }

    private fun isDistractingAppDuringTask(pkg: String): Boolean {
        if (FOCUS_BLOCKED_PACKAGES.contains(pkg)) return true
        val lower = pkg.lowercase(Locale.ROOT)
        return lower.contains("youtube") ||
            lower.contains("facebook.katana") ||
            lower.contains("facebook.lite")
    }

    private fun getRunningTaskName(): String? {
        val taskPrefs = getSharedPreferences(TASK_STATE_PREFS, Context.MODE_PRIVATE)
        if (taskPrefs.getBoolean(KEY_TASK_RUNNING, false)) {
            val name = taskPrefs.getString(KEY_TASK_NAME, null)
            return if (!name.isNullOrBlank()) name else "Active Focus Session"
        }

        val dbFile = getDatabasePath("focusflow_flutter.db")
        if (!dbFile.exists()) return null

        var db: SQLiteDatabase? = null
        return try {
            val cal = Calendar.getInstance()
            val todayStr = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(cal.time)
            val currentMin = cal.get(Calendar.HOUR_OF_DAY) * 60 + cal.get(Calendar.MINUTE)

            db = SQLiteDatabase.openDatabase(dbFile.path, null, SQLiteDatabase.OPEN_READONLY)
            val cursor = db.rawQuery(
                "SELECT title, startTime, endTime FROM time_blocks WHERE date = ? AND isCompleted = 0",
                arrayOf(todayStr)
            )
            var matchedTitle: String? = null
            while (cursor.moveToNext()) {
                val title = cursor.getString(0) ?: ""
                val startStr = cursor.getString(1) ?: ""
                val endStr = cursor.getString(2) ?: ""
                val startMin = parseTimeToMinutes(startStr)
                var endMin = parseTimeToMinutes(endStr)
                if (endMin <= startMin) endMin += 24 * 60

                if (currentMin in startMin until endMin) {
                    matchedTitle = title.ifBlank { "Scheduled Task" }
                    break
                }
            }
            cursor.close()
            matchedTitle
        } catch (_: Exception) {
            null
        } finally {
            try {
                db?.close()
            } catch (_: Exception) {}
        }
    }

    private fun parseTimeToMinutes(timeStr: String): Int {
        return try {
            val clean = timeStr.replace(Regex("\\s+"), " ").trim()
            val match = Regex("^(\\d{1,2}):(\\d{2})(?:\\s*([APap][Mm]))?").find(clean)
            if (match != null) {
                var h = match.groupValues[1].toInt()
                val m = match.groupValues[2].toInt()
                val period = match.groupValues[3].uppercase(Locale.ROOT)
                if (period == "PM" && h < 12) h += 12
                if (period == "AM" && h == 12) h = 0
                h * 60 + m
            } else {
                0
            }
        } catch (_: Exception) {
            0
        }
    }

    private fun getTodayAppUsageMillis(usageStatsManager: UsageStatsManager, pkg: String, startOfDay: Long, now: Long): Long {
        return try {
            val events = usageStatsManager.queryEvents(startOfDay, now) ?: return 0L
            val event = UsageEvents.Event()
            var totalTime = 0L
            var lastResume: Long? = null
            var handledInitialExit = false
            var hasEvents = false

            while (events.hasNextEvent()) {
                events.getNextEvent(event)
                if (event.packageName == pkg) {
                    val time = event.timeStamp
                    when (event.eventType) {
                        UsageEvents.Event.ACTIVITY_RESUMED,
                        UsageEvents.Event.MOVE_TO_FOREGROUND -> {
                            hasEvents = true
                            handledInitialExit = true
                            lastResume = time
                        }
                        UsageEvents.Event.ACTIVITY_PAUSED,
                        UsageEvents.Event.MOVE_TO_BACKGROUND,
                        UsageEvents.Event.ACTIVITY_STOPPED -> {
                            hasEvents = true
                            if (lastResume != null) {
                                val s = Math.max(startOfDay, lastResume)
                                val e = Math.min(now, time)
                                if (e > s) {
                                    totalTime += (e - s)
                                }
                                lastResume = null
                            } else if (!handledInitialExit) {
                                handledInitialExit = true
                                val s = startOfDay
                                val e = Math.min(now, time)
                                if (e > s) {
                                    totalTime += (e - s)
                                }
                            }
                        }
                    }
                }
            }

            if (lastResume != null) {
                val s = Math.max(startOfDay, lastResume)
                if (now > s) {
                    totalTime += (now - s)
                }
            }

            // Fallback only if queryEvents yielded zero events for this pkg
            if (!hasEvents) {
                val stats = usageStatsManager.queryUsageStats(UsageStatsManager.INTERVAL_DAILY, startOfDay, now)
                val targetStat = stats?.firstOrNull { it.packageName == pkg && it.lastTimeStamp >= startOfDay }
                if (targetStat != null && targetStat.totalTimeInForeground > 0) {
                    totalTime = targetStat.totalTimeInForeground
                }
            }

            val maxPossible = Math.max(0L, now - startOfDay)
            totalTime.coerceIn(0L, maxPossible)
        } catch (_: Exception) {
            0L
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "FocusFlow App Blocker",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Monitors app usage and enforces daily app limits"
                setShowBadge(false)
            }
            val manager = getSystemService(NotificationManager::class.java)
            manager?.createNotificationChannel(channel)
        }
    }

    private fun buildForegroundNotification(): Notification {
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("FocusFlow App Guard Active")
            .setContentText("Enforcing your daily app usage limits")
            .setSmallIcon(android.R.drawable.ic_lock_lock)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setOngoing(true)
            .build()
    }
}

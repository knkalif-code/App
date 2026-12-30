package com.knkalif.frenchlearn

import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class BubbleAlarmReceiver : BroadcastReceiver() {

    companion object {
        const val ACTION_SHOW_BUBBLE = "com.knkalif.frenchlearn.ACTION_SHOW_BUBBLE"

        fun saveDebug(context: Context, msg: String) {
            try {
                val ts = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
                context.getSharedPreferences("fl_prefs", Context.MODE_PRIVATE)
                    .edit()
                    .putString("last_alarm_debug", "[$ts] $msg")
                    .apply()
            } catch (e: Exception) { android.util.Log.w("TalqAlarm", e.message ?: "error") }
        }

        fun getDebug(context: Context): String {
            return try {
                context.getSharedPreferences("fl_prefs", Context.MODE_PRIVATE)
                    .getString("last_alarm_debug", "لا يوجد سجل بعد") ?: "لا يوجد سجل بعد"
            } catch (_: Exception) { "لا يوجد سجل بعد" }
        }

        fun scheduleNext(context: Context) {
            val policy = ActiveHoursPolicy(context)
            val triggerAt = policy.computeNextTriggerMillis()
            scheduleAt(context, triggerAt)
        }

        fun scheduleAt(context: Context, triggerAt: Long) {
            val policy = ActiveHoursPolicy(context)
            val safeTrigger = triggerAt.coerceAtLeast(System.currentTimeMillis() + 5000L)
            policy.saveNextTriggerMillis(safeTrigger)

            val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
            val intent = Intent(context, BubbleAlarmReceiver::class.java).apply {
                action = ACTION_SHOW_BUBBLE
            }
            val pi = PendingIntent.getBroadcast(
                context,
                3001,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )

            val tFmt = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date(safeTrigger))
            var method = "none"
            try {
                val showPi = PendingIntent.getActivity(
                    context, 3002,
                    Intent(context, MainActivity::class.java),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                    val canExact = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) am.canScheduleExactAlarms() else true
                    if (canExact) {
                        am.setAlarmClock(AlarmManager.AlarmClockInfo(safeTrigger, showPi), pi)
                        method = "AlarmClock"
                    } else {
                        am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, safeTrigger, pi)
                        method = "ExactIdle"
                    }
                } else {
                    am.setExact(AlarmManager.RTC_WAKEUP, safeTrigger, pi)
                    method = "Exact"
                }
            } catch (e: Exception) {
                try {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                        am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, safeTrigger, pi)
                        method = "AllowIdle"
                    } else {
                        am.set(AlarmManager.RTC_WAKEUP, safeTrigger, pi)
                        method = "Basic"
                    }
                } catch (e2: Exception) {
                    method = "ERR:${e2.javaClass.simpleName}"
                }
            }
            saveDebug(context, "مجدول: $tFmt ($method)")
        }
    }

    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: ""
        if (action == Intent.ACTION_BOOT_COMPLETED ||
            action == Intent.ACTION_MY_PACKAGE_REPLACED ||
            action == Intent.ACTION_TIME_CHANGED ||
            action == Intent.ACTION_TIMEZONE_CHANGED ||
            action == "android.app.action.SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED"
        ) {
            saveDebug(context, "إعادة جدولة: $action")
            scheduleNext(context)
            return
        }

        val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
        val wl = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "talq:bubble_alarm")
        try { wl.acquire(15_000L) } catch (e: Exception) { android.util.Log.w("TalqAlarm", e.message ?: "error") }

        try {
            val policy = ActiveHoursPolicy(context)
            val wasOverride = policy.getNextOverrideMillis() > 0L
            if (wasOverride) policy.clearNextOverride()

            val activeNow = wasOverride || policy.isWithinActiveHours()
            if (!activeNow) {
                saveDebug(context, "انطلق خارج الساعات النشطة")
                scheduleNext(context)
                return
            }

            val count = if (wasOverride) 1 else policy.wordsPerHourTick(policy.dailyGoal()).coerceAtLeast(1)
            val repo = WordQueueRepository(context)
            repo.purgeLegacyFakeCards()
            val queueSize = repo.dequeueNextBatch(count)
            if (queueSize == 0) {
                saveDebug(context, "انطلق لكن قائمة اليوم غير مزامَنة بعد")
                scheduleNext(context)
                return
            }

            val hasOverlay = Settings.canDrawOverlays(context)
            var launched = false
            var launchErr = ""
            if (hasOverlay) {
                try {
                    val svcIntent = Intent(context, FloatingCardService::class.java).apply {
                        putExtra("from_alarm", true)
                    }
                    ContextCompat.startForegroundService(context, svcIntent)
                    launched = true
                } catch (e: Exception) {
                    launchErr = "${e.javaClass.simpleName}: ${e.message ?: ""}".take(60)
                }
            }

            if (!launched) {
                val first = repo.getPendingQueue().optJSONObject(0)
                val fr = first?.optString("fr", "Talq") ?: "Talq"
                val ar = first?.optString("ar", "") ?: ""
                showFallbackNotification(context, queueSize, fr, ar)
            }

            saveDebug(context, "انطلق | كلمات:$queueSize | overlay:$hasOverlay | فتح:$launched ${if (launchErr.isNotEmpty()) "| $launchErr" else ""}")
            scheduleNext(context)
        } catch (e: Exception) {
            saveDebug(context, "خطأ: ${e.javaClass.simpleName} ${e.message ?: ""}".take(80))
        } finally {
            try { if (wl.isHeld) wl.release() } catch (e: Exception) { android.util.Log.w("TalqAlarm", e.message ?: "error") }
        }
    }

    private fun showFallbackNotification(context: Context, count: Int, fr: String, ar: String) {
        try {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val channelId = "fl_hourly_words"
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val ch = NotificationChannel(channelId, "بطاقات الكلمات", NotificationManager.IMPORTANCE_HIGH)
                nm.createNotificationChannel(ch)
            }
            val openIntent = Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                putExtra("open_bubble_now", true)
            }
            val pi = PendingIntent.getActivity(
                context, 3003, openIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val title = if (count > 1) "$fr  (+$count متراكمة)" else fr
            val notif = NotificationCompat.Builder(context, channelId)
                .setSmallIcon(R.mipmap.ic_launcher)
                .setContentTitle(title)
                .setContentText(ar)
                .setContentIntent(pi)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setAutoCancel(true)
                .build()
            nm.notify(2001, notif)
        } catch (e: Exception) { android.util.Log.w("TalqAlarm", e.message ?: "error") }
    }
}

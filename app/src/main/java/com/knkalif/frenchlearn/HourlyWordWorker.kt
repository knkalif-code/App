package com.knkalif.frenchlearn

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.provider.Settings
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.work.Worker
import androidx.work.WorkerParameters

class HourlyWordWorker(ctx: Context, params: WorkerParameters) : Worker(ctx, params) {

    override fun doWork(): Result {
        BubbleAlarmReceiver.scheduleNext(applicationContext)
        val policy = ActiveHoursPolicy(applicationContext)
        if (!policy.isWithinActiveHours()) return Result.success()

        val repo = WordQueueRepository(applicationContext)
        val queueSize = repo.dequeueNextBatch(policy.wordsPerHourTick(20))
        if (queueSize == 0) return Result.success()

        if (Settings.canDrawOverlays(applicationContext)) {
            try {
                ContextCompat.startForegroundService(
                    applicationContext,
                    Intent(applicationContext, FloatingCardService::class.java)
                )
                return Result.success()
            } catch (e: Exception) { android.util.Log.w("TalqWorker", e.message ?: "error") }
        }

        val first = repo.getPendingQueue().optJSONObject(0)
        val fr = first?.optString("fr", "Talq") ?: "Talq"
        val ar = first?.optString("ar", "") ?: ""
        showFallbackNotification(queueSize, fr, ar)
        return Result.success()
    }

    private fun showFallbackNotification(count: Int, fr: String, ar: String) {
        val nm = applicationContext.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channelId = "fl_hourly_words"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(channelId, "بطاقات الكلمات", NotificationManager.IMPORTANCE_HIGH)
            nm.createNotificationChannel(ch)
        }
        val openIntent = Intent(applicationContext, MainActivity::class.java)
        val pi = PendingIntent.getActivity(
            applicationContext, 10, openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val title = if (count > 1) "$fr  (+$count متراكمة)" else fr
        val notif = NotificationCompat.Builder(applicationContext, channelId)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle(title)
            .setContentText(ar)
            .setContentIntent(pi)
            .setAutoCancel(true)
            .build()
        nm.notify(2001, notif)
    }
}

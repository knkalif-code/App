package com.knkalif.frenchlearn

import android.content.Context
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

class ActiveHoursPolicy(ctx: Context) {
    private val prefs = ctx.getSharedPreferences("fl_prefs", Context.MODE_PRIVATE)

    fun setWindow(startHour: Int, endHour: Int) {
        prefs.edit()
            .putInt("notif_start_hour", startHour.coerceIn(0, 23))
            .putInt("notif_end_hour", endHour.coerceIn(0, 23))
            .apply()
    }

    fun saveConfigJson(json: String) {
        try {
            val obj = JSONObject(json)
            val sh = obj.optInt("startHour", 9).coerceIn(0, 23)
            val eh = obj.optInt("endHour", 22).coerceIn(0, 23)
            val goal = obj.optInt("dailyGoal", 20).coerceIn(1, 50)
            val m = obj.optString("morning", "balanced")
            val a = obj.optString("afternoon", "balanced")
            val e = obj.optString("evening", "light")
            val hourlyObj = obj.optJSONObject("hourlyModes")
            val editor = prefs.edit()
                .putInt("notif_start_hour", sh)
                .putInt("notif_end_hour", eh)
                .putInt("notif_daily_goal", goal)
                .putString("sched_morning", m)
                .putString("sched_afternoon", a)
                .putString("sched_evening", e)
            if (hourlyObj != null) {
                editor.putString("sched_hourly_json", hourlyObj.toString())
            }
            if (obj.has("customIntervalMin")) {
                editor.putInt("sched_custom_interval_min", obj.optInt("customIntervalMin", 0).coerceIn(0, 720))
            }
            editor.apply()
        } catch (e: Exception) { android.util.Log.w("TalqPolicy", e.message ?: "error") }
    }

    fun startHour(): Int = prefs.getInt("notif_start_hour", 9)
    fun endHour(): Int = prefs.getInt("notif_end_hour", 22)
    fun dailyGoal(): Int = prefs.getInt("notif_daily_goal", 20)

    fun completedTodayCount(): Int {
        val today = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
        val savedDay = prefs.getString("daily_completed_date", "") ?: ""
        return if (savedDay == today) prefs.getInt("daily_completed_count", 0) else 0
    }

    fun remainingWordsToday(): Int {
        return (dailyGoal() - completedTodayCount()).coerceAtLeast(1)
    }

    fun modeForHour(hour: Int): String {
        val hourlyRaw = prefs.getString("sched_hourly_json", "{}") ?: "{}"
        try {
            val obj = JSONObject(hourlyRaw)
            val key = hour.toString()
            if (obj.has(key)) {
                val v = obj.optString(key, "")
                if (v == "off" || v == "light" || v == "balanced" || v == "intense") return v
            }
        } catch (e: Exception) { android.util.Log.w("TalqPolicy", e.message ?: "error") }
        return when (hour) {
            in 6..11 -> prefs.getString("sched_morning", "balanced") ?: "balanced"
            in 12..17 -> prefs.getString("sched_afternoon", "balanced") ?: "balanced"
            in 18..23 -> prefs.getString("sched_evening", "light") ?: "light"
            else -> "off"
        }
    }

    private fun isHourInWindow(hour: Int): Boolean {
        val s = startHour()
        val e = endHour()
        return if (s <= e) hour in s..e else (hour >= s || hour <= e)
    }

    fun isWithinActiveHours(hour: Int = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)): Boolean {
        return isHourInWindow(hour) && modeForHour(hour) != "off"
    }

    fun wordsPerHourTick(defaultTotal: Int = 20): Int {
        val h = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
        return when (modeForHour(h)) {
            "off" -> 0
            "light" -> 1
            "balanced" -> 1
            "intense" -> 2
            else -> 1
        }
    }

    private fun remainingActiveMinutesToday(fromMillis: Long): Int {
        val cal = Calendar.getInstance().apply { timeInMillis = fromMillis }
        val curH = cal.get(Calendar.HOUR_OF_DAY)
        val curM = cal.get(Calendar.MINUTE)
        val s = startHour()
        val e = endHour()
        var total = 0
        if (s <= e) {
            for (h in curH..e) {
                if (!isHourInWindow(h) || modeForHour(h) == "off") continue
                total += if (h == curH) (60 - curM).coerceAtLeast(1) else 60
            }
        } else {
            // Overnight window (e.g. 20:00 -> 02:00)
            for (step in 0..23) {
                val h = (curH + step) % 24
                if (!isHourInWindow(h) || modeForHour(h) == "off") continue
                total += if (step == 0) (60 - curM).coerceAtLeast(1) else 60
                if (h == e) break
            }
        }
        return total.coerceAtLeast(15)
    }

    fun customIntervalMin(): Int = prefs.getInt("sched_custom_interval_min", 0).coerceIn(0, 720)

    fun setCustomIntervalMin(minutes: Int) {
        prefs.edit().putInt("sched_custom_interval_min", minutes.coerceIn(0, 720)).apply()
    }

    fun setNextOverrideMillis(ms: Long) {
        prefs.edit().putLong("next_override_ms", ms).apply()
    }

    fun clearNextOverride() {
        prefs.edit().remove("next_override_ms").apply()
    }

    fun getNextOverrideMillis(): Long = prefs.getLong("next_override_ms", 0L)

    fun computeDynamicIntervalMinutes(fromMillis: Long = System.currentTimeMillis()): Int {
        val custom = customIntervalMin()
        if (custom > 0) return custom
        val remMin = remainingActiveMinutesToday(fromMillis)
        val remWords = remainingWordsToday()
        val baseInterval = (remMin.toDouble() / remWords.toDouble())
        val curH = Calendar.getInstance().apply { timeInMillis = fromMillis }.get(Calendar.HOUR_OF_DAY)
        val factor = when (modeForHour(curH)) {
            "intense" -> 0.65
            "balanced" -> 1.0
            "light" -> 1.55
            else -> 1.0
        }
        return (baseInterval * factor).toInt().coerceIn(5, 180)
    }

    fun computeNextTriggerMillis(fromMillis: Long = System.currentTimeMillis()): Long {
        val ov = getNextOverrideMillis()
        if (ov > fromMillis + 5000L) {
            return ov
        }
        val intervalMin = computeDynamicIntervalMinutes(fromMillis)
        val custom = customIntervalMin()
        val cal = Calendar.getInstance().apply {
            timeInMillis = fromMillis
            add(Calendar.MINUTE, intervalMin)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }
        // If user chose an explicit interval, honor it across active hours (still avoiding 'off' sleep hours)
        for (i in 0 until 48) {
            val h = cal.get(Calendar.HOUR_OF_DAY)
            if (isHourInWindow(h) && modeForHour(h) != "off") {
                return cal.timeInMillis
            }
            if (custom > 0 && isHourInWindow(h)) {
                return cal.timeInMillis
            }
            cal.add(Calendar.HOUR_OF_DAY, 1)
            cal.set(Calendar.MINUTE, 0)
        }
        return fromMillis + intervalMin.toLong() * 60L * 1000L
    }

    fun saveNextTriggerMillis(ms: Long) {
        prefs.edit().putLong("next_bubble_ms", ms).apply()
    }

    fun getNextTriggerSummary(): String {
        val done = completedTodayCount()
        val goal = dailyGoal()
        if (done >= goal) {
            return "تم إتمام هدف اليوم ($done/$goal)"
        }
        val ms = prefs.getLong("next_bubble_ms", 0L)
        if (ms <= 0L) return "غير مجدول بعد"
        val fmt = SimpleDateFormat("HH:mm", Locale.getDefault())
        val intv = computeDynamicIntervalMinutes()
        val rem = (goal - done).coerceAtLeast(0)
        return "القادمة: ${fmt.format(Date(ms))} • كل $intv د • متبقي $rem كلمة"
    }
}

package com.knkalif.frenchlearn

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

class WordQueueRepository(ctx: Context) {
    private val prefs = ctx.getSharedPreferences("fl_prefs", Context.MODE_PRIVATE)

    private fun todayKey(): String {
        return java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US).format(java.util.Date())
    }

    /** Clears yesterday's unfinished backlog & resets daily cursor/counter when a new day starts. */
    private fun rolloverIfNewDay() {
        val today = todayKey()
        val savedDay = prefs.getString("queue_day_key", "") ?: ""
        if (savedDay != today) {
            prefs.edit()
                .putString("queue_day_key", today)
                .putString("pending_word_queue", "[]")
                .putInt("word_cursor", 0)
                .putString("daily_completed_date", today)
                .putInt("daily_completed_count", 0)
                .apply()
        }
    }

    fun getDailyGoal(): Int {
        return prefs.getInt("daily_goal_count", 20).coerceIn(5, 100)
    }

    fun getTodayCompletedCount(): Int {
        rolloverIfNewDay()
        val today = todayKey()
        return if ((prefs.getString("daily_completed_date", "") ?: "") == today) {
            prefs.getInt("daily_completed_count", 0).coerceAtLeast(0)
        } else 0
    }

    fun getRemainingTodayCount(): Int {
        return (getDailyGoal() - getTodayCompletedCount()).coerceAtLeast(0)
    }

    /** Stores synced progress & goal from Web and trims pending queue to remaining daily budget. */
    fun saveDailyProgress(doneCount: Int, goalCount: Int) {
        rolloverIfNewDay()
        val safeGoal = goalCount.coerceIn(5, 100)
        val safeDone = doneCount.coerceAtLeast(0)
        val today = todayKey()
        prefs.edit()
            .putString("daily_completed_date", today)
            .putInt("daily_completed_count", safeDone)
            .putInt("daily_goal_count", safeGoal)
            .apply()
        trimPendingToLimit((safeGoal - safeDone).coerceAtLeast(0))
    }

    private fun trimPendingToLimit(maxItems: Int) {
        val q = getPendingQueue()
        if (maxItems <= 0) {
            if (q.length() > 0) savePendingQueue(JSONArray())
            return
        }
        if (q.length() > maxItems) {
            val trimmed = JSONArray()
            for (i in 0 until maxItems) trimmed.put(q.get(i))
            savePendingQueue(trimmed)
        }
    }

    fun saveDailyWords(json: String) {
        rolloverIfNewDay()
        prefs.edit().putString("daily_words_json", json).apply()
        purgeLegacyFakeCards()
        pruneCompletedFromPending(json)
        enrichPendingQueueFromDaily(json)
        trimPendingToLimit(getRemainingTodayCount())
    }

    private fun pruneCompletedFromPending(dailyJson: String) {
        try {
            val daily = JSONArray(dailyJson)
            val validIds = HashSet<String>()
            for (i in 0 until daily.length()) {
                val wid = daily.optJSONObject(i)?.optString("id", "") ?: ""
                if (wid.isNotEmpty()) validIds.add(wid)
            }
            val q = getPendingQueue()
            val next = JSONArray()
            var removed = false
            for (i in 0 until q.length()) {
                val obj = q.optJSONObject(i) ?: continue
                val wid = obj.optString("id", "")
                if (validIds.contains(wid)) {
                    next.put(obj)
                } else {
                    removed = true
                }
            }
            if (removed) savePendingQueue(next)
        } catch (e: Exception) { android.util.Log.w("TalqQueue", e.message ?: "error") }
    }

    fun purgeLegacyFakeCards() {
        try {
            val q = getPendingQueue()
            val clean = JSONArray()
            var removed = false
            for (i in 0 until q.length()) {
                val obj = q.optJSONObject(i) ?: continue
                val wid = obj.optString("id", "")
                if (wid == "fallback_merci" || wid == "test_1" || wid == "test_2") {
                    removed = true
                    continue
                }
                clean.put(obj)
            }
            if (removed) savePendingQueue(clean)
        } catch (e: Exception) { android.util.Log.w("TalqQueue", e.message ?: "error") }
    }

    private fun enrichPendingQueueFromDaily(dailyJson: String) {
        try {
            val daily = JSONArray(dailyJson)
            if (daily.length() == 0) return
            val map = HashMap<String, JSONObject>()
            for (i in 0 until daily.length()) {
                val obj = daily.optJSONObject(i) ?: continue
                val wid = obj.optString("id", "")
                if (wid.isNotEmpty()) map[wid] = obj
            }
            val queue = getPendingQueue()
            var changed = false
            for (i in 0 until queue.length()) {
                val cur = queue.optJSONObject(i) ?: continue
                val wid = cur.optString("id", "")
                val fresh = map[wid] ?: continue
                val curEx = cur.optJSONArray("examples")
                val freshEx = fresh.optJSONArray("examples")
                if ((curEx == null || curEx.length() == 0) && freshEx != null && freshEx.length() > 0) {
                    cur.put("examples", freshEx)
                    changed = true
                }
                if (cur.optString("en", "").isEmpty() && fresh.optString("en", "").isNotEmpty()) {
                    cur.put("en", fresh.optString("en", ""))
                    changed = true
                }
            }
            if (changed) savePendingQueue(queue)
        } catch (e: Exception) { android.util.Log.w("TalqQueue", e.message ?: "error") }
    }

    fun getDailyWords(): JSONArray {
        val raw = prefs.getString("daily_words_json", "[]") ?: "[]"
        return try { JSONArray(raw) } catch (_: Exception) { JSONArray() }
    }

    fun getPendingQueue(): JSONArray {
        rolloverIfNewDay()
        val raw = prefs.getString("pending_word_queue", "[]") ?: "[]"
        return try { JSONArray(raw) } catch (_: Exception) { JSONArray() }
    }

    fun savePendingQueue(q: JSONArray) {
        prefs.edit().putString("pending_word_queue", q.toString()).apply()
    }

    fun enqueueUnique(items: List<JSONObject>) {
        val queue = getPendingQueue()
        val seen = HashMap<String, Int>()
        for (i in 0 until queue.length()) {
            val wid = queue.optJSONObject(i)?.optString("id", "") ?: ""
            if (wid.isNotEmpty()) seen[wid] = i
        }
        for (item in items) {
            val wid = item.optString("id", "")
            if (wid.isEmpty()) continue
            val existingIdx = seen[wid]
            if (existingIdx == null) {
                queue.put(item)
                seen[wid] = queue.length() - 1
            } else {
                val cur = queue.optJSONObject(existingIdx)
                val freshEx = item.optJSONArray("examples")
                if (cur != null && (cur.optJSONArray("examples") == null || cur.optJSONArray("examples")!!.length() == 0)
                    && freshEx != null && freshEx.length() > 0
                ) {
                    cur.put("examples", freshEx)
                }
            }
        }
        savePendingQueue(queue)
    }

    fun dequeueNextBatch(batchCount: Int): Int {
        rolloverIfNewDay()
        val remaining = getRemainingTodayCount()
        if (remaining <= 0) {
            savePendingQueue(JSONArray())
            return 0
        }
        val daily = getDailyWords()
        if (daily.length() == 0) return getPendingQueue().length()

        val queue = getPendingQueue()
        if (queue.length() >= remaining) {
            trimPendingToLimit(remaining)
            return remaining
        }
        val seen = HashSet<String>()
        for (i in 0 until queue.length()) {
            seen.add(queue.optJSONObject(i)?.optString("id", "") ?: "")
        }

        val maxToAdd = minOf(batchCount, remaining - queue.length())
        var cursor = prefs.getInt("word_cursor", 0)
        var added = 0
        var checked = 0
        while (added < maxToAdd && checked < daily.length()) {
            val idx = cursor % daily.length()
            val item = daily.optJSONObject(idx)
            cursor++
            checked++
            if (item != null) {
                val wid = item.optString("id", "")
                if (wid.isNotEmpty() && !seen.contains(wid)) {
                    queue.put(item)
                    seen.add(wid)
                    added++
                }
            }
        }
        prefs.edit()
            .putInt("word_cursor", cursor % daily.length())
            .putString("pending_word_queue", queue.toString())
            .apply()
        return queue.length()
    }

    fun markFirstCompleted(): Int {
        rolloverIfNewDay()
        val q = getPendingQueue()
        if (q.length() == 0) return 0
        val first = q.optJSONObject(0)
        val wid = first?.optString("id", "") ?: ""
        if (wid.isNotEmpty()) {
            val doneRaw = prefs.getString("completed_word_ids", "[]") ?: "[]"
            val doneArr = try { JSONArray(doneRaw) } catch (_: Exception) { JSONArray() }
            doneArr.put(wid)
            val today = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US).format(java.util.Date())
            val prevDay = prefs.getString("daily_completed_date", "") ?: ""
            val prevCnt = if (prevDay == today) prefs.getInt("daily_completed_count", 0) else 0
            prefs.edit()
                .putString("completed_word_ids", doneArr.toString())
                .putString("daily_completed_date", today)
                .putInt("daily_completed_count", prevCnt + 1)
                .apply()
        }
        val nextQ = JSONArray()
        for (i in 1 until q.length()) nextQ.put(q.get(i))
        savePendingQueue(nextQ)
        if (getRemainingTodayCount() <= 0) {
            savePendingQueue(JSONArray())
            return 0
        }
        trimPendingToLimit(getRemainingTodayCount())
        return getPendingQueue().length()
    }

    fun drainCompletedIds(): List<String> {
        val doneRaw = prefs.getString("completed_word_ids", "[]") ?: "[]"
        val arr = try { JSONArray(doneRaw) } catch (_: Exception) { JSONArray() }
        val out = ArrayList<String>()
        for (i in 0 until arr.length()) {
            val id = arr.optString(i, "")
            if (id.isNotEmpty()) out.add(id)
        }
        if (out.isNotEmpty()) prefs.edit().putString("completed_word_ids", "[]").apply()
        return out
    }
}

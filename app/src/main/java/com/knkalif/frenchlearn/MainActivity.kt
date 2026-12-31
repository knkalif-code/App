package com.knkalif.frenchlearn

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.PermissionRequest
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private lateinit var queueRepo: WordQueueRepository
    private lateinit var hoursPolicy: ActiveHoursPolicy
    private val appUrl = "https://knkalif-code.github.io/French-learn-/"
    private var pendingWebPermissionRequest: PermissionRequest? = null
    private var webReady: Boolean = false
    private var filePathCallback: ValueCallback<Array<Uri>>? = null
    private val fileChooserRequestCode = 103

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        queueRepo = WordQueueRepository(this)
        hoursPolicy = ActiveHoursPolicy(this)

        webView = WebView(this)
        setContentView(webView)

        val cm = CookieManager.getInstance()
        cm.setAcceptCookie(true)
        cm.setAcceptThirdPartyCookies(webView, true)

        val ws = webView.settings
        ws.javaScriptEnabled = true
        ws.domStorageEnabled = true
        ws.databaseEnabled = true
        ws.mediaPlaybackRequiresUserGesture = false
        ws.cacheMode = WebSettings.LOAD_DEFAULT

        webView.webChromeClient = object : WebChromeClient() {
            override fun onPermissionRequest(request: PermissionRequest?) {
                if (request == null) return
                val wantsAudio = request.resources.contains(PermissionRequest.RESOURCE_AUDIO_CAPTURE)
                if (wantsAudio && ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                    pendingWebPermissionRequest = request
                    ActivityCompat.requestPermissions(this@MainActivity, arrayOf(Manifest.permission.RECORD_AUDIO), 102)
                } else {
                    try { request.grant(request.resources) } catch (e: Exception) { android.util.Log.w("TalqMain", e.message ?: "error") }
                }
            }

            override fun onShowFileChooser(
                webView: WebView?,
                callback: ValueCallback<Array<Uri>>?,
                params: FileChooserParams?
            ): Boolean {
                try { filePathCallback?.onReceiveValue(null) } catch (e: Exception) { android.util.Log.w("TalqMain", e.message ?: "error") }
                filePathCallback = callback
                return try {
                    val intent = Intent(Intent.ACTION_GET_CONTENT).apply {
                        addCategory(Intent.CATEGORY_OPENABLE)
                        type = "image/*"
                    }
                    startActivityForResult(Intent.createChooser(intent, "اختر صورة"), fileChooserRequestCode)
                    true
                } catch (_: Exception) {
                    filePathCallback = null
                    false
                }
            }
        }

        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val url = request?.url?.toString() ?: return false
                if (url.startsWith("https://knkalif-code.github.io/")) return false
                return try {
                    startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
                    true
                } catch (_: Exception) {
                    false
                }
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                webReady = true
                notifyBubbleForeground(true)
        syncCompletedFromBubble()
                handleOAuthIntent(intent)
            }
        }

        webView.addJavascriptInterface(AppBridge(this, queueRepo, hoursPolicy), "AndroidBridge")
        webView.loadUrl(appUrl)

        requestInitialPermissions()
        BubbleAlarmReceiver.scheduleNext(this)
        scheduleHourlyWordNotifications()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 102) {
            val req = pendingWebPermissionRequest
            pendingWebPermissionRequest = null
            if (req != null) {
                if (grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                    try { req.grant(req.resources) } catch (e: Exception) { android.util.Log.w("TalqMain", e.message ?: "error") }
                } else {
                    try { req.deny() } catch (e: Exception) { android.util.Log.w("TalqMain", e.message ?: "error") }
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleOAuthIntent(intent)
        if (intent.getBooleanExtra("open_bubble_now", false) && Settings.canDrawOverlays(this)) {
            try { ContextCompat.startForegroundService(this, Intent(this, FloatingCardService::class.java)) } catch (e: Exception) { android.util.Log.w("TalqMain", e.message ?: "error") }
        }
    }

    private fun handleOAuthIntent(intent: Intent?) {
        val creds = OAuthBridge.extractCredentials(intent) ?: return
        val idTokJs = JSONObject.quote(creds.first)
        val accTokJs = JSONObject.quote(creds.second)
        webView.evaluateJavascript("window.dftCompleteGoogleBridge && window.dftCompleteGoogleBridge($idTokJs, $accTokJs);", null)
        intent?.data = null
    }

    private fun notifyBubbleForeground(inForeground: Boolean) {
        try {
            val i = Intent(this, FloatingCardService::class.java).apply {
                action = FloatingCardService.ACTION_SET_FOREGROUND
                putExtra(FloatingCardService.EXTRA_FOREGROUND, inForeground)
            }
            if (!inForeground) {
                val repo = WordQueueRepository(this)
                if (repo.getPendingQueue().length() == 0) return
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(i) else startService(i)
            } else {
                startService(i)
            }
        } catch (e: Exception) {
            android.util.Log.w("TalqMain", "bubble fg notify: ${e.message}")
        }
    }

    override fun onPause() {
        notifyBubbleForeground(false)
        super.onPause()
    }

    override fun onResume() {
        super.onResume()
        syncCompletedFromBubble()
        try {
            webView.evaluateJavascript("window.dispatchEvent(new Event('focus'));", null)
        } catch (e: Exception) { android.util.Log.w("TalqMain", e.message ?: "error") }
    }

    private fun syncCompletedFromBubble() {
        if (!webReady) return
        try {
            val ids = queueRepo.drainCompletedIds()
            for (wid in ids) {
                val safeJs = JSONObject.quote(wid)
                webView.evaluateJavascript("window.v45MasterPopupById && window.v45MasterPopupById($safeJs);", null)
            }
        } catch (e: Exception) {
            android.util.Log.w("TalqMain", "syncCompletedFromBubble failed", e)
        }
    }

    private fun requestInitialPermissions() {
        try {
            val perms = mutableListOf<String>()
            if (Build.VERSION.SDK_INT >= 33 &&
                ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
            ) {
                perms.add(Manifest.permission.POST_NOTIFICATIONS)
            }
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                perms.add(Manifest.permission.RECORD_AUDIO)
            }
            if (perms.isNotEmpty()) {
                ActivityCompat.requestPermissions(this, perms.toTypedArray(), 101)
            }
        } catch (e: Exception) { android.util.Log.w("TalqMain", e.message ?: "error") }
    }

    private fun scheduleHourlyWordNotifications() {
        try {
            val req = PeriodicWorkRequestBuilder<HourlyWordWorker>(1, TimeUnit.HOURS).build()
            WorkManager.getInstance(this).enqueueUniquePeriodicWork(
                "french_learn_hourly_word",
                ExistingPeriodicWorkPolicy.KEEP,
                req
            )
        } catch (e: Exception) { android.util.Log.w("TalqMain", e.message ?: "error") }
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (webView.canGoBack()) webView.goBack() else super.onBackPressed()
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == fileChooserRequestCode) {
            val cb = filePathCallback ?: return
            filePathCallback = null
            if (resultCode == RESULT_OK && data != null) {
                val clip = data.clipData
                val results: Array<Uri>? = when {
                    data.data != null -> arrayOf(data.data!!)
                    clip != null && clip.itemCount > 0 -> Array(clip.itemCount) { i -> clip.getItemAt(i).uri }
                    else -> null
                }
                cb.onReceiveValue(results)
            } else {
                cb.onReceiveValue(null)
            }
        }
    }

    class AppBridge(
        private val ctx: Context,
        private val repo: WordQueueRepository,
        private val policy: ActiveHoursPolicy
    ) {
        @JavascriptInterface
        fun saveDailyWords(json: String) {
            repo.saveDailyWords(json)
            BubbleAlarmReceiver.scheduleNext(ctx)
        }

        @JavascriptInterface
        fun syncDailyProgress(doneCount: Int, goalCount: Int) {
            val today = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US).format(java.util.Date())
            ctx.getSharedPreferences("fl_prefs", Context.MODE_PRIVATE).edit()
                .putString("daily_completed_date", today)
                .putInt("daily_completed_count", doneCount.coerceAtLeast(0))
                .putInt("notif_daily_goal", goalCount.coerceIn(1, 50))
                .apply()
            BubbleAlarmReceiver.scheduleNext(ctx)
        }

        @JavascriptInterface
        fun setNotifWindow(startHour: Int, endHour: Int) {
            policy.setWindow(startHour, endHour)
            BubbleAlarmReceiver.scheduleNext(ctx)
        }

        @JavascriptInterface
        fun saveScheduleConfig(json: String) {
            policy.saveConfigJson(json)
            BubbleAlarmReceiver.scheduleNext(ctx)
        }

        @JavascriptInterface
        fun getNextBubbleInfo(): String = policy.getNextTriggerSummary()

        @JavascriptInterface
        fun getLastAlarmDebug(): String = BubbleAlarmReceiver.getDebug(ctx)

        @JavascriptInterface
        fun setCustomIntervalMinutes(minutes: Int) {
            policy.setCustomIntervalMin(minutes)
            policy.clearNextOverride()
            BubbleAlarmReceiver.scheduleNext(ctx)
        }

        @JavascriptInterface
        fun getCustomIntervalMinutes(): Int = policy.customIntervalMin()

        @JavascriptInterface
        fun setNextBubbleDelayMinutes(minutes: Int) {
            val safeMin = minutes.coerceIn(1, 720)
            val triggerAt = System.currentTimeMillis() + safeMin.toLong() * 60L * 1000L
            policy.setNextOverrideMillis(triggerAt)
            BubbleAlarmReceiver.scheduleAt(ctx, triggerAt)
        }

        @JavascriptInterface
        fun setNextBubbleExactTime(hour: Int, minute: Int) {
            val cal = java.util.Calendar.getInstance().apply {
                set(java.util.Calendar.HOUR_OF_DAY, hour.coerceIn(0, 23))
                set(java.util.Calendar.MINUTE, minute.coerceIn(0, 59))
                set(java.util.Calendar.SECOND, 0)
                set(java.util.Calendar.MILLISECOND, 0)
            }
            if (cal.timeInMillis <= System.currentTimeMillis() + 5000L) {
                cal.add(java.util.Calendar.DAY_OF_MONTH, 1)
            }
            policy.setNextOverrideMillis(cal.timeInMillis)
            BubbleAlarmReceiver.scheduleAt(ctx, cal.timeInMillis)
        }

        @JavascriptInterface
        fun hasExactAlarmPermission(): Boolean {
            return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val am = ctx.getSystemService(Context.ALARM_SERVICE) as android.app.AlarmManager
                am.canScheduleExactAlarms()
            } else true
        }

        @JavascriptInterface
        fun requestExactAlarmPermission() {
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    val intent = Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM).apply {
                        data = Uri.parse("package:${ctx.packageName}")
                        flags = Intent.FLAG_ACTIVITY_NEW_TASK
                    }
                    ctx.startActivity(intent)
                }
            } catch (e: Exception) { android.util.Log.w("TalqMain", e.message ?: "error") }
        }

        @JavascriptInterface
        fun setPreferredVoice(voice: String) {
            val clean = if (voice == "female") "female" else "male"
            ctx.getSharedPreferences("fl_prefs", Context.MODE_PRIVATE)
                .edit().putString("preferred_voice", clean).apply()
        }

        @JavascriptInterface
        fun getPreferredVoice(): String {
            return ctx.getSharedPreferences("fl_prefs", Context.MODE_PRIVATE)
                .getString("preferred_voice", "male") ?: "male"
        }

        @JavascriptInterface
        fun isBatteryUnrestricted(): Boolean {
            return try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    val pm = ctx.getSystemService(Context.POWER_SERVICE) as PowerManager
                    pm.isIgnoringBatteryOptimizations(ctx.packageName)
                } else {
                    true
                }
            } catch (_: Exception) {
                true
            }
        }

        @JavascriptInterface
        fun requestBatteryUnrestricted() {
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    val intent = Intent(
                        Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                        Uri.parse("package:${ctx.packageName}")
                    ).apply { flags = Intent.FLAG_ACTIVITY_NEW_TASK }
                    ctx.startActivity(intent)
                }
            } catch (e: Exception) { android.util.Log.w("TalqMain", e.message ?: "error") }
        }

        @JavascriptInterface
        fun hasOverlayPermission(): Boolean = Settings.canDrawOverlays(ctx)

        @JavascriptInterface
        fun openGoogleAuth() = OAuthBridge.launchGoogleAccountPicker(ctx)

        @JavascriptInterface
        fun requestOverlayPermission() {
            try {
                if (!Settings.canDrawOverlays(ctx)) {
                    val intent = Intent(
                        Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        Uri.parse("package:${ctx.packageName}")
                    ).apply { flags = Intent.FLAG_ACTIVITY_NEW_TASK }
                    ctx.startActivity(intent)
                }
            } catch (e: Exception) { android.util.Log.w("TalqMain", e.message ?: "error") }
        }

        @JavascriptInterface
        fun testBubble(jsonArrayStr: String) {
            try {
                val arr = JSONArray(jsonArrayStr)
                val list = ArrayList<JSONObject>()
                for (i in 0 until arr.length()) {
                    arr.optJSONObject(i)?.let { list.add(it) }
                }
                if (list.isNotEmpty()) repo.enqueueUnique(list)
                if (Settings.canDrawOverlays(ctx)) {
                    ContextCompat.startForegroundService(ctx, Intent(ctx, FloatingCardService::class.java))
                }
            } catch (e: Exception) { android.util.Log.w("TalqMain", e.message ?: "error") }
        }

        @JavascriptInterface
        fun openTestPopup(wordId: String) {
            try {
                if (Settings.canDrawOverlays(ctx)) {
                    ContextCompat.startForegroundService(ctx, Intent(ctx, FloatingCardService::class.java))
                }
            } catch (e: Exception) { android.util.Log.w("TalqMain", e.message ?: "error") }
        }

        @JavascriptInterface
        fun closePopup() {
            try { ctx.stopService(Intent(ctx, FloatingCardService::class.java)) } catch (e: Exception) { android.util.Log.w("TalqMain", e.message ?: "error") }
        }
    }
}

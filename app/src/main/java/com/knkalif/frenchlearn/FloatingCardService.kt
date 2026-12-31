package com.knkalif.frenchlearn

import android.Manifest
import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.speech.tts.TextToSpeech
import android.text.InputType
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.webkit.JavascriptInterface
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import org.json.JSONArray
import org.json.JSONObject
import java.text.Normalizer
import java.util.Locale

class NoSuggestWebView(context: Context) : WebView(context) {
    override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection? {
        val ic = super.onCreateInputConnection(outAttrs)
        outAttrs.inputType = outAttrs.inputType or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        outAttrs.imeOptions = outAttrs.imeOptions or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
        return ic
    }
}

class FloatingCardService : Service(), TextToSpeech.OnInitListener {

    private var windowManager: WindowManager? = null
    private var bubbleView: FrameLayout? = null
    private var bubbleBadge: TextView? = null
    private var cardBackdrop: FrameLayout? = null
    private var cardFrame: LinearLayout? = null
    private var cardBg: GradientDrawable? = null
    private var popupWebView: NoSuggestWebView? = null
    private var loadedWordId: String = ""
    private var isExpanded = false
    private var isAppInForeground = false

    private lateinit var repo: WordQueueRepository
    private val mainHandler = Handler(Looper.getMainLooper())
    private var tts: TextToSpeech? = null
    private var mediaPlayer: MediaPlayer? = null
    private var ttsReady = false

    private var speechRecognizer: SpeechRecognizer? = null
    private var activeSpeechTarget: String = ""
    private var isListening = false

    override fun onBind(intent: Intent?): IBinder? = null

    private fun ensureForeground() {
        try {
            val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
            val chId = "fl_bubble_fg"
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                if (nm.getNotificationChannel(chId) == null) {
                    val ch = NotificationChannel(chId, "الفقاعة العائمة", NotificationManager.IMPORTANCE_MIN)
                    ch.setShowBadge(false)
                    nm.createNotificationChannel(ch)
                }
            }
            val notif = NotificationCompat.Builder(this, chId)
                .setSmallIcon(R.mipmap.ic_launcher)
                .setContentTitle("طَلْق")
                .setContentText("الفقاعة العائمة نشطة")
                .setPriority(NotificationCompat.PRIORITY_MIN)
                .setSilent(true)
                .setOngoing(true)
                .build()
            if (Build.VERSION.SDK_INT >= 34) {
                // Always start with SPECIAL_USE only so Android 14+ never blocks background launches
                // with ForegroundServiceStartNotAllowedException for MICROPHONE type.
                startForeground(2002, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            } else {
                startForeground(2002, notif)
            }
        } catch (e: Exception) { android.util.Log.w("TalqFloat", e.message ?: "error") }
    }

    override fun onCreate() {
        super.onCreate()
        ensureForeground()
        repo = WordQueueRepository(this)
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        tts = TextToSpeech(this, this)
    }

    override fun onInit(status: Int) {
        if (status == TextToSpeech.SUCCESS) {
            tts?.language = Locale.FRANCE
            try {
                val bestVoice = tts?.voices
                    ?.filter { it.locale.language.equals("fr", ignoreCase = true) }
                    ?.sortedWith(
                        compareByDescending<android.speech.tts.Voice> {
                            it.name.contains("neural", ignoreCase = true) ||
                            it.name.contains("wavenet", ignoreCase = true) ||
                            it.name.contains("network", ignoreCase = true) ||
                            it.name.contains("enhanced", ignoreCase = true)
                        }.thenByDescending { it.quality }
                         .thenByDescending { it.locale.country.equals("FR", ignoreCase = true) }
                    )
                    ?.firstOrNull()
                if (bestVoice != null) tts?.voice = bestVoice
                tts?.setSpeechRate(0.92f)
            } catch (e: Exception) { android.util.Log.w("TalqFloat", e.message ?: "error") }
            ttsReady = true
        }
    }

    companion object {
        const val ACTION_SET_FOREGROUND = "com.knkalif.frenchlearn.ACTION_SET_FOREGROUND"
        const val EXTRA_FOREGROUND = "extra_foreground"
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        ensureForeground()
        if (intent?.action == ACTION_SET_FOREGROUND) {
            isAppInForeground = intent.getBooleanExtra(EXTRA_FOREGROUND, false)
            if (isAppInForeground) {
                isExpanded = false
                cardBackdrop?.visibility = View.GONE
                bubbleView?.visibility = View.GONE
                return START_STICKY
            }
        }
        if (isAppInForeground) {
            cardBackdrop?.visibility = View.GONE
            bubbleView?.visibility = View.GONE
            return START_STICKY
        }
        val q = repo.getPendingQueue()
        if (q.length() == 0) {
            stopSelf()
            return START_NOT_STICKY
        }
        ensureBubbleView(q.length())
        updateBubbleCount(q.length())
        if (isExpanded) {
            showCardKeepState()
        } else {
            showBubbleOnly()
        }
        return START_STICKY
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun overlayType(): Int {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        else
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
    }

    private fun setCardStroke(color: Int, widthDp: Int) {
        cardBg?.setStroke(dp(widthDp), color)
        cardFrame?.invalidate()
    }

    private fun flashCardStroke(color: Int) {
        setCardStroke(color, 2)
        mainHandler.postDelayed({ setCardStroke(Color.parseColor("#27272a"), 1) }, 1100)
    }

    private fun ensureBubbleView(count: Int) {
        if (bubbleView != null) return
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            overlayType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.END
            x = dp(16)
            y = dp(120)
        }

        val container = FrameLayout(this)
        val bubbleSize = dp(56)
        val bubble = FrameLayout(this).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.BLACK)
                setStroke(dp(2), Color.WHITE)
            }
            clipToOutline = true
            layoutParams = FrameLayout.LayoutParams(bubbleSize, bubbleSize).apply {
                topMargin = dp(6)
                marginEnd = dp(6)
            }
        }
        val icon = ImageView(this).apply {
            setImageResource(R.mipmap.ic_launcher)
            scaleType = ImageView.ScaleType.CENTER_CROP
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }
        bubble.addView(icon)
        container.addView(bubble)

        val badge = TextView(this).apply {
            text = count.toString()
            setTextColor(Color.BLACK)
            textSize = 11f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.WHITE)
                setStroke(dp(1), Color.BLACK)
            }
            val bSize = dp(22)
            layoutParams = FrameLayout.LayoutParams(bSize, bSize).apply {
                gravity = Gravity.TOP or Gravity.END
            }
        }
        bubbleBadge = badge
        container.addView(badge)

        var startX = 0; var startY = 0; var touchX = 0f; var touchY = 0f; var moved = false
        container.setOnTouchListener { _, ev ->
            when (ev.action) {
                MotionEvent.ACTION_DOWN -> {
                    startX = params.x; startY = params.y; touchX = ev.rawX; touchY = ev.rawY; moved = false; true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (touchX - ev.rawX).toInt()
                    val dy = (ev.rawY - touchY).toInt()
                    if (kotlin.math.abs(dx) > 8 || kotlin.math.abs(dy) > 8) moved = true
                    params.x = startX + dx; params.y = startY + dy
                    try { windowManager?.updateViewLayout(container, params) } catch (e: Exception) { android.util.Log.w("TalqFloat", e.message ?: "error") }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!moved) {
                        isExpanded = true
                        showCardKeepState()
                    }
                    true
                }
                else -> false
            }
        }

        windowManager?.addView(container, params)
        bubbleView = container
    }

    private fun updateBubbleCount(count: Int) {
        bubbleBadge?.text = count.toString()
    }

    @SuppressLint("SetJavaScriptEnabled", "ClickableViewAccessibility")
    private fun showCardKeepState() {
        val q = repo.getPendingQueue()
        if (q.length() == 0) {
            stopSelf()
            return
        }
        val first = q.optJSONObject(0) ?: JSONObject()
        val wid = first.optString("id", "")
        val count = q.length()
        updateBubbleCount(count)

        bubbleView?.visibility = View.GONE

        if (cardBackdrop == null) {
            val prefs = getSharedPreferences("fl_prefs", Context.MODE_PRIVATE)
            val screenW = resources.displayMetrics.widthPixels
            val screenH = resources.displayMetrics.heightPixels
            val maxCardW = minOf((screenW * 0.86).toInt(), dp(350))

            val backdropParams = WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                overlayType(),
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.LEFT
                @Suppress("DEPRECATION")
                softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
            }

            val backdrop = FrameLayout(this).apply {
                layoutDirection = View.LAYOUT_DIRECTION_LTR
                setBackgroundColor(Color.parseColor("#66000000"))
                setOnClickListener {
                    stopSpeechInternal(cancel = true)
                    minimizeKeepState()
                }
            }

            val bg = GradientDrawable().apply {
                cornerRadius = dp(24).toFloat()
                setColor(Color.BLACK)
                setStroke(dp(1), Color.parseColor("#27272a"))
            }
            cardBg = bg

            val savedX = prefs.getInt("card_pos_x", -1)
            val savedY = prefs.getInt("card_pos_y", -1)
            val defaultX = ((screenW - maxCardW) / 2).coerceAtLeast(0)
            val defaultY = (screenH * 0.22).toInt().coerceAtLeast(dp(40))
            val startLeft = if (savedX >= 0) savedX.coerceIn(0, (screenW - maxCardW).coerceAtLeast(0)) else defaultX
            val startTop = if (savedY >= 0) savedY.coerceIn(dp(24), (screenH - dp(220)).coerceAtLeast(dp(40))) else defaultY

            val frameLp = FrameLayout.LayoutParams(maxCardW, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                gravity = Gravity.TOP or Gravity.LEFT
                leftMargin = startLeft
                topMargin = startTop
            }

            val frame = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                background = bg
                clipToOutline = true
                isClickable = true
                layoutParams = frameLp
            }

            // Native top drag handle bar (free dragging anywhere + double-tap re-center)
            val handleBar = FrameLayout(this).apply {
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(22))
                setBackgroundColor(Color.BLACK)
            }
            val pill = View(this).apply {
                background = GradientDrawable().apply {
                    cornerRadius = dp(4).toFloat()
                    setColor(Color.parseColor("#3f3f46"))
                }
                layoutParams = FrameLayout.LayoutParams(dp(44), dp(4)).apply {
                    gravity = Gravity.CENTER
                    topMargin = dp(4)
                }
            }
            handleBar.addView(pill)

            var dStartLeft = 0; var dStartTop = 0; var dTouchX = 0f; var dTouchY = 0f
            var lastTapMs = 0L
            handleBar.setOnTouchListener { _, ev ->
                val lp = frame.layoutParams as FrameLayout.LayoutParams
                when (ev.action) {
                    MotionEvent.ACTION_DOWN -> {
                        val now = System.currentTimeMillis()
                        if (now - lastTapMs < 280L) {
                            lp.leftMargin = defaultX
                            lp.topMargin = defaultY
                            frame.layoutParams = lp
                            prefs.edit().putInt("card_pos_x", defaultX).putInt("card_pos_y", defaultY).apply()
                        }
                        lastTapMs = now
                        dStartLeft = lp.leftMargin
                        dStartTop = lp.topMargin
                        dTouchX = ev.rawX
                        dTouchY = ev.rawY
                        true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val cw = if (frame.width > 0) frame.width else maxCardW
                        val ch = if (frame.height > 0) frame.height else dp(220)
                        val nx = (dStartLeft + (ev.rawX - dTouchX).toInt()).coerceIn(0, (screenW - cw).coerceAtLeast(0))
                        val ny = (dStartTop + (ev.rawY - dTouchY).toInt()).coerceIn(dp(16), (screenH - ch - dp(16)).coerceAtLeast(dp(24)))
                        lp.gravity = Gravity.TOP or Gravity.LEFT
                        lp.leftMargin = nx
                        lp.topMargin = ny
                        frame.layoutParams = lp
                        frame.requestLayout()
                        true
                    }
                    MotionEvent.ACTION_UP -> {
                        val cw = if (frame.width > 0) frame.width else maxCardW
                        val ch = if (frame.height > 0) frame.height else dp(220)
                        val pad = dp(6)
                        val fx = lp.leftMargin.coerceIn(pad, (screenW - cw - pad).coerceAtLeast(pad))
                        val fy = lp.topMargin.coerceIn(dp(16), (screenH - ch - dp(16)).coerceAtLeast(dp(24)))
                        lp.leftMargin = fx
                        lp.topMargin = fy
                        frame.layoutParams = lp
                        frame.requestLayout()
                        prefs.edit().putInt("card_pos_x", fx).putInt("card_pos_y", fy).apply()
                        true
                    }
                    else -> false
                }
            }

            val wv = NoSuggestWebView(this).apply {
                setBackgroundColor(Color.BLACK)
                isVerticalScrollBarEnabled = false
                isHorizontalScrollBarEnabled = false
                settings.javaScriptEnabled = true
                settings.domStorageEnabled = true
                settings.cacheMode = WebSettings.LOAD_DEFAULT
                webViewClient = WebViewClient()
                addJavascriptInterface(PopupBridge(), "AndroidBridge")
            }
            popupWebView = wv
            frame.addView(handleBar)
            frame.addView(wv, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ))
            cardFrame = frame
            backdrop.addView(frame)
            windowManager?.addView(backdrop, backdropParams)
            cardBackdrop = backdrop
        }

        if (loadedWordId != wid) {
            loadedWordId = wid
            popupWebView?.loadDataWithBaseURL(
                "https://knkalif-code.github.io/French-learn-/",
                buildCardHtml(first, count),
                "text/html",
                "UTF-8",
                null
            )
        } else {
            popupWebView?.evaluateJavascript("window.updateQueueBadge && window.updateQueueBadge($count);", null)
        }
        cardBackdrop?.visibility = View.VISIBLE
    }

    private fun minimizeKeepState() {
        isExpanded = false
        cardBackdrop?.visibility = View.GONE
        bubbleView?.visibility = View.VISIBLE
    }

    private fun showBubbleOnly() {
        isExpanded = false
        cardBackdrop?.visibility = View.GONE
        bubbleView?.visibility = View.VISIBLE
    }

    private fun startSpeechInternal(targetFr: String) {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            emitSpeechJson(false, 0, "يرجى السماح بصلاحية الميكروفون من إعدادات التطبيق", JSONArray(), JSONArray())
            return
        }
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            emitSpeechJson(false, 0, "التعرف الصوتي غير متوفر على هذا الجهاز", JSONArray(), JSONArray())
            return
        }
        activeSpeechTarget = targetFr
        isListening = true
        setCardStroke(Color.WHITE, 2)
        emitSpeechState("listening")
        try {
            speechRecognizer?.destroy()
            speechRecognizer = SpeechRecognizer.createSpeechRecognizer(this)
            speechRecognizer?.setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) {
                    emitSpeechState("ready")
                }
                override fun onBeginningOfSpeech() {}
                override fun onRmsChanged(rmsdB: Float) {
                    val norm = ((rmsdB + 2f) / 12f).coerceIn(0f, 1f)
                    popupWebView?.evaluateJavascript("window.onSpeechRms && window.onSpeechRms($norm);", null)
                }
                override fun onBufferReceived(buffer: ByteArray?) {}
                override fun onEndOfSpeech() {
                    isListening = false
                    emitSpeechState("processing")
                }
                override fun onPartialResults(partialResults: Bundle?) {}
                override fun onEvent(eventType: Int, params: Bundle?) {}
                override fun onError(error: Int) {
                    isListening = false
                    flashCardStroke(Color.parseColor("#ef4444"))
                    val msg = when (error) {
                        SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "لم يتم سماع صوت واضح، أعد المحاولة"
                        SpeechRecognizer.ERROR_AUDIO -> "تعذر التقاط الصوت من الميكروفون"
                        SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "تحقق من اتصال الإنترنت ثم أعد المحاولة"
                        else -> "تعذر التحقق الآن، حاول مجدداً"
                    }
                    emitSpeechJson(false, 0, msg, JSONArray(), JSONArray())
                }
                override fun onResults(results: Bundle?) {
                    isListening = false
                    val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION) ?: arrayListOf()
                    evaluateStrictSpeech(activeSpeechTarget, matches)
                }
            })
            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, "fr-FR")
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, "fr-FR")
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 5)
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, false)
            }
            speechRecognizer?.startListening(intent)
        } catch (_: Exception) {
            isListening = false
            flashCardStroke(Color.parseColor("#ef4444"))
            emitSpeechJson(false, 0, "تعذر تشغيل الميكروفون", JSONArray(), JSONArray())
        }
    }

    private fun evaluateStrictSpeech(targetRaw: String, matches: List<String>) {
        val targetDisplayWords = targetRaw.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
        val targetNormWords = targetDisplayWords.map { normalizeFr(it) }.filter { it.isNotEmpty() }
        if (targetNormWords.isEmpty()) {
            emitSpeechJson(false, 0, "لا يوجد نص للتحقق", JSONArray(), JSONArray())
            return
        }

        var bestScore = -1
        var bestMatched = BooleanArray(targetNormWords.size)
        var bestHeard = matches.firstOrNull() ?: ""

        for (candidate in matches) {
            val heardWords = normalizeFr(candidate).split(Regex("\\s+")).filter { it.isNotEmpty() }
            val matchedFlags = BooleanArray(targetNormWords.size)
            var cursor = 0
            var hitCount = 0
            for (i in targetNormWords.indices) {
                val tw = targetNormWords[i]
                var foundAt = -1
                for (j in cursor until heardWords.size) {
                    if (heardWords[j] == tw) {
                        foundAt = j
                        break
                    }
                }
                if (foundAt >= 0) {
                    matchedFlags[i] = true
                    hitCount++
                    cursor = foundAt + 1
                }
            }
            val score = ((hitCount * 100f) / targetNormWords.size).toInt()
            if (score > bestScore) {
                bestScore = score
                bestMatched = matchedFlags
                bestHeard = candidate
            }
            if (score == 100) break
        }

        val ok = bestScore == 100
        val colorHex = when {
            bestScore >= 100 -> "#10b981"
            bestScore >= 80 -> "#84cc16"
            bestScore >= 55 -> "#f59e0b"
            else -> "#ef4444"
        }
        flashCardStroke(Color.parseColor(colorHex))

        val wordsArr = JSONArray()
        val missingArr = JSONArray()
        for (i in targetDisplayWords.indices) {
            val disp = targetDisplayWords[i]
            val normW = normalizeFr(disp)
            if (normW.isEmpty()) continue
            val isOk = if (i < bestMatched.size) bestMatched[i] else false
            wordsArr.put(JSONObject().put("t", disp).put("ok", isOk))
            if (!isOk) missingArr.put(disp)
        }

        val msg = when {
            ok -> "نطق مكتمل وصحيح (100%)"
            missingArr.length() > 0 -> "الدقة $bestScore% — ناقص/خطأ"
            else -> "الدقة $bestScore% — المسموع: \"$bestHeard\""
        }
        emitSpeechJson(ok, bestScore.coerceAtLeast(0), msg, wordsArr, missingArr)
    }

    private fun stopSpeechInternal(cancel: Boolean) {
        try {
            if (cancel) {
                isListening = false
                speechRecognizer?.cancel()
                setCardStroke(Color.parseColor("#27272a"), 1)
                emitSpeechState("idle")
            } else if (isListening) {
                speechRecognizer?.stopListening()
            }
        } catch (e: Exception) { android.util.Log.w("TalqFloat", e.message ?: "error") }
    }

    private fun emitSpeechState(state: String) {
        popupWebView?.evaluateJavascript("window.onSpeechState && window.onSpeechState('$state');", null)
    }

    private fun emitSpeechJson(ok: Boolean, score: Int, msg: String, words: JSONArray, missing: JSONArray) {
        val payload = JSONObject()
            .put("ok", ok)
            .put("score", score)
            .put("msg", msg)
            .put("words", words)
            .put("missing", missing)
            .toString()
        popupWebView?.evaluateJavascript("window.onSpeechResultJson && window.onSpeechResultJson($payload);", null)
    }

    private fun normalizeFr(s: String): String {
        val nfd = Normalizer.normalize(s.lowercase(Locale.ROOT), Normalizer.Form.NFD)
        return nfd.replace(Regex("[\\p{InCombiningDiacriticalMarks}]"), "")
            .replace(Regex("[^a-z0-9 ]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
    }

    private fun buildCardHtml(wordObj: JSONObject, count: Int): String {
        val wordJson = wordObj.toString().replace("</", "<\\/")
        return """
<!DOCTYPE html>
<html lang="ar" dir="rtl">
<head>
<meta charset="UTF-8">
<meta name="viewport" content="width=device-width,initial-scale=1,maximum-scale=1,user-scalable=no">
<style>
  * { box-sizing: border-box; -webkit-tap-highlight-color: transparent; user-select: none; }
  html, body { margin: 0; padding: 0; background: #000000; color: #ffffff; font-family: system-ui, -apple-system, sans-serif; overflow-x: hidden; }
  ::-webkit-scrollbar { display: none; }
  .card { padding: 8px 18px 18px; display: flex; flex-direction: column; gap: 11px; border-radius: 0 0 24px 24px; }
  .card.shake { animation: shake 0.24s ease; }
  @keyframes shake { 0%,100%{transform:translateX(0)} 25%{transform:translateX(-4px)} 75%{transform:translateX(4px)} }
  .top { display: flex; align-items: center; justify-content: space-between; min-height: 26px; }
  .badge { font-size: 11px; font-weight: 800; color: #a1a1aa; border: 1px solid #27272a; padding: 3px 10px; border-radius: 999px; }
  .done-btn { display: none; background: #ffffff; color: #000000; border: 0; border-radius: 999px; padding: 5px 12px; font-size: 11px; font-weight: 900; cursor: pointer; align-items: center; gap: 4px; }
  .done-btn.show { display: inline-flex; }
  .touch-zone { text-align: center; padding: 14px 8px; border-radius: 16px; background: #09090b; border: 1px solid #18181b; cursor: pointer; transition: border-color 0.15s ease; }
  .touch-zone.active-mic { border-color: #ffffff; }
  .fr { font-size: 30px; font-weight: 900; color: #ffffff; direction: ltr; letter-spacing: 0.2px; }
  .ipa { font-size: 13px; color: #71717a; direction: ltr; margin-top: 4px; }
  .hint-line { font-size: 11px; color: #52525b; margin-top: 8px; }
  .rms-bar { height: 2px; width: 0%; margin: 8px auto 0; background: #ffffff; border-radius: 999px; transition: width 0.08s linear; }
  .row2 { display: grid; grid-template-columns: 1fr 1fr; gap: 8px; }
  .btn { background: #111113; color: #ffffff; border: 1px solid #27272a; border-radius: 12px; padding: 10px 10px; font-size: 12px; font-weight: 800; cursor: pointer; display: inline-flex; align-items: center; justify-content: center; gap: 6px; }
  .btn-dashed { background: #09090b; color: #e4e4e7; border: 1px dashed #3f3f46; border-radius: 12px; padding: 10px 10px; font-size: 12px; font-weight: 700; cursor: pointer; display: inline-flex; align-items: center; justify-content: center; gap: 6px; }
  .btn-primary { width: 100%; background: #ffffff; color: #000000; border: 0; border-radius: 12px; padding: 11px; font-size: 13px; font-weight: 900; cursor: pointer; display: inline-flex; align-items: center; justify-content: center; gap: 6px; }
  .panel { display: none; padding: 10px 12px; border-radius: 14px; background: #09090b; border: 1px solid #27272a; text-align: center; }
  .ar { font-size: 17px; font-weight: 800; color: #ffffff; }
  .en { font-size: 12px; color: #a1a1aa; direction: ltr; margin-top: 3px; }
  .status { display: none; font-size: 12px; font-weight: 700; padding: 8px 12px; border-radius: 10px; text-align: center; line-height: 1.5; }
  .view-head { display: flex; align-items: center; justify-content: space-between; font-size: 12px; font-weight: 800; color: #a1a1aa; }
  .back-btn { background: #111113; color: #e4e4e7; border: 1px solid #27272a; border-radius: 10px; padding: 5px 10px; font-size: 11px; font-weight: 700; cursor: pointer; }
  .ex-card { padding: 14px 12px; border-radius: 16px; background: #09090b; border: 1px solid #1f1f23; text-align: center; cursor: pointer; transition: border-color 0.15s ease; }
  .ex-card.active-mic { border-color: #ffffff; }
  .ex-fr { direction: ltr; font-size: 16px; font-weight: 800; color: #ffffff; line-height: 1.55; }
  .ex-en { direction: ltr; font-size: 12px; color: #71717a; margin-top: 5px; }
  .ex-ar { font-size: 13px; color: #d4d4d8; margin-top: 5px; }
  .wr-canvas { position: relative; cursor: text; background: #09090b; border: 1px solid #27272a; border-radius: 14px; padding: 14px 10px; min-height: 58px; display: flex; align-items: center; justify-content: center; }
  .wr-hidden-input { position: absolute; inset: 0; width: 100%; height: 100%; opacity: 0; font-size: 16px; color: transparent; caret-color: transparent; background: transparent; border: 0; z-index: 2; }
  .wr-guide { position: relative; z-index: 1; direction: ltr; font-size: 23px; font-weight: 900; line-height: 1.5; display: flex; flex-wrap: wrap; justify-content: center; pointer-events: none; }
  .wr-ch { display: inline-block; min-width: 0.42ch; text-align: center; border-bottom: 2px solid transparent; }
  .wr-ch.ok { color: #ffffff; }
  .wr-ch.bad { color: #f87171; border-bottom-color: #f87171; }
  .wr-ch.dim { color: rgba(255, 255, 255, 0.22); }
  .wr-ch.slot { color: rgba(255, 255, 255, 0.28); }
  .wr-ch.caret { border-bottom-color: #ffffff; }
  .dots { display: flex; justify-content: center; gap: 6px; }
  .dot { width: 22px; height: 22px; border-radius: 999px; font-size: 11px; font-weight: 900; display: inline-flex; align-items: center; justify-content: center; background: #18181b; color: #71717a; border: 1px solid #27272a; }
  .dot.on { background: #ffffff; color: #000000; border-color: #ffffff; }
  .peek { display: none; direction: ltr; text-align: center; font-size: 15px; font-weight: 800; color: #ffffff; }
  .sub-box { font-size: 13px; font-weight: 800; color: #e4e4e7; text-align: center; padding: 8px 10px; background: #09090b; border: 1px solid #27272a; border-radius: 12px; }
  svg { width: 14px; height: 14px; stroke: currentColor; stroke-width: 1.9; fill: none; stroke-linecap: round; stroke-linejoin: round; flex-shrink: 0; }
</style>
</head>
<body>
<div id="root-card" class="card">
  <div class="top">
    <span id="q-badge" class="badge">${if (count > 1) "المتراكم: $count" else "كلمة اليوم"}</span>
    <button id="done-btn" class="done-btn" type="button" onclick="AndroidBridge.completeCurrentQueuedWord()">
      <svg viewBox="0 0 24 24"><polyline points="20 6 9 17 4 12"/></svg>
      <span>إنهاء الكلمة</span>
    </button>
  </div>

  <!-- 1. WORD VIEW -->
  <div id="view-word" style="display:flex;flex-direction:column;gap:10px;">
    <div id="word-touch" class="touch-zone">
      <div id="w-fr" class="fr"></div>
      <div id="w-ipa" class="ipa"></div>
      <div class="rms-bar" id="w-rms"></div>
      <div class="hint-line">اضغط للاستماع • اضغط مطولاً للتحدث</div>
    </div>

    <div class="row2">
      <button id="rev-btn" class="btn-dashed" type="button" onclick="toggleMeaning()">
        <svg viewBox="0 0 24 24"><path d="M2 12s3.5-7 10-7 10 7 10 7-3.5 7-10 7-10-7-10-7z"/><circle cx="12" cy="12" r="3"/></svg>
        <span>إظهار المعنى</span>
      </button>
      <button class="btn-dashed" type="button" onclick="openExamplesView()">
        <svg viewBox="0 0 24 24"><path d="M4 6h16M4 12h12M4 18h8"/></svg>
        <span>الأمثلة</span>
      </button>
    </div>

    <div id="m-box" class="panel">
      <div id="w-ar" class="ar"></div>
      <div id="w-en" class="en"></div>
    </div>

    <div id="word-status" class="status"></div>

    <div class="row2">
      <button class="btn-primary" type="button" onclick="startRitual()">
        <svg viewBox="0 0 24 24"><path d="M12 3l1.9 5.8L20 10.7l-5.2 3.8L16.7 21 12 17.3 7.3 21l1.9-6.5L4 10.7l6.1-1.9L12 3z"/></svg>
        <span>طقس الإتقان</span>
      </button>
      <button class="btn" type="button" onclick="startExPractice()">
        <svg viewBox="0 0 24 24"><path d="M12 20h9"/><path d="M16.5 3.5a2.1 2.1 0 0 1 3 3L7 19l-4 1 1-4L16.5 3.5z"/></svg>
        <span>تدريب الأمثلة</span>
      </button>
    </div>
  </div>

  <!-- 2. EXAMPLES VIEW -->
  <div id="view-examples" style="display:none;flex-direction:column;gap:10px;">
    <div class="view-head">
      <span id="ex-title">الأمثلة</span>
      <button class="back-btn" type="button" onclick="showView('word')">عودة للكلمة</button>
    </div>
    <div id="ex-touch" class="ex-card">
      <div id="ex-fr-txt" class="ex-fr"></div>
      <div id="ex-en-txt" class="ex-en"></div>
      <div id="ex-ar-txt" class="ex-ar"></div>
      <div class="rms-bar" id="ex-rms"></div>
      <div class="hint-line">اضغط للاستماع • اضغط مطولاً للتحدث</div>
    </div>
    <div id="ex-status" class="status"></div>
    <div class="row2">
      <button id="ex-prev-btn" class="btn" type="button" onclick="stepEx(-1)">السابق</button>
      <button id="ex-next-btn" class="btn" type="button" onclick="stepEx(1)">التالي</button>
    </div>
  </div>

  <!-- 3. RITUAL VIEW -->
  <div id="view-ritual" style="display:none;flex-direction:column;gap:10px;">
    <div class="view-head">
      <span id="rit-label"></span>
      <span id="rit-prog"></span>
    </div>
    <div id="rit-sub" class="sub-box"></div>
    <div id="rit-dots" class="dots" style="display:none;"></div>
    <div class="wr-canvas" onclick="var i=document.getElementById('rit-inp');if(i)i.focus();">
      <input id="rit-inp" class="wr-hidden-input" type="text" lang="fr" dir="ltr" autocomplete="off" autocorrect="off" autocapitalize="off" spellcheck="false" />
      <div id="rit-guide" class="wr-guide"></div>
    </div>
    <div id="rit-peek" class="peek"></div>
    <div id="rit-msg" class="status"></div>
    <div class="row2" id="rit-tools"></div>
    <button id="rit-submit-btn" class="btn-primary" type="button" onclick="submitRitual()" style="display:none;">تحقّق</button>
    <button class="btn" type="button" onclick="showView('word')">عودة للبطاقة</button>
  </div>

  <!-- 4. EXAMPLE PRACTICE VIEW -->
  <div id="view-ex-practice" style="display:none;flex-direction:column;gap:10px;">
    <div class="view-head">
      <span>تدريب جمل الأمثلة</span>
      <span id="ep-prog"></span>
    </div>
    <div id="ep-ar" class="sub-box"></div>
    <div class="wr-canvas" onclick="var i=document.getElementById('ep-inp');if(i)i.focus();">
      <input id="ep-inp" class="wr-hidden-input" type="text" lang="fr" dir="ltr" autocomplete="off" autocorrect="off" autocapitalize="off" spellcheck="false" />
      <div id="ep-guide" class="wr-guide" style="font-size:18px;"></div>
    </div>
    <div class="rms-bar" id="ep-rms"></div>
    <div id="ep-msg" class="status"></div>
    <div class="row2">
      <button id="ep-mode-btn" class="btn" type="button" onclick="toggleExMode()">الوضع الأعمى</button>
      <button id="ep-next-btn" class="btn" type="button" onclick="nextExPractice()">الجملة التالية</button>
    </div>
    <button class="btn" type="button" onclick="showView('word')">عودة للبطاقة</button>
  </div>
</div>

<script>
const W = $wordJson;
const EX_LIST = Array.isArray(W.examples) ? W.examples.filter(function(e){ return e && e.fr; }) : [];
const EX = EX_LIST[0] || null;
let meaningShown = false;
let currentView = 'word';
let exIdx = 0;
let rStep = 1, rDone = 0, rExBlind = false, ritualFinished = false;
let epIdx = 0, epBlind = false;
let isAdvancing = false;

document.getElementById('w-fr').textContent = W.fr || '';
document.getElementById('w-ipa').textContent = W.ipa || '';
document.getElementById('w-ar').textContent = W.ar || '';
document.getElementById('w-en').textContent = W.en || '';

window.updateQueueBadge = function(c) {
  document.getElementById('q-badge').textContent = c > 1 ? ('المتراكم: ' + c) : 'كلمة اليوم';
};

function escHtml(s) {
  return String(s || '').replace(/&/g,'&amp;').replace(/</g,'&lt;').replace(/>/g,'&gt;').replace(/"/g,'&quot;');
}

function norm(s) {
  return (s || '').toLowerCase().normalize('NFD').replace(/[\u0300-\u036f]/g, '').replace(/[^a-z0-9 ]/g, ' ').replace(/\s+/g, ' ').trim();
}

function showView(name) {
  currentView = name;
  document.getElementById('view-word').style.display = name === 'word' ? 'flex' : 'none';
  document.getElementById('view-examples').style.display = name === 'examples' ? 'flex' : 'none';
  document.getElementById('view-ritual').style.display = name === 'ritual' ? 'flex' : 'none';
  document.getElementById('view-ex-practice').style.display = name === 'ex-practice' ? 'flex' : 'none';
}

function toggleMeaning() {
  meaningShown = !meaningShown;
  document.getElementById('m-box').style.display = meaningShown ? 'block' : 'none';
  document.getElementById('rev-btn').querySelector('span').textContent = meaningShown ? 'إخفاء المعنى' : 'إظهار المعنى';
}

function speakTextVal(txt) {
  if (txt) { if (typeof W !== 'undefined' && W && W.fr === txt && W.audio && AndroidBridge.speakFrenchWithUrl) AndroidBridge.speakFrenchWithUrl(txt, W.audio); else AndroidBridge.speakFrench(txt); }
}

function bindTapAndHold(el, getText, statusId) {
  let holdTimer = null;
  let holding = false;
  el.addEventListener('pointerdown', function(e) {
    if (e.button && e.button !== 0) return;
    holding = false;
    holdTimer = setTimeout(function() {
      holding = true;
      const t = getText();
      if (!t) return;
      el.classList.add('active-mic');
      setStatus(statusId, 'جاري الاستماع... أفلت عند الانتهاء', '#18181b', '#ffffff');
      AndroidBridge.startHoldSpeech(t);
    }, 260);
  });
  function endPress() {
    clearTimeout(holdTimer);
    if (holding) {
      holding = false;
      el.classList.remove('active-mic');
      AndroidBridge.stopHoldSpeech();
    } else {
      const t = getText();
      if (t) speakTextVal(t);
    }
  }
  el.addEventListener('pointerup', endPress);
  el.addEventListener('pointercancel', function() {
    clearTimeout(holdTimer);
    if (holding) {
      holding = false;
      el.classList.remove('active-mic');
      AndroidBridge.cancelHoldSpeech();
    }
  });
  el.addEventListener('contextmenu', function(e) { e.preventDefault(); });
}

bindTapAndHold(document.getElementById('word-touch'), function(){ return W.fr || ''; }, 'word-status');
bindTapAndHold(document.getElementById('ex-touch'), function(){ return EX_LIST[exIdx] ? EX_LIST[exIdx].fr : ''; }, 'ex-status');

function setStatus(id, text, bg, color) {
  const el = document.getElementById(id);
  if (!el) return;
  el.style.display = 'block';
  el.style.background = bg;
  el.style.color = color;
  el.textContent = text;
}

function setStatusHtml(id, html, bg, color) {
  const el = document.getElementById(id);
  if (!el) return;
  el.style.display = 'block';
  el.style.background = bg;
  el.style.color = color;
  el.innerHTML = html;
}

function hideStatus(id) {
  const el = document.getElementById(id);
  if (el) el.style.display = 'none';
}

function activeStatusId() {
  if (currentView === 'examples') return 'ex-status';
  if (currentView === 'ex-practice') return 'ep-msg';
  return 'word-status';
}

function activeRmsId() {
  if (currentView === 'examples') return 'ex-rms';
  if (currentView === 'ex-practice') return 'ep-rms';
  return 'w-rms';
}

window.onSpeechState = function(st) {
  if (st !== 'listening' && st !== 'ready') {
    document.getElementById('w-rms').style.width = '0%';
    document.getElementById('ex-rms').style.width = '0%';
    document.getElementById('ep-rms').style.width = '0%';
    if (st === 'processing') {
      setStatus(activeStatusId(), 'جاري التحقق من النطق...', '#18181b', '#a1a1aa');
    }
  }
};

window.onSpeechRms = function(v) {
  const bar = document.getElementById(activeRmsId());
  if (bar) bar.style.width = Math.round(Math.max(0.08, Math.min(1, v)) * 85) + '%';
};

window.onSpeechResultJson = function(res) {
  const ok = !!res.ok;
  const score = res.score || 0;
  const words = Array.isArray(res.words) ? res.words : [];
  const card = document.getElementById('root-card');
  if (!ok) {
    card.classList.remove('shake');
    void card.offsetWidth;
    card.classList.add('shake');
    setTimeout(function(){ card.classList.remove('shake'); }, 260);
  }
  const color = score >= 100 ? '#10b981' : (score >= 80 ? '#84cc16' : (score >= 55 ? '#f59e0b' : '#ef4444'));
  const bg = score >= 100 ? '#064e3b' : (score >= 80 ? '#1a2e05' : (score >= 55 ? '#451a03' : '#450a0a'));
  if (words.length > 1) {
    const diffHtml = '<div style="direction:ltr;margin-top:4px;font-weight:900;">' +
      words.map(function(w) {
        return '<span style="color:' + (w.ok ? '#10b981' : '#ef4444') + ';margin:0 3px;">' + escHtml(w.t) + '</span>';
      }).join('') + '</div>';
    setStatusHtml(activeStatusId(), '<div>' + escHtml(res.msg) + '</div>' + diffHtml, bg, color);
  } else {
    setStatus(activeStatusId(), res.msg || '', bg, color);
  }
};

function openExamplesView() {
  if (!EX_LIST.length) {
    setStatus('word-status', 'لا توجد أمثلة مضافة لهذه الكلمة', '#18181b', '#a1a1aa');
    return;
  }
  hideStatus('word-status');
  hideStatus('ex-status');
  renderExampleCard();
  showView('examples');
}

function renderExampleCard() {
  const cur = EX_LIST[exIdx];
  if (!cur) return;
  document.getElementById('ex-title').textContent = 'الأمثلة (' + (exIdx + 1) + ' / ' + EX_LIST.length + ')';
  document.getElementById('ex-fr-txt').textContent = cur.fr || '';
  document.getElementById('ex-en-txt').textContent = cur.en || '';
  document.getElementById('ex-en-txt').style.display = cur.en ? 'block' : 'none';
  document.getElementById('ex-ar-txt').textContent = cur.ar || '';
  const showNav = EX_LIST.length > 1;
  document.getElementById('ex-prev-btn').style.visibility = showNav ? 'visible' : 'hidden';
  document.getElementById('ex-next-btn').style.visibility = showNav ? 'visible' : 'hidden';
}

function stepEx(dir) {
  if (EX_LIST.length <= 1) return;
  exIdx = (exIdx + dir + EX_LIST.length) % EX_LIST.length;
  hideStatus('ex-status');
  renderExampleCard();
}

function traceHtml(typed, target, isBlind) {
  let out = '';
  for (let i = 0; i < target.length; i++) {
    const t = target[i];
    const ch = typed[i];
    const isCaret = i === typed.length;
    if (ch !== undefined) {
      const ok = norm(ch) === norm(t) || ch === t;
      const disp = ch === ' ' ? '&nbsp;' : escHtml(ch);
      out += '<span class="wr-ch ' + (ok ? 'ok' : 'bad') + '">' + disp + '</span>';
    } else if (t === ' ') {
      out += '<span class="wr-ch dim ' + (isCaret ? 'caret' : '') + '">&nbsp;</span>';
    } else if (isBlind) {
      out += '<span class="wr-ch slot ' + (isCaret ? 'caret' : '') + '">_</span>';
    } else {
      out += '<span class="wr-ch dim ' + (isCaret ? 'caret' : '') + '">' + escHtml(t) + '</span>';
    }
  }
  return out;
}

function startRitual() {
  if (ritualFinished) {
    showView('word');
    return;
  }
  showView('ritual');
  renderRitual();
}

function activeRitualTarget() {
  return (rStep === 3 && EX && EX.fr) ? EX.fr : (W.fr || '');
}

function flushInputAndFocus(inp) {
  inp.value = '';
  inp.blur();
  setTimeout(function(){ inp.value = ''; inp.focus(); }, 60);
}

function renderRitual() {
  const lbl = document.getElementById('rit-label');
  const prog = document.getElementById('rit-prog');
  const sub = document.getElementById('rit-sub');
  const dots = document.getElementById('rit-dots');
  const inp = document.getElementById('rit-inp');
  const guide = document.getElementById('rit-guide');
  const tools = document.getElementById('rit-tools');
  const submitBtn = document.getElementById('rit-submit-btn');

  hideStatus('rit-msg');
  document.getElementById('rit-peek').style.display = 'none';
  const target = activeRitualTarget();
  inp.maxLength = target.length;
  const keepVal = inp.value && inp.dataset.target === target ? inp.value.replace(/^\s+/, '') : '';
  inp.value = keepVal;
  inp.dataset.target = target;

  if (rStep === 1) {
    lbl.textContent = 'الخطوة ١ من ٣ — التثبيت الشفاف';
    prog.textContent = rDone + ' / 2';
    sub.textContent = (W.ar || '') + (W.en ? ' • ' + W.en : '');
    dots.style.display = 'none';
    submitBtn.style.display = 'none';
    tools.innerHTML = '<button class="btn" type="button" style="grid-column:span 2;" onclick="speakTextVal(W.fr)">استماع للنطق</button>';
    guide.innerHTML = traceHtml(keepVal, target, false);
  } else if (rStep === 2) {
    lbl.textContent = 'الخطوة ٢ من ٣ — الاستدعاء الأعمى';
    prog.textContent = rDone + ' / 3';
    sub.textContent = (W.ar || '') + (W.en ? ' • ' + W.en : '');
    dots.style.display = 'flex';
    dots.innerHTML = [1, 2, 3].map(function(n) { return '<span class="dot ' + (rDone >= n ? 'on' : '') + '">' + n + '</span>'; }).join('');
    submitBtn.style.display = 'inline-flex';
    submitBtn.textContent = 'تحقّق (' + (rDone + 1) + ' / 3)';
    tools.innerHTML = '<button class="btn" type="button" onclick="speakTextVal(W.fr)">نطق</button><button class="btn" type="button" onclick="peekWord()">تلميح سريع</button>';
    guide.innerHTML = traceHtml(keepVal, target, true);
  } else {
    lbl.textContent = 'الخطوة ٣ من ٣ — جملة السياق';
    prog.textContent = 'الأخيرة';
    sub.textContent = (EX && EX.ar) ? EX.ar : (W.ar || '');
    dots.style.display = 'none';
    submitBtn.style.display = 'inline-flex';
    submitBtn.textContent = 'إتمام طقس الإتقان';
    tools.innerHTML = '<button class="btn" type="button" onclick="speakTextVal(activeRitualTarget())">استماع للجملة</button><button class="btn" type="button" onclick="rExBlind=!rExBlind;renderRitual();">' + (rExBlind ? 'إظهار الشفاف' : 'وضع أعمى') + '</button>';
    guide.innerHTML = traceHtml(keepVal, target, rExBlind);
  }

  inp.oninput = function() {
    if (isAdvancing) { inp.value = ''; return; }
    if (inp.value.startsWith(' ')) inp.value = inp.value.replace(/^\s+/, '');
    if (inp.value.length > target.length) inp.value = inp.value.slice(0, target.length);
    const isBlind = (rStep === 2) || (rStep === 3 && rExBlind);
    guide.innerHTML = traceHtml(inp.value, target, isBlind);
    hideStatus('rit-msg');
    if (rStep === 1 && norm(inp.value) === norm(target)) {
      isAdvancing = true;
      inp.value = '';
      inp.blur();
      rDone++;
      if (rDone >= 2) { rStep = 2; rDone = 0; }
      setTimeout(function() {
        isAdvancing = false;
        renderRitual();
      }, 170);
    } else if (rStep === 3 && !rExBlind && norm(inp.value) === norm(target)) {
      isAdvancing = true;
      inp.value = '';
      inp.blur();
      setTimeout(function() {
        isAdvancing = false;
        finishRitualShowButton();
      }, 170);
    }
  };
  if (!keepVal) setTimeout(function(){ inp.focus(); }, 70);
}

function finishRitualShowButton() {
  ritualFinished = true;
  document.getElementById('done-btn').classList.add('show');
  showView('word');
  setStatus('word-status', 'اكتمل طقس الإتقان — اضغط «إنهاء الكلمة» بالأعلى لإزالتها', '#064e3b', '#6ee7b7');
}

function peekWord() {
  const p = document.getElementById('rit-peek');
  p.textContent = W.fr || '';
  p.style.display = 'block';
  setTimeout(function(){ p.style.display = 'none'; }, 1500);
}

function submitRitual() {
  const inp = document.getElementById('rit-inp');
  const target = activeRitualTarget();
  if (norm(inp.value) !== norm(target)) {
    setStatus('rit-msg', 'اكتب الكلمة أو الجملة بدقة للمتابعة', '#450a0a', '#fca5a5');
    return;
  }
  flushInputAndFocus(inp);
  if (rStep === 2) {
    rDone++;
    if (rDone >= 3) {
      if (EX && EX.fr) { rStep = 3; rDone = 0; renderRitual(); }
      else { finishRitualShowButton(); }
    } else {
      renderRitual();
    }
  } else if (rStep === 3) {
    finishRitualShowButton();
  }
}

function startExPractice() {
  if (!EX_LIST.length) {
    setStatus('word-status', 'لا توجد أمثلة مضافة لهذه الكلمة', '#18181b', '#a1a1aa');
    return;
  }
  hideStatus('word-status');
  showView('ex-practice');
  renderExPractice();
}

function toggleExMode() {
  epBlind = !epBlind;
  renderExPractice();
}

function nextExPractice() {
  if (EX_LIST.length > 1) epIdx = (epIdx + 1) % EX_LIST.length;
  renderExPractice();
}

function renderExPractice() {
  const cur = EX_LIST[epIdx];
  if (!cur) return;
  document.getElementById('ep-prog').textContent = (epIdx + 1) + ' / ' + EX_LIST.length;
  document.getElementById('ep-ar').textContent = cur.ar || W.ar || '';
  document.getElementById('ep-mode-btn').textContent = epBlind ? 'الوضع الشفاف' : 'الوضع الأعمى';
  document.getElementById('ep-next-btn').style.visibility = EX_LIST.length > 1 ? 'visible' : 'hidden';
  hideStatus('ep-msg');
  const inp = document.getElementById('ep-inp');
  const guide = document.getElementById('ep-guide');
  const keepVal = inp.value && inp.dataset.target === cur.fr ? inp.value.replace(/^\s+/, '') : '';
  inp.value = keepVal;
  inp.dataset.target = cur.fr;
  inp.maxLength = cur.fr.length;
  guide.innerHTML = traceHtml(keepVal, cur.fr, epBlind);
  inp.oninput = function() {
    if (inp.value.startsWith(' ')) inp.value = inp.value.replace(/^\s+/, '');
    if (inp.value.length > cur.fr.length) inp.value = inp.value.slice(0, cur.fr.length);
    guide.innerHTML = traceHtml(inp.value, cur.fr, epBlind);
    if (norm(inp.value) === norm(cur.fr)) {
      setStatus('ep-msg', 'أحسنت! كتابة صحيحة للجملة', '#064e3b', '#6ee7b7');
    } else {
      hideStatus('ep-msg');
    }
  };
  setTimeout(function(){ inp.focus(); }, 70);
}
</script>
</body>
</html>
        """.trimIndent()
    }

    private fun removeAllOverlays() {
        stopSpeechInternal(cancel = true)
        try { speechRecognizer?.destroy() } catch (e: Exception) { android.util.Log.w("TalqFloat", e.message ?: "error") }
        speechRecognizer = null
        try { popupWebView?.destroy() } catch (e: Exception) { android.util.Log.w("TalqFloat", e.message ?: "error") }
        popupWebView = null
        try { if (cardBackdrop != null) windowManager?.removeView(cardBackdrop) } catch (e: Exception) { android.util.Log.w("TalqFloat", e.message ?: "error") }
        cardBackdrop = null
        cardFrame = null
        cardBg = null
        try { if (bubbleView != null) windowManager?.removeView(bubbleView) } catch (e: Exception) { android.util.Log.w("TalqFloat", e.message ?: "error") }
        bubbleView = null
        loadedWordId = ""
    }

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        try {
            val frame = cardFrame ?: return
            val lp = frame.layoutParams as? FrameLayout.LayoutParams ?: return
            val sw = resources.displayMetrics.widthPixels
            val sh = resources.displayMetrics.heightPixels
            val cw = if (frame.width > 0) frame.width else lp.width
            val ch = if (frame.height > 0) frame.height else dp(220)
            lp.gravity = Gravity.TOP or Gravity.LEFT
            lp.leftMargin = lp.leftMargin.coerceIn(dp(6), (sw - cw - dp(6)).coerceAtLeast(dp(6)))
            lp.topMargin = lp.topMargin.coerceIn(dp(16), (sh - ch - dp(16)).coerceAtLeast(dp(24)))
            frame.layoutParams = lp
            frame.requestLayout()
        } catch (e: Exception) { android.util.Log.w("TalqFloat", e.message ?: "error") }
    }

    override fun onDestroy() {
        removeAllOverlays()
        try { mediaPlayer?.release(); mediaPlayer = null } catch (e: Exception) { android.util.Log.w("TalqFloat", e.message ?: "error") }
        try { tts?.stop(); tts?.shutdown() } catch (e: Exception) { android.util.Log.w("TalqFloat", e.message ?: "error") }
        super.onDestroy()
    }

    inner class PopupBridge {
                @JavascriptInterface
        fun speakFrench(text: String) {
            speakFrenchWithUrl(text, "")
        }

        @JavascriptInterface
        fun speakFrenchWithUrl(text: String, audioUrl: String) {
            if (audioUrl.isNotBlank()) {
                val base = "https://knkalif-code.github.io/French-learn-/"
                val rel = audioUrl.removePrefix(base).trimStart('/')
                val prefVoice = getSharedPreferences("fl_prefs", Context.MODE_PRIVATE)
                    .getString("preferred_voice", "male") ?: "male"
                val maleUrl = if (audioUrl.startsWith("http")) audioUrl else base + rel
                val primaryUrl = if (prefVoice == "female" && rel.startsWith("audio/") && !rel.startsWith("audio/f/")) {
                    base + "audio/f/" + rel.removePrefix("audio/")
                } else {
                    maleUrl
                }
                playAudioUrlWithFallback(primaryUrl, if (primaryUrl != maleUrl) maleUrl else null, text)
                return
            }
            if (ttsReady && text.isNotBlank()) {
                tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "talq_popup")
            }
        }

        private fun audioCacheFileFor(url: String): File {
            val dir = File(cacheDir, "audio_cache")
            if (!dir.exists()) dir.mkdirs()
            val digest = MessageDigest.getInstance("MD5").digest(url.toByteArray(Charsets.UTF_8))
            val hex = digest.joinToString("") { "%02x".format(it) }
            return File(dir, "$hex.mp3")
        }

        private fun pruneAudioCacheIfNeeded() {
            try {
                val dir = File(cacheDir, "audio_cache")
                val files = dir.listFiles()?.filter { it.isFile } ?: return
                if (files.size <= 160) return
                files.sortedBy { it.lastModified() }.take(files.size - 140).forEach { it.delete() }
            } catch (e: Exception) { android.util.Log.w("TalqFloat", e.message ?: "error") }
        }

        private fun playLocalMp3(file: File, fallbackUrl: String?, text: String) {
            mainHandler.post {
                try {
                    mediaPlayer?.release()
                    mediaPlayer = MediaPlayer().apply {
                        setAudioAttributes(
                            AudioAttributes.Builder()
                                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                                .setUsage(AudioAttributes.USAGE_MEDIA)
                                .build()
                        )
                        setDataSource(file.absolutePath)
                        setOnCompletionListener { mp ->
                            try { mp.release() } catch (e: Exception) { android.util.Log.w("TalqFloat", e.message ?: "error") }
                            if (mediaPlayer === mp) mediaPlayer = null
                        }
                        setOnErrorListener { mp, _, _ ->
                            try { mp.release() } catch (e: Exception) { android.util.Log.w("TalqFloat", e.message ?: "error") }
                            if (mediaPlayer === mp) mediaPlayer = null
                            try { file.delete() } catch (e: Exception) { android.util.Log.w("TalqFloat", e.message ?: "error") }
                            if (fallbackUrl != null) {
                                playAudioUrlWithFallback(fallbackUrl, null, text)
                            } else if (ttsReady && text.isNotBlank()) {
                                tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "talq_popup")
                            }
                            true
                        }
                        prepare()
                        start()
                    }
                } catch (_: Exception) {
                    if (fallbackUrl != null) {
                        playAudioUrlWithFallback(fallbackUrl, null, text)
                    } else if (ttsReady && text.isNotBlank()) {
                        tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "talq_popup")
                    }
                }
            }
        }

        private fun playAudioUrlWithFallback(url: String, fallbackUrl: String?, text: String) {
            val cached = audioCacheFileFor(url)
            if (cached.exists() && cached.length() > 256L) {
                playLocalMp3(cached, fallbackUrl, text)
                return
            }
            Thread {
                var ok = false
                try {
                    val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                        connectTimeout = 5000
                        readTimeout = 7000
                        instanceFollowRedirects = true
                        requestMethod = "GET"
                    }
                    if (conn.responseCode in 200..299) {
                        val tmp = File(cached.parentFile, cached.name + ".tmp")
                        conn.inputStream.use { input ->
                            tmp.outputStream().use { out -> input.copyTo(out) }
                        }
                        if (tmp.length() > 256L) {
                            tmp.renameTo(cached)
                            ok = true
                            pruneAudioCacheIfNeeded()
                        } else {
                            tmp.delete()
                        }
                    }
                    conn.disconnect()
                } catch (e: Exception) { android.util.Log.w("TalqFloat", e.message ?: "error") }
                if (ok) {
                    playLocalMp3(cached, fallbackUrl, text)
                } else if (fallbackUrl != null) {
                    playAudioUrlWithFallback(fallbackUrl, null, text)
                } else if (ttsReady && text.isNotBlank()) {
                    mainHandler.post {
                        tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "talq_popup")
                    }
                }
            }.start()
        }

        @JavascriptInterface
        fun startHoldSpeech(targetFr: String) {
            mainHandler.post { startSpeechInternal(targetFr) }
        }

        @JavascriptInterface
        fun stopHoldSpeech() {
            mainHandler.post { stopSpeechInternal(cancel = false) }
        }

        @JavascriptInterface
        fun cancelHoldSpeech() {
            mainHandler.post { stopSpeechInternal(cancel = true) }
        }

        @JavascriptInterface
        fun completeCurrentQueuedWord() {
            mainHandler.post {
                val remaining = repo.markFirstCompleted()
                loadedWordId = ""
                if (remaining == 0) {
                    stopSelf()
                } else {
                    updateBubbleCount(remaining)
                    showCardKeepState()
                }
            }
        }

        @JavascriptInterface
        fun saveDailyWords(json: String) {
            repo.saveDailyWords(json)
        }
    }
}

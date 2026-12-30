package io.github.haseebicious.kinconsole.agent.overlay

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.speech.tts.TextToSpeech
import android.text.InputType
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import io.github.haseebicious.kinconsole.protocol.AlertAckPayload
import io.github.haseebicious.kinconsole.protocol.AlertPayload
import java.util.Locale

/**
 * WindowManager TYPE_APPLICATION_OVERLAY alert engine supporting:
 *  - Soft Floating Banner (non-blocking top card with live countdown bar, chime, TTS)
 *  - Hard Full-Screen Modal (full-screen scrim with FLAG_KEEP_SCREEN_ON | FLAG_SHOW_WHEN_LOCKED,
 *    child "Got It" ACK button, countdown, parent clear, and optional local Parent PIN bypass)
 */
class AlertOverlayManager(
    private val context: Context,
    private val verifyPin: (String) -> Boolean,
    private val onAck: (AlertAckPayload) -> Unit,
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private var currentView: View? = null
    private var currentAlertId: String? = null
    private var countdownRunnable: Runnable? = null
    private var tts: TextToSpeech? = null
    private var ttsReady = false

    init {
        tts = TextToSpeech(context.applicationContext) { status ->
            if (status == TextToSpeech.SUCCESS) {
                tts?.language = Locale.getDefault()
                ttsReady = true
            }
        }
    }

    fun canDrawOverlays(): Boolean = Settings.canDrawOverlays(context)

    fun showAlert(alert: AlertPayload) {
        mainHandler.post {
            if (!canDrawOverlays()) return@post
            dismissInternal(sendAck = false, dismissedBy = "parent_clear")

            currentAlertId = alert.alertId
            val isHard = alert.tier == "hard_modal"
            val root = if (isHard) buildHardModalView(alert) else buildSoftBannerView(alert)

            val flags = if (isHard) {
                WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    @Suppress("DEPRECATION")
                    WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED
            } else {
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
            }

            val params = WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                if (isHard) WindowManager.LayoutParams.MATCH_PARENT else WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                flags,
                PixelFormat.TRANSLUCENT,
            ).apply {
                gravity = if (isHard) Gravity.CENTER else Gravity.TOP
                if (!isHard) {
                    y = dp(40)
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                }
            }

            runCatching {
                root.alpha = 0f
                root.translationY = if (isHard) 0f else -dp(20).toFloat()
                wm.addView(root, params)
                currentView = root
                root.animate().alpha(1f).translationY(0f).setDuration(220L).start()
                playSoundAndTts(alert)
                startCountdown(alert, root)
            }.onFailure {
                Log.e("AlertOverlayManager", "Failed to add overlay view: ${it.message}", it)
            }
        }
    }

    fun dismissFromParent(alertId: String? = null) {
        mainHandler.post {
            if (alertId == null || alertId == currentAlertId) {
                dismissInternal(sendAck = true, dismissedBy = "parent_clear")
            }
        }
    }

    fun shutdown() {
        mainHandler.post { dismissInternal(sendAck = false, dismissedBy = "parent_clear") }
        runCatching {
            tts?.stop()
            tts?.shutdown()
        }
        tts = null
    }

    private fun buildSoftBannerView(alert: AlertPayload): View {
        val wrapper = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(8), dp(16), dp(8))
        }
        val card = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(16), dp(20), dp(14))
            background = GradientDrawable().apply {
                cornerRadius = dp(20).toFloat()
                setColor(Color.parseColor("#FA111827"))
                setStroke(dp(2), Color.parseColor("#38BDF8"))
            }
            elevation = dp(14).toFloat()
        }

        val eyebrow = TextView(context).apply {
            text = "FAMILY CHECK-IN"
            setTextColor(Color.parseColor("#38BDF8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setTypeface(null, Typeface.BOLD)
            setPadding(0, 0, 0, dp(4))
        }
        val title = TextView(context).apply {
            text = alert.title
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 19f)
            setTypeface(null, Typeface.BOLD)
        }
        val body = TextView(context).apply {
            text = alert.body
            setTextColor(Color.parseColor("#D6E0F0"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setPadding(0, dp(4), 0, dp(10))
        }
        val timerLabel = TextView(context).apply {
            tag = TAG_TIMER_TEXT
            text = formatSeconds(alert.durationSec)
            setTextColor(Color.parseColor("#93C5FD"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        }
        val progress = ProgressBar(context, null, android.R.attr.progressBarStyleHorizontal).apply {
            tag = TAG_PROGRESS
            max = alert.durationSec.coerceAtLeast(1)
            progress = alert.durationSec.coerceAtLeast(1)
            progressTintList = ColorStateList.valueOf(Color.parseColor("#38BDF8"))
            progressBackgroundTintList = ColorStateList.valueOf(Color.parseColor("#334155"))
        }
        val ackBtn = Button(context).apply {
            text = "Got It"
            setTextColor(Color.WHITE)
            setPadding(dp(20), 0, dp(20), 0)
            background = GradientDrawable().apply {
                cornerRadius = dp(12).toFloat()
                setColor(Color.parseColor("#3B82F6"))
            }
            setOnClickListener { dismissInternal(sendAck = true, dismissedBy = "child_button") }
        }

        card.addView(eyebrow)
        card.addView(title)
        card.addView(body)
        card.addView(timerLabel)
        card.addView(progress, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(6)).apply {
            topMargin = dp(4)
        })
        card.addView(ackBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(42)).apply {
            topMargin = dp(12)
            gravity = Gravity.END
        })
        wrapper.addView(card)
        return wrapper
    }

    private fun buildHardModalView(alert: AlertPayload): View {
        val scrim = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(Color.parseColor("#EB080C14"))
            setPadding(dp(28), dp(28), dp(28), dp(28))
            isClickable = true
            isFocusable = true
        }

        val card = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(26), dp(26), dp(26), dp(24))
            background = GradientDrawable().apply {
                cornerRadius = dp(24).toFloat()
                setColor(Color.parseColor("#131A26"))
                setStroke(dp(2), Color.parseColor("#EF4444"))
            }
        }

        val badge = TextView(context).apply {
            text = "FAMILY CHECK-IN"
            setTextColor(Color.parseColor("#FCA5A5"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTypeface(null, Typeface.BOLD)
        }
        val title = TextView(context).apply {
            text = alert.title
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 26f)
            setTypeface(null, Typeface.BOLD)
            gravity = Gravity.CENTER
            setPadding(0, dp(10), 0, dp(8))
        }
        val body = TextView(context).apply {
            text = alert.body
            setTextColor(Color.parseColor("#DCE6F5"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, dp(18))
        }
        val timerText = TextView(context).apply {
            tag = TAG_TIMER_TEXT
            text = formatSeconds(alert.durationSec)
            setTextColor(Color.parseColor("#F59E0B"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            setTypeface(null, Typeface.BOLD)
        }
        val progress = ProgressBar(context, null, android.R.attr.progressBarStyleHorizontal).apply {
            tag = TAG_PROGRESS
            max = alert.durationSec.coerceAtLeast(1)
            progress = alert.durationSec.coerceAtLeast(1)
            progressTintList = ColorStateList.valueOf(Color.parseColor("#F59E0B"))
            progressBackgroundTintList = ColorStateList.valueOf(Color.parseColor("#334155"))
        }

        val ackButton = Button(context).apply {
            text = "Got It"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            background = GradientDrawable().apply {
                cornerRadius = dp(14).toFloat()
                setColor(Color.parseColor("#22C55E"))
            }
            setOnClickListener { dismissInternal(sendAck = true, dismissedBy = "child_button") }
        }

        // Local Parent PIN unlock row
        val pinRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, dp(14), 0, 0)
        }
        val pinInput = EditText(context).apply {
            hint = "Parent PIN"
            setHintTextColor(Color.parseColor("#6B7280"))
            setTextColor(Color.WHITE)
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
            minWidth = dp(110)
        }
        val pinBtn = Button(context).apply {
            text = "PIN Unlock"
            setTextColor(Color.parseColor("#CBD5E1"))
            setBackgroundColor(Color.TRANSPARENT)
            setOnClickListener {
                if (verifyPin(pinInput.text.toString())) {
                    dismissInternal(sendAck = true, dismissedBy = "pin")
                } else {
                    pinInput.error = "Wrong PIN"
                }
            }
        }
        pinRow.addView(pinInput)
        pinRow.addView(pinBtn)

        card.addView(badge)
        card.addView(title)
        card.addView(body)
        card.addView(timerText)
        card.addView(progress, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(8)).apply {
            topMargin = dp(8)
            bottomMargin = dp(20)
        })
        card.addView(ackButton, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(52)))
        card.addView(pinRow)

        scrim.addView(card, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        return scrim
    }

    private fun startCountdown(alert: AlertPayload, root: View) {
        val totalSec = alert.durationSec.coerceAtLeast(1)
        val endTime = System.currentTimeMillis() + totalSec * 1000L
        val timerView = root.findViewWithTag<TextView>(TAG_TIMER_TEXT)
        val progressBar = root.findViewWithTag<ProgressBar>(TAG_PROGRESS)

        val tick = object : Runnable {
            override fun run() {
                if (currentView !== root) return
                val remSec = ((endTime - System.currentTimeMillis()) / 1000L).toInt().coerceAtLeast(0)
                timerView?.text = if (remSec > 0) "Time remaining: ${formatSeconds(remSec)}" else "Time's up"
                progressBar?.progress = remSec
                if (remSec <= 0) {
                    if (!alert.requireAck) {
                        dismissInternal(sendAck = true, dismissedBy = "timeout")
                    }
                } else {
                    mainHandler.postDelayed(this, 1000L)
                }
            }
        }
        countdownRunnable = tick
        mainHandler.post(tick)
    }

    private fun playSoundAndTts(alert: AlertPayload) {
        if (alert.soundProfile != "silent") {
            runCatching {
                val tone = if (alert.soundProfile == "urgent") {
                    ToneGenerator.TONE_CDMA_ALERT_CALL_GUARD
                } else {
                    ToneGenerator.TONE_PROP_BEEP2
                }
                val tg = ToneGenerator(AudioManager.STREAM_NOTIFICATION, 85)
                tg.startTone(tone, 450)
                mainHandler.postDelayed({ runCatching { tg.release() } }, 700L)
            }
        }
        val speech = alert.ttsText?.takeIf { it.isNotBlank() }
        if (speech != null && ttsReady) {
            runCatching {
                tts?.speak(speech, TextToSpeech.QUEUE_FLUSH, null, alert.alertId)
            }
        }
    }

    private fun dismissInternal(sendAck: Boolean, dismissedBy: String) {
        countdownRunnable?.let { mainHandler.removeCallbacks(it) }
        countdownRunnable = null

        val alertId = currentAlertId
        currentAlertId = null

        currentView?.let { v ->
            runCatching { wm.removeViewImmediate(v) }
        }
        currentView = null

        if (sendAck && !alertId.isNullOrBlank()) {
            onAck(
                AlertAckPayload(
                    alertId = alertId,
                    ackTs = System.currentTimeMillis(),
                    dismissedBy = dismissedBy,
                ),
            )
        }
    }

    private fun dp(value: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value.toFloat(), context.resources.displayMetrics).toInt()

    private fun formatSeconds(sec: Int): String {
        val m = sec / 60
        val s = sec % 60
        return if (m > 0) String.format(Locale.US, "%d:%02d", m, s) else "${s}s"
    }

    companion object {
        private const val TAG_TIMER_TEXT = "kc_timer_text"
        private const val TAG_PROGRESS = "kc_progress"
    }
}

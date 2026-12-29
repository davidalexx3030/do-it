package app.idive

import android.animation.ArgbEvaluator
import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RadialGradient
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.text.TextUtils
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

/** Minimal, clear pill states — IDLE and WAKE collapse into a sleek 44dp orb with zero text clutter. */
enum class AgentState(val color: Int, val labelRes: Int) {
    IDLE(0xFF475569.toInt(), 0),
    WAKE(0xFF6366F1.toInt(), 0),
    LISTENING(0xFF8B5CF6.toInt(), R.string.state_listening),
    FOLLOW_UP(0xFF06B6D4.toInt(), R.string.state_follow_up),
    HEARING(0xFFA855F7.toInt(), R.string.state_listening),
    FINISHING(0xFFA855F7.toInt(), R.string.state_processing),
    THINKING(0xFFF59E0B.toInt(), R.string.state_thinking),
    ACTING(0xFF10B981.toInt(), R.string.state_acting),
    WAITING(0xFFEF4444.toInt(), R.string.state_confirm),
    RECORDING(0xFFDC2626.toInt(), R.string.state_recording),
    DONE(0xFF10B981.toInt(), R.string.state_done),
    ;

    /** Mic states that pop the pill down from the camera notch. */
    val popsFromNotch: Boolean get() = this == LISTENING || this == WAKE || this == HEARING || this == FOLLOW_UP
}

/**
 * Skydive-grade accessibility overlay suite (zero "draw over other apps" permission needed):
 * 1. Full-screen touch-transparent Canvas: expressive edge-flipping cursor, tap ripples, rings, boxes, arrows,
 *    contrast-rimmed vector ink strokes, status bubble, and silky-smooth non-resizing capsule pill.
 * 2. Fixed-size Pill Touch Target: tap to talk/stop, swipe-left for inline Command/Mode bar, drag anywhere (the spot sticks), long-press to end.
 * 3. Smart Anchored Movable Answer Card with Follow-up, Copy & Neural Speak.
 * 4. Inline Quick Command & Mic Mode Bar (type or switch Smart PTT / Live / Silent over any app).
 * 5. Risky-Action Confirm Card with Yes/No buttons.
 */
class Overlay(private val svc: AgentService) {
    private val wm = svc.getSystemService(WindowManager::class.java)
    private val main = Handler(Looper.getMainLooper())
    private val density = svc.resources.displayMetrics.density
    private fun dp(v: Float) = v * density

    private val canvasView = CanvasView(svc)
    private val pill = PillView(svc)
    private var shown = false
    private var pillParams: WindowManager.LayoutParams? = null
    private var confirmCard: View? = null
    private var confirmAnimator: ValueAnimator? = null
    private var confirmTick: Runnable? = null
    private var answerCard: View? = null
    private var compactAnswer: View? = null
    private var compactText: TextView? = null
    private var compactLast: String? = null
    private var commandBar: View? = null
    private var endPill: View? = null
    private var popAnim: ValueAnimator? = null

    private val notchListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        when (key) {
            "notch_offset_x", "notch_offset_y" -> repositionHud()
            "notch_transparency" -> main.post {
                if (shown) canvasView.invalidate()
                refreshCompactStyle()
            }
            "keep_screen_awake" -> main.post { applyKeepAwakeFlag() }
        }
    }

    private var canvasParams: WindowManager.LayoutParams? = null

    /** Toggle FLAG_KEEP_SCREEN_ON on the live canvas window (settings switch, applied instantly). */
    private fun applyKeepAwakeFlag() {
        val lp = canvasParams ?: return
        val f = lp.flags
        lp.flags = if (svc.prefs.keepScreenAwake) f or WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
        else f and WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON.inv()
        runCatching { wm.updateViewLayout(canvasView, lp) }
    }

    /** Bottom edge of the camera notch / status bar — the HUD anchors just below it by default. */
    private val hudTopPx: Int by lazy {
        val ins = runCatching { wm.currentWindowMetrics.windowInsets }.getOrNull()
        val cut = ins?.let { runCatching { it.getInsets(WindowInsets.Type.displayCutout()).top }.getOrNull() } ?: 0
        val bar = ins?.let { runCatching { it.getInsets(WindowInsets.Type.statusBars()).top }.getOrNull() } ?: 0
        maxOf(cut, bar, dp(28f).toInt())
    }

    private fun hudCenterX() = svc.screen.size().first / 2 + svc.prefs.notchOffsetX
    private fun hudPillY() = hudTopPx + dp(6f).toInt() + svc.prefs.notchOffsetY

    /** Park the mic pill under the notch; with pop = true it slides down from the notch with a bounce. */
    private fun applyPillLayout(pop: Boolean) {
        val lp = pillParams ?: return
        val targetY = hudPillY()
        lp.gravity = Gravity.TOP or Gravity.START
        lp.x = (hudCenterX() - lp.width / 2).coerceAtLeast(dp(4f).toInt())
        popAnim?.cancel()
        if (!pop) {
            lp.y = targetY
            runCatching { wm.updateViewLayout(pill, lp) }
            canvasView.invalidate()
            return
        }
        lp.y = targetY - dp(PILL_H + 30f).toInt()
        runCatching { wm.updateViewLayout(pill, lp) }
        popAnim = ValueAnimator.ofInt(lp.y, targetY).apply {
            duration = 520
            interpolator = android.view.animation.OvershootInterpolator(1.7f)
            addUpdateListener {
                val l = pillParams ?: return@addUpdateListener
                l.y = it.animatedValue as Int
                runCatching { wm.updateViewLayout(pill, l) }
                canvasView.invalidate()
            }
            start()
        }
    }

    /** Grow / shrink the pill touch window so taps track the capsule as its label changes. */
    private fun resizePillWindow(capW: Float) {
        val lp = pillParams ?: return
        val w = (capW + dp(10f)).toInt()
        if (w == lp.width) return
        // Keep whatever spot the capsule sits on (dragged or not) — only the size changes.
        val cx = lp.x + lp.width / 2
        lp.width = w
        lp.x = (cx - w / 2).coerceAtLeast(dp(4f).toInt())
        runCatching { wm.updateViewLayout(pill, lp) }
    }

    private fun repositionHud() = main.post { if (shown) applyPillLayout(pop = false) }

    /** Remember where the user dragged the capsule — the canvas anchor, the reply window and the card all hang off it. */
    private fun persistPillPosition() {
        val lp = pillParams ?: return
        val (sw, _) = svc.screen.size()
        svc.prefs.notchOffsetX = (lp.x + lp.width / 2) - sw / 2
        svc.prefs.notchOffsetY = lp.y - (hudTopPx + dp(6f).toInt())
        repositionHud()
    }

    /** 1.0 = solid; 0.4 = glassy at the 60% cap. Fades the notch HUD fills (capsule + chat clouds). */
    private fun hudScale(): Float = (100 - svc.prefs.notchTransparency) / 100f

    /** Scales a fill color's alpha by the user's notch-transparency setting. */
    private fun hudAlpha(argb: Int): Int = Color.argb(
        (Color.alpha(argb) * hudScale()).toInt().coerceIn(0, 255),
        Color.red(argb), Color.green(argb), Color.blue(argb),
    )

    fun show() {
        if (shown) return
        shown = true
        dismissEndPill()
        canvasView.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        pill.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        var canvasFlags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
        if (svc.prefs.keepScreenAwake) canvasFlags = canvasFlags or WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
        val full = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            canvasFlags,
            PixelFormat.TRANSLUCENT,
        ).apply {
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            setFitInsetsTypes(0)
            title = "PhoneDive canvas"
        }
        canvasParams = full
        wm.addView(canvasView, full)
        pillParams = WindowManager.LayoutParams(
            dp(PILL_H + 12f).toInt(), dp(PILL_H).toInt(), WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            setFitInsetsTypes(0)
            title = "PhoneDive pill"
        }
        wm.addView(pill, pillParams)
        pill.onCapsuleWidth = { resizePillWindow(it) }
        svc.prefs.store.registerOnSharedPreferenceChangeListener(notchListener)
        applyPillLayout(pop = true)
    }

    fun hide() {
        if (!shown) return
        shown = false
        popAnim?.cancel()
        runCatching { svc.prefs.store.unregisterOnSharedPreferenceChangeListener(notchListener) }
        runCatching { wm.removeView(canvasView) }
        runCatching { wm.removeView(pill) }
        hideConfirm()
        hideAnswer()
        hideCommandBar()
        canvasView.reset()
    }

    /** Non-interactive 5-second session-end pill that outlives VoiceService (Joyride pattern). */
    fun showEndPill(message: String, durationMs: Long = 5_000L) = main.post {
        hide()
        dismissEndPill()
        if (!svc.isDeviceInteractiveAndUnlocked()) return@post
        val notice = TextView(svc).apply {
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            background = GradientDrawable().apply {
                setColor(0xF0101014.toInt())
                cornerRadius = dp(24f)
                setStroke(maxOf(1, dp(1f).toInt()), 0x55FFFFFF)
            }
            text = message
            textSize = 13.5f
            setTextColor(Color.WHITE)
            setPadding(dp(16f).toInt(), dp(8f).toInt(), dp(16f).toInt(), dp(8f).toInt())
            gravity = Gravity.CENTER
        }
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = (hudTopPx + dp(8f)).toInt()
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            title = "PhoneDive session end"
        }
        runCatching {
            wm.addView(notice, lp)
            endPill = notice
            notice.postDelayed({ if (endPill === notice) dismissEndPill() }, durationMs)
        }.onFailure { L.w(AgentService.TAG, "end message not shown: ${it.message}") }
    }

    private fun dismissEndPill() {
        val view = endPill ?: return
        endPill = null
        runCatching { if (view.parent != null) wm.removeViewImmediate(view) }
    }

    // ---- Smart Anchored Movable Answer Card (ported from Freedive AnswerPlacement + AnswerOverlay) ----

    @SuppressLint("ClickableViewAccessibility")
    fun showAnswer(text: String, anchorBounds: Rect? = null, onFollowUp: (String) -> Unit) = main.post {
        if (svc.prefs.chatAtNotch) {
            // Default: one small floating reply window out of the capsule — reply inside it, no history.
            showCompactAnswer(text, onFollowUp)
            return@post
        }
        hideAnswerNow()
        val uiRes = Strings.of(svc, svc.prefs)
        val uiRtl = Strings.isRtl(svc.prefs.appLanguage)
        val textRtl = Words.hasArabic(text)
        val (sw, sh) = svc.screen.size()
        val box = LinearLayout(svc).apply {
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            orientation = LinearLayout.VERTICAL
            val pad = dp(14f).toInt()
            setPadding(pad, dp(10f).toInt(), pad, pad)
            background = GradientDrawable().apply {
                setColor(hudAlpha(0xF4FFFFFF.toInt()))
                setStroke(dp(1f).toInt(), 0x668B5CF6)
                cornerRadius = dp(26f)
            }
            layoutDirection = if (uiRtl) View.LAYOUT_DIRECTION_RTL else View.LAYOUT_DIRECTION_LTR
        }

        // Minimal draggable header with hairline grab pill + Copy / Speak / Close.
        val header = LinearLayout(svc).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val grab = View(svc).apply {
            background = GradientDrawable().apply { setColor(0x558B5CF6); cornerRadius = dp(3f) }
        }
        val grabWrap = LinearLayout(svc).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(grab, LinearLayout.LayoutParams(dp(34f).toInt(), dp(4f).toInt()))
            layoutParams = LinearLayout.LayoutParams(0, dp(24f).toInt(), 1f)
        }
        fun smallBtn(label: String, onClick: () -> Unit) = TextView(svc).apply {
            this.text = label
            textSize = 12f
            setTextColor(0xFF6D5FA8.toInt())
            setPadding(dp(10f).toInt(), dp(5f).toInt(), dp(10f).toInt(), dp(5f).toInt())
            background = GradientDrawable().apply { setColor(0x148B5CF6); cornerRadius = dp(10f) }
            setOnClickListener { onClick() }
        }
        header.addView(grabWrap)
        header.addView(smallBtn(uiRes.getString(R.string.btn_copy)) {
            svc.getSystemService(ClipboardManager::class.java)?.setPrimaryClip(ClipData.newPlainText("PhoneDive", text))
            Toast.makeText(svc, uiRes.getString(R.string.toast_copied), Toast.LENGTH_SHORT).show()
        })
        header.addView(View(svc), LinearLayout.LayoutParams(dp(6f).toInt(), 1))
        header.addView(smallBtn(uiRes.getString(R.string.btn_speak)) { svc.voice.say(text, force = true) })
        header.addView(View(svc), LinearLayout.LayoutParams(dp(6f).toInt(), 1))
        header.addView(smallBtn("✕") { hideAnswer() })
        box.addView(header)

        // Scrollable answer body.
        val scroll = ScrollView(svc).apply {
            isVerticalScrollBarEnabled = true
            addView(TextView(svc).apply {
                this.text = text
                textSize = 16f
                setTextColor(0xFF241638.toInt())
                setLineSpacing(dp(3f), 1f)
                setPadding(0, dp(8f).toInt(), 0, dp(8f).toInt())
                textDirection = if (textRtl) View.TEXT_DIRECTION_RTL else View.TEXT_DIRECTION_LTR
            })
        }
        box.addView(scroll, LinearLayout.LayoutParams(-1, -2).apply {
            topMargin = dp(4f).toInt()
        })

        // Inline follow-up row.
        val followRow = LinearLayout(svc).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val input = EditText(svc).apply {
            hint = uiRes.getString(R.string.hint_follow_up)
            setHintTextColor(0xFF9A8FC0.toInt())
            setTextColor(0xFF241638.toInt())
            textSize = 14f
            isSingleLine = true
            imeOptions = EditorInfo.IME_ACTION_SEND
            setPadding(dp(12f).toInt(), dp(8f).toInt(), dp(12f).toInt(), dp(8f).toInt())
            background = GradientDrawable().apply { setColor(0x1A8B5CF6); cornerRadius = dp(12f) }
        }
        val sendBtn = TextView(svc).apply {
            this.text = uiRes.getString(R.string.btn_send)
            textSize = 13f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.WHITE)
            setPadding(dp(14f).toInt(), dp(9f).toInt(), dp(14f).toInt(), dp(9f).toInt())
            background = GradientDrawable().apply { setColor(0xFF8B5CF6.toInt()); cornerRadius = dp(14f) }
            setOnClickListener {
                val q = input.text.toString().trim()
                if (q.isNotEmpty()) { hideAnswer(); onFollowUp(q) }
            }
        }
        input.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEND) { sendBtn.performClick(); true } else false
        }
        followRow.addView(input, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dp(8f).toInt() })
        followRow.addView(sendBtn)
        box.addView(followRow, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6f).toInt() })

        // The card always hangs directly under the notch capsule — part of the notch, never a floating dialog.
        val params = WindowManager.LayoutParams(
            (sw * 0.92f).toInt(), WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = (hudPillY() + dp(PILL_H + 14f)).toInt()
            softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_PAN
            title = "PhoneDive answer"
        }

        // Drag header to reposition anywhere vertically.
        var startY = 0; var downY = 0f
        header.setOnTouchListener { _, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> { downY = ev.rawY; startY = params.y; true }
                MotionEvent.ACTION_MOVE -> {
                    params.y = (startY + (ev.rawY - downY)).toInt().coerceIn(hudPillY(), sh - dp(160f).toInt())
                    runCatching { wm.updateViewLayout(box, params) }
                    true
                }
                else -> false
            }
        }
        runCatching { wm.addView(box, params); answerCard = box }
        // Rain down from the notch like the reply cloud it is.
        val target = params.y
        val start = (target - dp(80f).toInt()).coerceAtLeast(-dp(40f).toInt())
        params.y = start
        box.alpha = 0f
        runCatching { wm.updateViewLayout(box, params) }
        ValueAnimator.ofInt(start, target).apply {
            duration = 460
            interpolator = android.view.animation.OvershootInterpolator(1.4f)
            addUpdateListener {
                params.y = it.animatedValue as Int
                box.alpha = (it.animatedFraction * 2f).coerceIn(0f, 1f)
                runCatching { wm.updateViewLayout(box, params) }
            }
            start()
        }
    }

    /**
     * Small floating reply window that rains out of the capsule (chat-at-notch ON):
     * the answer with an inline follow-up box to reply right inside it. Exactly one
     * at a time — a streamed continuation grows it in place, a new answer replaces it,
     * and there is no history feed.
     */
    private fun showCompactAnswer(text: String, onFollowUp: (String) -> Unit) {
        val t = text.trim()
        if (t.isEmpty()) return
        val prev = compactLast
        if (compactAnswer != null && prev != null && t.length > prev.length && t.startsWith(prev)) {
            compactText?.text = t // streamed continuation — grow in place, keep focus
            compactLast = t
            return
        }
        hideAnswerNow()
        android.util.Log.i("idive", "compact: showing bubble t=${'$'}{t.length}ch shown=$shown pillParams=${'$'}{pillParams != null}")
        val uiRes = Strings.of(svc, svc.prefs)
        val textRtl = Words.hasArabic(t)
        val (sw, sh) = svc.screen.size()
        val boxW = minOf((sw * 0.92f).toInt(), dp(380f).toInt())
        // The bubble hangs off wherever the capsule actually sits — parked under the notch or dragged anywhere.
        val capLp = pillParams
        val capsuleCx = capLp?.let { it.x + it.width / 2 } ?: hudCenterX()

        val box = LinearLayout(svc).apply {
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            orientation = LinearLayout.VERTICAL
            val pad = dp(12f).toInt()
            setPadding(pad, dp(10f).toInt(), pad, dp(10f).toInt())
            layoutDirection = if (Strings.isRtl(svc.prefs.appLanguage)) View.LAYOUT_DIRECTION_RTL else View.LAYOUT_DIRECTION_LTR
        }
        styleCompactBox(box)
        // Close option top-right: dismiss the notch chat in place.
        val topRow = LinearLayout(svc).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.END }
        topRow.addView(TextView(svc).apply {
            this.text = "✕"; textSize = 11f; setTypeface(typeface, Typeface.BOLD)
            setTextColor(0xFFEDE9FF.toInt()); gravity = Gravity.CENTER
            setPadding(dp(8f).toInt(), dp(4f).toInt(), dp(8f).toInt(), dp(4f).toInt())
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(0x33FFFFFF) }
            setOnClickListener { hideAnswer() }
        }, LinearLayout.LayoutParams(-2, -2).apply { bottomMargin = dp(2f).toInt() })
        box.addView(topRow, LinearLayout.LayoutParams(-1, -2))

        val tv = TextView(svc).apply {
            this.text = t
            textSize = 14.5f
            setTextColor(0xFFF5F5F7.toInt())
            setLineSpacing(dp(2f), 1f)
            maxWidth = boxW - dp(24f).toInt()
            textDirection = if (textRtl) View.TEXT_DIRECTION_RTL else View.TEXT_DIRECTION_LTR
        }
        box.addView(tv)
        // The reply box lives right inside the window — type there, send, done.
        val followRow = LinearLayout(svc).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val input = EditText(svc).apply {
            hint = uiRes.getString(R.string.hint_follow_up)
            setHintTextColor(0xFF9A93B8.toInt())
            setTextColor(0xFFF5F5F7.toInt())
            textSize = 13f
            isSingleLine = true
            imeOptions = EditorInfo.IME_ACTION_SEND
            setPadding(dp(10f).toInt(), dp(7f).toInt(), dp(10f).toInt(), dp(7f).toInt())
            background = GradientDrawable().apply { setColor(0x1A8B5CF6); cornerRadius = dp(11f) }
        }
        val sendBtn = TextView(svc).apply {
            this.text = uiRes.getString(R.string.btn_send)
            textSize = 12f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.WHITE)
            setPadding(dp(12f).toInt(), dp(8f).toInt(), dp(12f).toInt(), dp(8f).toInt())
            background = GradientDrawable().apply { setColor(0xFF8B5CF6.toInt()); cornerRadius = dp(13f) }
            setOnClickListener {
                val q = input.text.toString().trim()
                if (q.isNotEmpty()) { hideAnswer(); onFollowUp(q) }
            }
        }
        input.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEND) { sendBtn.performClick(); true } else false
        }
        followRow.addView(input, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dp(8f).toInt() })
        followRow.addView(sendBtn)
        box.addView(followRow, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8f).toInt() })

        // Neck of the bubble: a black droplet joining this window to the capsule circle above it,
        // so the reply reads as one bubble growing out of the main notch.
        val root = FrameLayout(svc).apply {
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            clipChildren = false
        }
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = (capsuleCx - boxW / 2).coerceIn(dp(6f).toInt(), sw - boxW - dp(6f).toInt())
            // Hang just under the capsule; clamp up when the capsule sits near the bottom edge.
            y = (hudPillY() + dp(PILL_H + 6f).toInt()).coerceAtMost((sh - dp(150f).toInt()).coerceAtLeast(dp(56f).toInt()))
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_PAN
            title = "PhoneDive compact answer"
        }
        var tailLeft = boxW / 2 - dp(9f).toInt()
        val tail = View(svc).apply {
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        }
        styleCompactTail(tail)
        root.addView(tail, FrameLayout.LayoutParams(dp(18f).toInt(), dp(24f).toInt(), Gravity.TOP or Gravity.START).apply {
            leftMargin = tailLeft
        })
        root.addView(box, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.START).apply {
            topMargin = dp(18f).toInt()
        })
        runCatching { wm.addView(root, params) }
            .onFailure { android.util.Log.w("idive", "compact: addView failed", it) }
        android.util.Log.i("idive", "compact: bubble added y=${'$'}{params.y}")
        compactAnswer = root; compactText = tv; compactLast = t

        // Bubble popping out of the notch: grow from the neck point and overshoot into place.
        val startY = hudPillY() + dp(PILL_H - 4f).toInt()
        val target = params.y
        params.y = startY
        root.alpha = 0f
        runCatching { wm.updateViewLayout(root, params) }
        root.post {
            // Snap the window onto the capsule and center the neck under it so bubble + tail read as one.
            val w = root.width
            params.x = (capsuleCx - w / 2).coerceIn(dp(6f).toInt(), sw - w - dp(6f).toInt())
            tailLeft = (capsuleCx - params.x - dp(9f).toInt()).coerceIn(dp(14f).toInt(), w - dp(32f).toInt())
            (tail.layoutParams as FrameLayout.LayoutParams).leftMargin = tailLeft
            root.pivotX = (tailLeft + dp(9f)).toFloat()
            root.pivotY = 0f
            runCatching { wm.updateViewLayout(root, params) }
        }
        ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 420
            interpolator = android.view.animation.OvershootInterpolator(1.6f)
            addUpdateListener {
                val f = it.animatedFraction
                params.y = (startY + (target - startY) * f).toInt()
                root.alpha = (f * 2f).coerceIn(0f, 1f)
                root.scaleX = 0.35f + 0.65f * f
                root.scaleY = root.scaleX
                runCatching { wm.updateViewLayout(root, params) }
            }
            start()
        }
    }

    /** Black glassy fill of the notch bubble window — re-applied live when the transparency bar moves. */
    private fun styleCompactBox(box: LinearLayout) {
        box.background = GradientDrawable().apply {
            setColor(hudAlpha(0xF8101014.toInt()))
            setStroke(dp(1f).toInt(), hudAlpha(0x668B5CF6))
            cornerRadius = dp(20f)
        }
    }

    /** The bubble's neck droplet — same black glass so window + tail read as one bubble. */
    private fun styleCompactTail(tail: View) {
        tail.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(hudAlpha(0xF8101014.toInt()))
            setStroke(dp(1f).toInt(), hudAlpha(0x668B5CF6))
        }
    }

    /** Transparency bar moved: repaint the open notch bubble live and pop it so the change is visible. */
    private fun refreshCompactStyle() {
        val root = compactAnswer as? FrameLayout ?: return
        main.post {
            styleCompactTail(root.getChildAt(0))
            (root.getChildAt(1) as? LinearLayout)?.let { styleCompactBox(it) }
            popCompact()
        }
    }

    /** Little overshoot bounce that draws the eye to the re-painted bubble. */
    private fun popCompact() {
        val root = compactAnswer ?: return
        root.pivotY = 0f
        ValueAnimator.ofFloat(0.8f, 1f).apply {
            duration = 340
            interpolator = android.view.animation.OvershootInterpolator(2.2f)
            addUpdateListener {
                root.scaleX = it.animatedFraction
                root.scaleY = it.animatedFraction
            }
            start()
        }
    }

    private fun hideAnswerNow() {
        answerCard?.let { runCatching { wm.removeView(it) } }
        answerCard = null
        compactAnswer?.let { runCatching { wm.removeView(it) } }
        compactAnswer = null
        compactText = null
        compactLast = null
    }

    fun hideAnswer() = main.post { hideAnswerNow() }

    /** The card takes the focus from the app below it. Returns true when a card was open. */
    suspend fun closeAnswer(): Boolean = withContext(Dispatchers.Main) {
        val open = answerCard != null || compactAnswer != null
        hideAnswerNow()
        open
    }

    // ---- Inline Command & Mic-Mode Bar (swipe pill left OR tap pill in Silent Type mode) ----

    fun toggleCommandBar() = main.post { if (commandBar != null) hideCommandBarNow() else showCommandBarNow() }
    fun showCommandBar() = main.post { showCommandBarNow() }
    fun hideCommandBar() = main.post { hideCommandBarNow() }

    private fun hideCommandBarNow() {
        commandBar?.let { runCatching { wm.removeView(it) } }
        commandBar = null
    }

    private fun showCommandBarNow() {
        hideCommandBarNow()
        val uiRes = Strings.of(svc, svc.prefs)
        val uiRtl = Strings.isRtl(svc.prefs.appLanguage)
        val (sw, _) = svc.screen.size()
        val box = LinearLayout(svc).apply {
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            orientation = LinearLayout.VERTICAL
            val pad = dp(14f).toInt()
            setPadding(pad, dp(12f).toInt(), pad, pad)
            background = GradientDrawable().apply {
                setColor(0xF5241638.toInt())
                setStroke(dp(1f).toInt(), 0x668B5CF6)
                cornerRadius = dp(22f)
            }
            layoutDirection = if (uiRtl) View.LAYOUT_DIRECTION_RTL else View.LAYOUT_DIRECTION_LTR
        }

        // Row 1: 1-Tap Mic Mode Switcher (Smart PTT / Hands-Free Live / Silent Type) + Clear + Close.
        val modes = LinearLayout(svc).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        fun modeChip(id: String, label: String): TextView {
            val active = svc.prefs.micMode == id
            return TextView(svc).apply {
                text = label; textSize = 12f
                setTypeface(typeface, if (active) Typeface.BOLD else Typeface.NORMAL)
                setTextColor(if (active) Color.WHITE else 0xFFA79BC4.toInt())
                setPadding(dp(10f).toInt(), dp(6f).toInt(), dp(10f).toInt(), dp(6f).toInt())
                background = GradientDrawable().apply {
                    setColor(if (active) 0xFF8B5CF6.toInt() else 0xFF241638.toInt())
                    cornerRadius = dp(14f)
                }
                setOnClickListener {
                    svc.prefs.micMode = id
                    svc.applySettings()
                    hideCommandBarNow()
                    agentText(when (id) {
                        "smart" -> uiRes.getString(R.string.overlay_mode_smart)
                        "wake" -> uiRes.getString(R.string.overlay_mode_wake)
                        "live" -> uiRes.getString(R.string.overlay_mode_live)
                        else -> uiRes.getString(R.string.overlay_mode_type)
                    }, 1600)
                }
            }
        }
        modes.addView(modeChip("smart", uiRes.getString(R.string.overlay_chip_smart)))
        modes.addView(View(svc), LinearLayout.LayoutParams(dp(5f).toInt(), 1))
        modes.addView(modeChip("wake", uiRes.getString(R.string.overlay_chip_wake)))
        modes.addView(View(svc), LinearLayout.LayoutParams(dp(5f).toInt(), 1))
        modes.addView(modeChip("live", uiRes.getString(R.string.overlay_chip_live)))
        modes.addView(View(svc), LinearLayout.LayoutParams(dp(5f).toInt(), 1))
        modes.addView(modeChip("type", uiRes.getString(R.string.overlay_chip_type)))
        modes.addView(View(svc), LinearLayout.LayoutParams(0, 1, 1f))
        modes.addView(TextView(svc).apply {
            text = "✕"; textSize = 15f; setTextColor(0xFFA79BC4.toInt()); setPadding(dp(8f).toInt(), dp(4f).toInt(), dp(4f).toInt(), dp(4f).toInt())
            setOnClickListener { hideCommandBarNow() }
        })
        box.addView(modes)

        // Row 2: Type any command over any app.
        val row = LinearLayout(svc).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val input = EditText(svc).apply {
            hint = uiRes.getString(R.string.hint_type_command)
            setHintTextColor(0xFFA79BC4.toInt())
            setTextColor(Color.WHITE)
            textSize = 15f
            isSingleLine = true
            imeOptions = EditorInfo.IME_ACTION_GO
            setPadding(dp(12f).toInt(), dp(10f).toInt(), dp(12f).toInt(), dp(10f).toInt())
            background = GradientDrawable().apply { setColor(0xFF241638.toInt()); cornerRadius = dp(14f) }
        }
        val goBtn = TextView(svc).apply {
            text = uiRes.getString(R.string.btn_run)
            textSize = 14f; setTypeface(typeface, Typeface.BOLD); setTextColor(Color.WHITE)
            setPadding(dp(16f).toInt(), dp(10f).toInt(), dp(16f).toInt(), dp(10f).toInt())
            background = GradientDrawable().apply { setColor(0xFF10B981.toInt()); cornerRadius = dp(14f) }
            setOnClickListener {
                val cmd = input.text.toString().trim()
                hideCommandBarNow()
                if (cmd.isNotEmpty()) svc.agent.handle(cmd)
            }
        }
        input.setOnEditorActionListener { _, id, _ ->
            if (id == EditorInfo.IME_ACTION_GO || id == EditorInfo.IME_ACTION_DONE) { goBtn.performClick(); true } else false
        }
        row.addView(input, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dp(8f).toInt() })
        row.addView(goBtn)
        box.addView(row, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10f).toInt() })

        val params = WindowManager.LayoutParams(
            (sw * 0.94f).toInt(), WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            y = dp(90f).toInt()
            softInputMode = WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE or WindowManager.LayoutParams.SOFT_INPUT_ADJUST_PAN
            title = "PhoneDive command bar"
        }
        runCatching { wm.addView(box, params); commandBar = box; input.requestFocus() }
    }

    // ---- Confirm Card (Skydive-style 6s auto-proceed countdown or manual explicit confirm for passwords) ----

    fun showConfirm(question: String, yes: String, no: String, autoProceedSec: Int = 6) = main.post {
        hideConfirmNow()
        val uiRes = Strings.of(svc, svc.prefs)
        val rtl = Words.hasArabic(question) || Strings.isRtl(svc.prefs.appLanguage)
        val isAuto = autoProceedSec > 0
        val box = LinearLayout(svc).apply {
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            orientation = LinearLayout.VERTICAL
            val pad = dp(16f).toInt(); setPadding(pad, pad, pad, dp(12f).toInt())
            background = GradientDrawable().apply {
                setColor(0xF5241638.toInt())
                setStroke(dp(1.5f).toInt(), if (isAuto) 0xCCF59E0B.toInt() else 0xAAEF4444.toInt())
                cornerRadius = dp(22f)
            }
            layoutDirection = if (rtl) View.LAYOUT_DIRECTION_RTL else View.LAYOUT_DIRECTION_LTR
        }
        box.addView(TextView(svc).apply {
            text = question; textSize = 17f; setTypeface(typeface, Typeface.BOLD); setTextColor(Color.WHITE)
            textDirection = if (rtl) View.TEXT_DIRECTION_RTL else View.TEXT_DIRECTION_LTR
        })
        val subtitle = TextView(svc).apply {
            text = if (isAuto) uiRes.getString(R.string.confirm_countdown_fmt, autoProceedSec)
                   else uiRes.getString(R.string.confirm_say_yes_no)
            textSize = 12.5f; setTextColor(if (isAuto) 0xFFFBBF24.toInt() else 0xFFA79BC4.toInt())
            textDirection = if (rtl) View.TEXT_DIRECTION_RTL else View.TEXT_DIRECTION_LTR
            setPadding(0, dp(4f).toInt(), 0, 0)
        }
        box.addView(subtitle)

        var progressFill: View? = null
        if (isAuto) {
            val track = LinearLayout(svc).apply {
                background = GradientDrawable().apply { setColor(0xFF241638.toInt()); cornerRadius = dp(4f) }
            }
            val fill = View(svc).apply {
                background = GradientDrawable(
                    GradientDrawable.Orientation.LEFT_RIGHT,
                    intArrayOf(0xFFF59E0B.toInt(), 0xFFEF4444.toInt())
                ).apply { cornerRadius = dp(4f) }
            }
            track.addView(fill, LinearLayout.LayoutParams(0, dp(6f).toInt(), 1f))
            box.addView(track, LinearLayout.LayoutParams(-1, dp(6f).toInt()).apply { topMargin = dp(10f).toInt() })
            progressFill = fill
        }

        val row = LinearLayout(svc).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.END }
        fun button(label: String, color: Int, answer: Boolean) = Button(svc).apply {
            text = label; isAllCaps = false; textSize = 14.5f; setTypeface(typeface, Typeface.BOLD); setTextColor(Color.WHITE)
            background = GradientDrawable().apply { setColor(color); cornerRadius = dp(14f) }
            setOnClickListener { hideConfirm(); svc.agent.confirmTapped(answer) }
        }
        val cancelLabel = if (isAuto) uiRes.getString(R.string.btn_cancel) else no
        val proceedLabel = if (isAuto) uiRes.getString(R.string.confirm_proceed_now) else yes
        row.addView(
            button(cancelLabel, 0xFFDC2626.toInt(), false),
            LinearLayout.LayoutParams(0, dp(44f).toInt(), 1f).apply { marginEnd = dp(10f).toInt() }
        )
        row.addView(
            button(proceedLabel, if (isAuto) 0xFF10B981.toInt() else 0xFF8B5CF6.toInt(), true),
            LinearLayout.LayoutParams(0, dp(44f).toInt(), 1f)
        )
        box.addView(row, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12f).toInt() })
        val p = WindowManager.LayoutParams(
            (svc.screen.size().first * 0.9f).toInt(), WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply { gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL; y = dp(120f).toInt(); title = "PhoneDive confirm" }
        runCatching { wm.addView(box, p); confirmCard = box }

        if (isAuto) {
            val totalMs = autoProceedSec * 1000L
            val startedAt = SystemClock.uptimeMillis()
            val anim = ValueAnimator.ofFloat(1f, 0f).apply {
                duration = totalMs
                interpolator = android.view.animation.LinearInterpolator()
                addUpdateListener { va ->
                    val frac = (va.animatedValue as Float).coerceIn(0f, 1f)
                    progressFill?.let { f ->
                        val lp = f.layoutParams as? LinearLayout.LayoutParams ?: return@let
                        lp.weight = frac.coerceAtLeast(0.001f)
                        f.layoutParams = lp
                        (f.parent as? LinearLayout)?.weightSum = 1f
                    }
                }
                start()
            }
            confirmAnimator = anim
            val tick = object : Runnable {
                override fun run() {
                    if (confirmCard == null) return
                    val leftMs = totalMs - (SystemClock.uptimeMillis() - startedAt)
                    val secLeft = ((leftMs + 999L) / 1000L).toInt().coerceAtLeast(0)
                    subtitle.text = uiRes.getString(R.string.confirm_countdown_fmt, secLeft)
                    if (leftMs > 0L) main.postDelayed(this, 250L)
                }
            }
            confirmTick = tick
            main.postDelayed(tick, 250L)
        }
    }

    private fun hideConfirmNow() {
        confirmAnimator?.cancel(); confirmAnimator = null
        confirmTick?.let { main.removeCallbacks(it) }; confirmTick = null
        confirmCard?.let { runCatching { wm.removeView(it) } }; confirmCard = null
    }

    fun hideConfirm() = main.post { hideConfirmNow() }

    suspend fun <T> hiddenWhile(block: suspend () -> T): T {
        if (!shown) return block()
        canvasView.visibility = View.INVISIBLE
        pill.visibility = View.INVISIBLE
        delay(34)
        try { return block() } finally {
            canvasView.visibility = View.VISIBLE
            pill.visibility = View.VISIBLE
        }
    }

    suspend fun passThrough(on: Boolean, x: Float = -1f, y: Float = -1f) {
        withContext(Dispatchers.Main) {
            val p = pillParams ?: return@withContext
            if (!shown) return@withContext
            p.flags = if (on) p.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE else p.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
            val margin = dp(16f)
            val at = IntArray(2).also(pill::getLocationOnScreen)
            if (on && x >= at[0] - margin && x <= at[0] + pill.width + margin && y >= at[1] - margin && y <= at[1] + pill.height + margin) {
                val h = svc.screen.size().second
                val shift = (pill.height + dp(56f)).toInt()
                p.y = if (p.y + shift + pill.height < h - dp(80f)) p.y + shift else p.y - shift
            }
            runCatching { wm.updateViewLayout(pill, p) }
            canvasView.invalidate()
        }
        if (on) delay(34)
    }

    // ---- State & Visual Dispatch ----

    private var lastChange = 0L
    private var pending: AgentState? = null
    private val applyPending = Runnable { pending?.let { pending = null; lastChange = SystemClock.uptimeMillis(); pill.show(it, null); if (it.popsFromNotch) applyPillLayout(pop = true) } }

    fun state(s: AgentState) = main.post {
        if ((pending ?: pill.state) == s) return@post
        pending = s
        main.removeCallbacks(applyPending)
        val wait = lastChange + MIN_DWELL_MS - SystemClock.uptimeMillis()
        if (wait <= 0) applyPending.run() else main.postDelayed(applyPending, wait)
    }
    val state get() = pending ?: pill.state

    fun detail(text: String?) = main.post { if (pending == null) pill.show(pill.state, text?.take(24)) }
    fun level(rms: Float) = main.post { pill.target = ((rms + 2f) / 12f).coerceIn(0f, 1f); canvasView.invalidate() }
    fun cursorTo(x: Float, y: Float, press: Boolean = false) = main.post { canvasView.flyTo(x, y, press) }
    fun ripple(x: Float, y: Float) = main.post { canvasView.ripple(x, y) }
    fun mark(x: Float, y: Float, label: String?) = main.post { canvasView.mark(x, y, label) }
    fun box(rect: Rect, label: String?) = main.post { canvasView.box(rect, label) }
    fun arrow(x1: Float, y1: Float, x2: Float, y2: Float, label: String?) = main.post { canvasView.arrow(x1, y1, x2, y2, label) }
    fun inkStroke(colorName: String, widthDp: Float, pts: FloatArray) = main.post { canvasView.ink(colorName, widthDp, pts) }
    fun clearMarks() = main.post { canvasView.clearMarks() }
    fun userText(text: String) = main.post { canvasView.chat(text, user = true) }
    fun agentText(text: String, holdMs: Long = 5500) = main.post { canvasView.bubble(text, user = false, holdMs = holdMs) }

    // ---- Full-Screen Skydive Canvas (Expressive Pointer, Boxes, Arrows, Vector Ink, Status Capsule) ----

    private data class ArrowMark(val x1: Float, val y1: Float, val x2: Float, val y2: Float, val label: String?)
    private data class BoxMark(val rect: Rect, val label: String?)
    private data class InkMark(val path: Path, val color: Int, val widthPx: Float)
    private data class Sparkle(val x: Float, val y: Float, val dx: Float, val dy: Float, val color: Int, val bornAt: Long)

    private inner class CanvasView(context: Context) : View(context) {
        private var cx = -1f; private var cy = -1f
        private var cursorAlpha = 0f
        private var cursorScale = 1f
        private var cursorTilt = 0f
        private var lastMove = 0L
        private val cursorW = dp(CURSOR_W_DP)
        private val cursorH = dp(CURSOR_W_DP * CURSOR_ASPECT)
        private val cursorGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = RadialGradient(
                0f, 0f,
                cursorW * 0.36f,
                intArrayOf(0x3D241638, 0x1A241638, 0x00241638),
                floatArrayOf(0f, 0.55f, 1f),
                Shader.TileMode.CLAMP,
            )
        }
        private val sparklePath = Path()
        private val trail = ArrayList<Triple<Float, Float, Long>>()
        private val sparkles = ArrayList<Sparkle>()
        private val ripples = ArrayList<Triple<Float, Float, Long>>()
        private val marks = ArrayList<Triple<Float, Float, String?>>()
        private val boxes = ArrayList<BoxMark>()
        private val arrows = ArrayList<ArrowMark>()
        private val inks = ArrayList<InkMark>()
        private var bubbleText: String? = null
        private var bubbleUser = false
        private var bubbleUntil = 0L
        private var bubbleAnimT0 = 0L
        private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
        private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND }
        private val text = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { textSize = dp(15f); color = Color.WHITE }
        private val offset = IntArray(2)
        private val pillAt = IntArray(2)
        private var animator: ValueAnimator? = null
        private var pressAnim: ValueAnimator? = null
        private val fadeCursor = Runnable { invalidate() }

        fun reset() {
            animator?.cancel(); pressAnim?.cancel(); removeCallbacks(fadeCursor)
            cx = -1f; cursorAlpha = 0f; cursorScale = 1f; cursorTilt = 0f
            trail.clear(); sparkles.clear(); ripples.clear(); marks.clear()
            boxes.clear(); arrows.clear(); inks.clear(); bubbleText = null; bubbleAnimT0 = 0
            chatFeed.clear()
        }

        fun flyTo(x: Float, y: Float, press: Boolean) {
            animator?.cancel()
            removeCallbacks(fadeCursor)
            val hadPos = cx >= 0f
            if (!hadPos) { cx = x; cy = y }
            val sx = cx; val sy = cy
            val dx = x - sx; val dy = y - sy
            val dist = hypot(dx, dy)
            val peakTilt = if (dist > dp(14f)) ((dx / dist) * 10f - (dy / dist) * 4f).coerceIn(-12f, 12f) else 0f
            cursorAlpha = 1f
            lastMove = SystemClock.uptimeMillis()
            if (hadPos && dist > dp(10f)) {
                recordTrail(sx, sy, lastMove)
            }
            animator = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = 140
                interpolator = DecelerateInterpolator()
                addUpdateListener {
                    val f = it.animatedFraction
                    cx = sx + dx * f
                    cy = sy + dy * f
                    cursorTilt = peakTilt * sin(f * Math.PI).toFloat()
                    if (hadPos && dist > dp(10f)) recordTrail(cx, cy, SystemClock.uptimeMillis())
                    invalidate()
                }
                start()
            }
            if (press) {
                pressAnim?.cancel()
                pressAnim = ValueAnimator.ofFloat(0.78f, 1.0f).apply {
                    duration = 200
                    interpolator = android.view.animation.OvershootInterpolator(2.3f)
                    addUpdateListener { cursorScale = it.animatedValue as Float; invalidate() }
                    start()
                }
                spawnSparkles(x, y, lastMove)
            }
            postDelayed(fadeCursor, CURSOR_IDLE_MS + 30L)
        }

        private fun recordTrail(x: Float, y: Float, now: Long) {
            val fx = if (width > 0 && x + cursorW > width - dp(4f)) -1f else 1f
            val nearBottom = height > 0 && y + cursorH > height - dp(4f)
            val tx = x + fx * cursorW * (if (nearBottom) 0.58f else 0.56f)
            val ty = y + cursorH * (if (nearBottom) -0.34f else 0.58f)
            val prev = trail.lastOrNull()
            if (prev == null || hypot(tx - prev.first, ty - prev.second) >= dp(5f)) {
                trail += Triple(tx, ty, now)
                while (trail.size > 12) trail.removeAt(0)
            }
        }

        private fun spawnSparkles(x: Float, y: Float, now: Long) {
            val spread = dp(20f)
            val colors = intArrayOf(0xFFFBBF24.toInt(), 0xFFA855F7.toInt(), 0xFFFB7185.toInt(), Color.WHITE)
            val angles = doubleArrayOf(-2.45, -1.35, -0.35, 2.35)
            for (i in angles.indices) {
                val r = spread * (0.85f + (i % 2) * 0.3f)
                sparkles += Sparkle(
                    x = x,
                    y = y,
                    dx = (cos(angles[i]) * r).toFloat(),
                    dy = (sin(angles[i]) * r).toFloat(),
                    color = colors[i],
                    bornAt = now,
                )
            }
            while (sparkles.size > 16) sparkles.removeAt(0)
        }

        private fun drawSparkle(canvas: Canvas, x: Float, y: Float, r: Float, color: Int, alpha: Int) {
            val inner = r * 0.32f
            sparklePath.reset()
            sparklePath.moveTo(x, y - r)
            sparklePath.lineTo(x + inner, y - inner)
            sparklePath.lineTo(x + r, y)
            sparklePath.lineTo(x + inner, y + inner)
            sparklePath.lineTo(x, y + r)
            sparklePath.lineTo(x - inner, y + inner)
            sparklePath.lineTo(x - r, y)
            sparklePath.lineTo(x - inner, y - inner)
            sparklePath.close()
            stroke.color = Color.argb((alpha * 0.7f).toInt(), 15, 23, 42)
            stroke.strokeWidth = dp(1.8f)
            canvas.drawPath(sparklePath, stroke)
            fill.color = Color.argb(alpha, Color.red(color), Color.green(color), Color.blue(color))
            canvas.drawPath(sparklePath, fill)
        }

        fun ripple(x: Float, y: Float) { ripples += Triple(x, y, SystemClock.uptimeMillis()); invalidate() }
        fun mark(x: Float, y: Float, label: String?) { marks += Triple(x, y, label); invalidate() }
        fun box(rect: Rect, label: String?) { boxes += BoxMark(Rect(rect), label); invalidate() }
        fun arrow(x1: Float, y1: Float, x2: Float, y2: Float, label: String?) { arrows += ArrowMark(x1, y1, x2, y2, label); invalidate() }

        fun ink(colorName: String, widthDp: Float, pts: FloatArray) {
            val path = Path().apply {
                moveTo(pts[0], pts[1])
                var i = 2
                while (i + 1 < pts.size) { lineTo(pts[i], pts[i + 1]); i += 2 }
            }
            inks += InkMark(path, parseInkColor(colorName), dp(widthDp))
            invalidate()
        }

        fun clearMarks() { marks.clear(); boxes.clear(); arrows.clear(); inks.clear(); invalidate() }

        fun bubble(s: String, user: Boolean, holdMs: Long) {
            bubbleText = s; bubbleUser = user; bubbleUntil = SystemClock.uptimeMillis() + holdMs
            bubbleAnimT0 = if (user) 0L else SystemClock.uptimeMillis()
            invalidate()
        }

        // ---- Notch chat feed: the whole session conversation, stacked under the notch ----

        private fun layoutWidth(l: StaticLayout): Float {
            var w = 0f
            for (i in 0 until l.lineCount) w = maxOf(w, l.getLineWidth(i))
            return w
        }

        private inner class ChatEntry(val body: String, val user: Boolean, val bornAt: Long) {
            private var layout: StaticLayout? = null
            private var layoutW = -1
            private var layoutRtl = false
            fun build(): StaticLayout {
                val rtl = Strings.isRtl(svc.prefs.appLanguage)
                val maxW = (width * 0.80f).toInt()
                val l = layout
                if (l == null || layoutW != maxW || layoutRtl != rtl) {
                    layout = StaticLayout.Builder.obtain(body, 0, body.length, text, maxW)
                        .setAlignment(if (rtl) Layout.Alignment.ALIGN_OPPOSITE else Layout.Alignment.ALIGN_NORMAL)
                        .setLineSpacing(dp(2f), 1f)
                        .build()
                    layoutW = maxW; layoutRtl = rtl
                }
                return layout!!
            }
        }

        private val chatFeed = ArrayList<ChatEntry>()

        /** History-free echo: one transient cloud that replaces itself and fades away. */
        fun chat(body: String, user: Boolean) = bubble(body, user, if (user) 2600L else 3800L)

        private fun parseInkColor(name: String): Int = when (name.lowercase()) {
            "red" -> 0xFFFF383C.toInt()
            "orange" -> 0xFFFF8D28.toInt()
            "yellow", "gold" -> 0xFFFFCC00.toInt()
            "green" -> 0xFF34C759.toInt()
            "cyan", "sky" -> 0xFF00C0E8.toInt()
            "purple", "violet" -> 0xFFCB30E0.toInt()
            "pink" -> 0xFFFF2D55.toInt()
            "white" -> Color.WHITE
            "black", "ink" -> 0xFF161522.toInt()
            else -> 0xFF0088FF.toInt()
        }

        override fun onDraw(canvas: Canvas) {
            getLocationOnScreen(offset)
            canvas.translate(-offset[0].toFloat(), -offset[1].toFloat())
            val now = SystemClock.uptimeMillis()
            var again = false

            // 1. Vector Ink Strokes with Contrast Rim (SkydiveInk style — legible on both light & dark apps!)
            for (ink in inks) {
                stroke.color = if (Color.luminance(ink.color) > 0.55f) 0x99000000.toInt() else 0xCAFFFFFF.toInt()
                stroke.strokeWidth = ink.widthPx + dp(2f)
                canvas.drawPath(ink.path, stroke)
                stroke.color = ink.color
                stroke.strokeWidth = ink.widthPx
                canvas.drawPath(ink.path, stroke)
            }

            // 2. Highlight Boxes
            for (b in boxes) {
                val rf = RectF(b.rect)
                fill.color = 0x228B5CF6; canvas.drawRoundRect(rf, dp(12f), dp(12f), fill)
                stroke.color = 0xFF8B5CF6.toInt(); stroke.strokeWidth = dp(3f)
                canvas.drawRoundRect(rf, dp(12f), dp(12f), stroke)
                b.label?.takeIf { it.isNotBlank() }?.let { pillLabel(canvas, it, rf.centerX(), rf.top - dp(16f)) }
            }

            // 3. Directional Arrows
            for (a in arrows) {
                val angle = atan2((a.y2 - a.y1).toDouble(), (a.x2 - a.x1).toDouble())
                val head = dp(16f)
                val p = Path().apply {
                    moveTo(a.x1, a.y1); lineTo(a.x2, a.y2)
                    moveTo(a.x2, a.y2)
                    lineTo((a.x2 - head * cos(angle - 0.5)).toFloat(), (a.y2 - head * sin(angle - 0.5)).toFloat())
                    moveTo(a.x2, a.y2)
                    lineTo((a.x2 - head * cos(angle + 0.5)).toFloat(), (a.y2 - head * sin(angle + 0.5)).toFloat())
                }
                stroke.color = 0xBB000000.toInt(); stroke.strokeWidth = dp(6f); canvas.drawPath(p, stroke)
                stroke.color = 0xFFFFC83D.toInt(); stroke.strokeWidth = dp(3.5f); canvas.drawPath(p, stroke)
                a.label?.takeIf { it.isNotBlank() }?.let { pillLabel(canvas, it, (a.x1 + a.x2) / 2f, (a.y1 + a.y2) / 2f - dp(18f)) }
            }

            // 4. Target Rings
            for (m in marks) {
                stroke.color = 0xAA000000.toInt(); stroke.strokeWidth = dp(6f)
                canvas.drawCircle(m.first, m.second, dp(34f), stroke)
                stroke.color = 0xFFFFC83D.toInt(); stroke.strokeWidth = dp(3.5f)
                canvas.drawCircle(m.first, m.second, dp(34f), stroke)
                m.third?.takeIf { it.isNotBlank() }?.let { pillLabel(canvas, it, m.first, m.second + dp(52f)) }
            }

            // 5. Dual-Ring Tap Ripples (SkydivePointer style)
            ripples.removeAll { now - it.third > 360 }
            for (r in ripples) {
                val t = (now - r.third) / 360f
                val rad = dp(10f) + dp(32f) * t
                val alpha = (220 * (1f - t)).toInt()
                stroke.color = Color.argb(alpha, 15, 23, 42); stroke.strokeWidth = dp(5f)
                canvas.drawCircle(r.first, r.second, rad, stroke)
                stroke.color = Color.argb(alpha, 255, 255, 255); stroke.strokeWidth = dp(2.8f)
                canvas.drawCircle(r.first, r.second, rad, stroke)
                again = true
            }

            // 6. Cute PhoneDive Sunny Sky Glider Cursor + Soft Contrail Ribbon + Tap Sparkles
            trail.removeAll { now - it.third > 240 }
            if (trail.size >= 2) {
                for (i in 1 until trail.size) {
                    val p0 = trail[i - 1]
                    val p1 = trail[i]
                    val age = ((now - p1.third) / 240f).coerceIn(0f, 1f)
                    val progress = i / trail.size.toFloat()
                    val a = ((1f - age) * progress * 155f).toInt()
                    if (a > 4) {
                        val w = dp(1.5f + 3.5f * progress * (1f - age))
                        stroke.color = Color.argb(a, 56, 189, 248)
                        stroke.strokeWidth = w + dp(2f)
                        canvas.drawLine(p0.first, p0.second, p1.first, p1.second, stroke)
                        stroke.color = Color.argb((a * 1.15f).toInt().coerceAtMost(215), 255, 255, 255)
                        stroke.strokeWidth = w
                        canvas.drawLine(p0.first, p0.second, p1.first, p1.second, stroke)
                    }
                }
                again = true
            }

            sparkles.removeAll { now - it.bornAt > 340 }
            for (s in sparkles) {
                val t = ((now - s.bornAt) / 340f).coerceIn(0f, 1f)
                val easeOut = 1f - (1f - t) * (1f - t)
                val sx = s.x + s.dx * easeOut
                val sy = s.y + s.dy * easeOut
                val r = dp(5.5f) * sin(t * Math.PI).toFloat().coerceAtLeast(0f)
                val alpha = ((1f - t) * 240f).toInt()
                if (r > 0.5f && alpha > 6) drawSparkle(canvas, sx, sy, r, s.color, alpha)
                again = true
            }

            if (cx >= 0 && cursorAlpha > 0f) {
                if (now - lastMove > CURSOR_IDLE_MS) cursorAlpha = (cursorAlpha - 0.05f).coerceAtLeast(0f)
                val flipX = if (cx + cursorW > width - dp(4f)) -1f else 1f
                val bottomDive = if (cy + cursorH > height - dp(4f)) -75f else 0f
                val a = (255 * cursorAlpha).toInt()
                canvas.save()
                canvas.translate(cx, cy)
                canvas.scale(cursorScale, cursorScale)
                // Glass tap-dot cursor (was the origami glider bitmap)
                cursorGlowPaint.alpha = a
                canvas.drawCircle(0f, dp(2.5f), cursorW * 0.36f, cursorGlowPaint)
                fill.color = Color.argb(a, 255, 255, 255)
                canvas.drawCircle(0f, 0f, cursorW * 0.19f, fill)
                stroke.color = Color.argb(a, 0x63, 0x55, 0xF1); stroke.strokeWidth = dp(2.2f)
                canvas.drawCircle(0f, 0f, cursorW * 0.19f, stroke)
                stroke.color = Color.argb((a * 0.55f).toInt(), 0x59, 0xD7, 0xF0); stroke.strokeWidth = dp(1.2f)
                canvas.drawCircle(0f, 0f, cursorW * 0.30f, stroke)
                canvas.restore()
                if (now - lastMove > CURSOR_IDLE_MS && cursorAlpha > 0f) again = true
            }

            // 7. Notch chat — the whole conversation hangs under the notch (7b feed) while quick
            //    status hints still rain down transiently on top of it (7c), as before.
            val rtlChat = Strings.isRtl(svc.prefs.appLanguage)
            val chatMaxW = (width * 0.80f).toInt()
            val chatPad = dp(14f)
            val cloudBump = dp(15f)
            val hudCenterX = width / 2f + offset[0] + svc.prefs.notchOffsetX
            // Anchor below the mic pill so no text ever rides on the notch.
            var hudAnchorTop = (hudTopPx + dp(PILL_H + 18f).toInt() + svc.prefs.notchOffsetY).toFloat()
            if (shown && pill.width > 0) {
                pill.getLocationOnScreen(pillAt)
                hudAnchorTop = (pillAt[1] + pill.height + dp(10f).toInt()).toFloat()
            }
            val textScale = 0.45f + 0.55f * hudScale()

            // 7a. Measure the transient status hint (if any) so the feed stacks underneath it.
            val b = bubbleText
            var hintLayout: StaticLayout? = null
            var hintBoxW = 0f
            var hintBoxH = 0f
            if (b != null && now < bubbleUntil) {
                hintLayout = StaticLayout.Builder.obtain(b, 0, b.length, text, chatMaxW)
                    .setAlignment(if (rtlChat) Layout.Alignment.ALIGN_OPPOSITE else Layout.Alignment.ALIGN_NORMAL).setMaxLines(4)
                    .setEllipsize(TextUtils.TruncateAt.END).build()
                hintBoxW = layoutWidth(hintLayout) + chatPad * 2
                hintBoxH = hintLayout.height + chatPad * 2 + if (bubbleUser) 0f else cloudBump
            }

            // 7b. Conversation feed — persistent; the newest entry hangs right under the notch,
            //     older ones stack downward and fade; fresh clouds drop in from the notch.
            val feedTop = hudAnchorTop + if (hintLayout != null) hintBoxH + dp(8f) else 0f
            if (chatFeed.isNotEmpty()) {
                val feedBottom = minOf(height - dp(96f), feedTop + height * 0.46f)
                if (feedBottom - feedTop > dp(40f)) {
                    val gap = dp(8f)
                    canvas.save()
                    canvas.clipRect(0f, feedTop, width.toFloat(), feedBottom)
                    var y = feedTop
                    var animating = false
                    for (idx in chatFeed.indices.reversed()) {
                        val e = chatFeed[idx]
                        if (y >= feedBottom) break
                        val layout = e.build()
                        val lw = layoutWidth(layout)
                        val isUser = e.user
                        val boxW = lw + chatPad * 2
                        val boxH = layout.height + chatPad * 2 + if (isUser) 0f else cloudBump
                        val top = y
                        val left = hudCenterX - boxW / 2f
                        val paraAdj = if (layout.getParagraphDirection(0) == Layout.DIR_RIGHT_TO_LEFT) (chatMaxW - lw) else 0f
                        val age = now - e.bornAt
                        var alpha = (1f - (top - feedTop) / (feedBottom - feedTop)).coerceIn(0.15f, 1f)
                        var dropAdj = 0f
                        if (age < BUBBLE_MS) {
                            val p = (age / BUBBLE_MS.toFloat()).coerceIn(0f, 1f)
                            val easeB = android.view.animation.OvershootInterpolator(1.2f).getInterpolation(p)
                            alpha *= (p * 1.9f).coerceAtMost(1f)
                            dropAdj = -(1f - easeB) * dp(26f)
                            animating = true
                        }
                        val t0 = top + dropAdj
                        if (isUser) {
                            fill.color = hudAlpha(0xE6101014.toInt())
                            canvas.drawRoundRect(RectF(left, t0, left + boxW, t0 + boxH), dp(20f), dp(20f), fill)
                            text.color = Color.argb((255 * alpha * textScale).toInt(), 0xE2, 0xE8, 0xF0)
                            canvas.save()
                            canvas.translate(left + chatPad + paraAdj, t0 + chatPad)
                            layout.draw(canvas)
                            canvas.restore()
                        } else {
                            fill.color = hudAlpha(0x778B5CF6)
                            canvas.drawPath(cloudPath(boxW, boxH, cloudBump, dp(1.6f), left, t0), fill)
                            fill.color = Color.argb((242 * alpha * hudScale()).toInt(), 16, 16, 20)
                            canvas.drawPath(cloudPath(boxW, boxH, cloudBump, 0f, left, t0), fill)
                            text.color = Color.argb((255 * alpha * textScale).toInt(), 255, 255, 255)
                            canvas.save()
                            canvas.translate(left + chatPad + paraAdj, t0 + cloudBump + chatPad)
                            layout.draw(canvas)
                            canvas.restore()
                        }
                        y = top + boxH + gap
                    }
                    canvas.restore()
                    if (animating) again = true
                }
            }

            // 7c. Draw the transient hint last so it rides on top of the feed.
            if (hintLayout != null && b != null) {
                val lw = layoutWidth(hintLayout)
                val paraAdj = if (hintLayout.getParagraphDirection(0) == Layout.DIR_RIGHT_TO_LEFT) (chatMaxW - lw) else 0f
                if (bubbleUser) {
                    text.color = Color.argb((255 * textScale).toInt(), 0xE2, 0xE8, 0xF0)
                    val boxW = lw + chatPad * 2
                    val boxH = hintLayout.height + chatPad * 2
                    val left = hudCenterX - boxW / 2f
                    fill.color = hudAlpha(0xE6101014.toInt())
                    canvas.drawRoundRect(RectF(left, hudAnchorTop, left + boxW, hudAnchorTop + boxH), dp(20f), dp(20f), fill)
                    canvas.save()
                    canvas.translate(left + chatPad + paraAdj, hudAnchorTop + chatPad)
                    hintLayout.draw(canvas)
                    canvas.restore()
                } else {
                    val p = ((now - bubbleAnimT0) / BUBBLE_MS.toFloat()).coerceIn(0f, 1f)
                    val easeB = android.view.animation.OvershootInterpolator(1.2f).getInterpolation(p)
                    val boxW = lw + chatPad * 2
                    val boxH = hintLayout.height + chatPad * 2 + cloudBump
                    val fromY = hudTopPx - boxH * 0.75f
                    val top = fromY + (hudAnchorTop - fromY) * easeB
                    val alpha = (p * 1.9f).coerceAtMost(1f)
                    val left = hudCenterX - boxW / 2f
                    fill.color = hudAlpha(0x778B5CF6)
                    canvas.drawPath(cloudPath(boxW, boxH, cloudBump, dp(1.6f), left, top), fill)
                    fill.color = Color.argb((242 * alpha * hudScale()).toInt(), 16, 16, 20)
                    canvas.drawPath(cloudPath(boxW, boxH, cloudBump, 0f, left, top), fill)
                    text.color = Color.argb((255 * alpha * textScale).toInt(), 255, 255, 255)
                    canvas.save()
                    canvas.translate(left + chatPad + paraAdj, top + cloudBump + chatPad)
                    hintLayout.draw(canvas)
                    canvas.restore()
                    if (p < 1f) again = true
                }
                postInvalidateDelayed(bubbleUntil - now)
            }

            // 8. Smooth Status Capsule Pill (drawn in fixed full-screen layer -> zero resize jump!)
            if (shown && pill.width > 0) {
                pill.getLocationOnScreen(pillAt)
                pill.drawInto(canvas, pillAt[0] + pill.width / 2f, pillAt[1].toFloat(), Strings.isRtl(svc.prefs.appLanguage))
            }
            if (again) postInvalidateOnAnimation()
        }

        /** Fluffy cloud silhouette (base + bumps); the winding union keeps the fill seam-free. */
        private fun cloudPath(w: Float, h: Float, bumpH: Float, pad: Float, left: Float, top: Float): Path {
            val p = Path()
            val l = left - pad; val r = left + w + pad
            val baseTop = top + bumpH - pad
            val baseBottom = top + h + pad
            val bh = baseBottom - baseTop
            val rad = bh * 0.42f
            p.addRoundRect(RectF(l, baseTop, r, baseBottom), rad, rad, Path.Direction.CW)
            p.addCircle(l + w * 0.30f, baseTop + bh * 0.02f, bh * 0.40f + pad, Path.Direction.CW)
            p.addCircle(l + w * 0.52f, baseTop - bh * 0.10f, bh * 0.48f + pad, Path.Direction.CW)
            p.addCircle(l + w * 0.74f, baseTop + bh * 0.04f, bh * 0.34f + pad, Path.Direction.CW)
            return p
        }

        private fun pillLabel(canvas: Canvas, s: String, x: Float, y: Float) {
            val w = text.measureText(s)
            val pad = dp(9f)
            val clampedX = x.coerceIn(w / 2 + pad + dp(8f), width - w / 2 - pad - dp(8f))
            val clampedY = y.coerceIn(dp(60f), height - dp(40f))
            fill.color = 0xF0101014.toInt()
            canvas.drawRoundRect(RectF(clampedX - w / 2 - pad, clampedY - dp(14f), clampedX + w / 2 + pad, clampedY + dp(10f)), dp(12f), dp(12f), fill)
            text.color = Color.WHITE
            canvas.drawText(s, clampedX - w / 2, clampedY + dp(4f), text)
        }
    }

    // ---- Capsule Pill Controller (Tap = Talk/Stop, Swipe Left = Command & Mic-Mode Bar, Drag Y = Move, Long = End) ----

    private inner class PillView(context: Context) : View(context) {
        var state = AgentState.IDLE
            private set
        private var detail: String? = null
        var target = 0f
        private var level = 0f
        private var from = AgentState.IDLE
        private var fromText = ""
        private var fromW = 0f
        private var toW = 0f
        private var t0 = 0L
        private var tState = 0L
        private var fromColor = AgentState.IDLE.color
        private val evaluator = ArgbEvaluator()
        private val ease = DecelerateInterpolator(1.6f)
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = dp(2.4f); strokeCap = Paint.Cap.ROUND }
        private val label = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; textSize = dp(13.5f); isFakeBoldText = true; textAlign = Paint.Align.RIGHT }
        private var downX = 0f; private var downY = 0f; private var startX = 0; private var startY = 0; private var downAt = 0L
        private var dragged = false; private var swipedLeft = false
        private var winCapW = 0f
        var onCapsuleWidth: ((Float) -> Unit)? = null
        private val longPress = Runnable { if (!dragged && !swipedLeft) svc.endSession("pill long press") }

        private fun textOf(st: AgentState, d: String?): String {
            if (st.labelRes == 0) return ""
            val base = Strings.of(svc, svc.prefs).getString(st.labelRes)
            if (base.isEmpty()) return ""
            return d?.let { "$base · $it" } ?: base
        }
        private fun widthOf(text: String) = if (text.isEmpty()) dp(PILL_H) else dp(PILL_H) + dp(8f) + label.measureText(text) + dp(16f)

        fun show(st: AgentState, d: String?) {
            val newText = textOf(st, d)
            if (st == state && newText == textOf(state, detail)) return
            val now = SystemClock.uptimeMillis()
            if (st != state) {
                fromColor = evaluator.evaluate(ease.getInterpolation(progress(tState)), fromColor, state.color) as Int
                from = state
                tState = now
            }
            fromW = if (toW == 0f) widthOf(newText) else fromW + (toW - fromW) * ease.getInterpolation(progress(t0))
            fromText = textOf(state, detail)
            state = st; detail = if (st == AgentState.ACTING || st == AgentState.RECORDING) d else null
            toW = widthOf(newText)
            t0 = now
            canvasView.postInvalidateOnAnimation()
        }

        override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
            super.onLayout(changed, left, top, right, bottom)
            canvasView.invalidate()
        }

        private fun progress(start: Long = t0) = if (start == 0L) 1f else ((SystemClock.uptimeMillis() - start) / ANIM_MS.toFloat()).coerceIn(0f, 1f)

        fun drawInto(canvas: Canvas, centerX: Float, top: Float, rtl: Boolean) {
            if (toW == 0f) { toW = widthOf(textOf(state, detail)); fromW = toW }
            val raw = progress()
            val e = ease.getInterpolation(raw)
            val es = ease.getInterpolation(progress(tState))
            val h = dp(PILL_H)
            val iconScale = 0.45f + 0.55f * hudScale()
            canvas.save()
            canvas.translate(0f, top)
            val capW = fromW + (toW - fromW) * e
            val left = centerX - capW / 2f
            val right = centerX + capW / 2f
            val color = evaluator.evaluate(es, fromColor, state.color) as Int
            level += (target - level) * 0.25f

            paint.color = hudAlpha(0xF0101014.toInt())
            canvas.drawRoundRect(RectF(left, 0f, right, h), h / 2, h / 2, paint)
            ring.color = color; ring.alpha = (120 * hudScale()).toInt().coerceIn(25, 120)
            canvas.drawRoundRect(RectF(left + dp(1f), dp(1f), right - dp(1f), h - dp(1f)), h / 2, h / 2, ring)
            ring.alpha = 255

            // The mic icon rides the left cap (right cap in RTL) — the label never crosses the notch.
            val cx = if (rtl) right - h / 2 else left + h / 2
            val cy = h / 2
            paint.color = color
            canvas.drawCircle(cx, cy, h / 2 - dp(5f), paint)
            if (es < 1f && from != state) drawIcon(canvas, from, cx, cy, ((1f - es) * 255 * iconScale).toInt())
            drawIcon(canvas, state, cx, cy, ((if (from == state) 255f else es * 255f) * iconScale).toInt())

            if (capW > h + dp(4f)) {
                val textLeft = if (rtl) left + dp(12f) else left + h + dp(6f)
                val textRight = if (rtl) right - h - dp(6f) else right - dp(12f)
                val tx = if (rtl) textRight else textLeft
                label.textAlign = if (rtl) Paint.Align.RIGHT else Paint.Align.LEFT
                val fm = label.fontMetrics
                val ty = cy - (fm.ascent + fm.descent) / 2
                canvas.save()
                canvas.clipRect(textLeft, 0f, textRight, h)
                if (raw < 0.5f && fromText.isNotEmpty()) {
                    label.alpha = ((1f - raw * 2f) * 255 * iconScale).toInt()
                    canvas.drawText(fromText, tx, ty, label)
                }
                val cur = textOf(state, detail)
                if (cur.isNotEmpty()) {
                    label.alpha = (((raw - 0.35f) / 0.65f).coerceIn(0f, 1f) * 255 * iconScale).toInt()
                    canvas.drawText(cur, tx, ty, label)
                }
                label.alpha = 255
                canvas.restore()
            }

            // Keep the touch window glued to the capsule as its label grows / shrinks.
            if (abs(capW - winCapW) > dp(2f)) { winCapW = capW; onCapsuleWidth?.invoke(capW) }

            canvas.restore()
            if (raw < 1f || progress(tState) < 1f || (state != AgentState.IDLE && state != AgentState.DONE))
                canvasView.postInvalidateOnAnimation()
        }

        private fun drawIcon(canvas: Canvas, st: AgentState, cx: Float, cy: Float, alpha: Int) {
            if (alpha <= 0) return
            paint.color = Color.WHITE; paint.alpha = alpha
            ring.color = Color.WHITE; ring.alpha = alpha
            when (st) {
                AgentState.WAKE -> {
                    // Subtle breathing indigo mic icon — signals "Hey Jarvis" is armed offline.
                    val pulse = 0.65f + 0.35f * sin(SystemClock.uptimeMillis() / 550.0).toFloat()
                    paint.alpha = (alpha * pulse).toInt()
                    canvas.drawRoundRect(RectF(cx - dp(3.6f), cy - dp(8f), cx + dp(3.6f), cy + dp(2f)), dp(3.6f), dp(3.6f), paint)
                    ring.alpha = (alpha * pulse).toInt()
                    canvas.drawArc(RectF(cx - dp(6.8f), cy - dp(3.5f), cx + dp(6.8f), cy + dp(5.5f)), 10f, 160f, false, ring)
                    canvas.drawLine(cx, cy + dp(5.5f), cx, cy + dp(9f), ring)
                }
                AgentState.LISTENING, AgentState.FOLLOW_UP, AgentState.HEARING -> {
                    val bw = dp(3.4f); val gap = dp(3.4f)
                    val live = if (st == AgentState.HEARING) level else level * 0.35f
                    val t = SystemClock.uptimeMillis() / 220.0
                    for (i in -1..1) {
                        val idle = if (st != AgentState.HEARING) dp(1.5f) * (1f + sin(t + i).toFloat()) else 0f
                        val hgt = dp(7f) + idle + dp(14f) * live * (if (i == 0) 1f else 0.65f)
                        val x = cx + i * (bw + gap)
                        canvas.drawRoundRect(RectF(x - bw / 2, cy - hgt / 2, x + bw / 2, cy + hgt / 2), bw, bw, paint)
                    }
                }
                AgentState.IDLE -> {
                    canvas.drawRoundRect(RectF(cx - dp(3.8f), cy - dp(8.5f), cx + dp(3.8f), cy + dp(2.5f)), dp(3.8f), dp(3.8f), paint)
                    canvas.drawLine(cx - dp(8.5f), cy - dp(8.5f), cx + dp(8.5f), cy + dp(8.5f), ring)
                }
                AgentState.FINISHING -> {
                    val step = (SystemClock.uptimeMillis() / 240) % 3
                    for (i in -1..1) {
                        paint.alpha = if (i + 1 == step.toInt()) alpha else alpha / 3
                        canvas.drawCircle(cx + i * dp(6.8f), cy, dp(2.5f), paint)
                    }
                    paint.alpha = alpha
                }
                AgentState.DONE -> {
                    val p = Path().apply { moveTo(cx - dp(6.5f), cy); lineTo(cx - dp(1.8f), cy + dp(4.8f)); lineTo(cx + dp(7.5f), cy - dp(5.8f)) }
                    canvas.drawPath(p, ring)
                }
                AgentState.THINKING -> {
                    val a = (SystemClock.uptimeMillis() % 1500) / 1500f * 360f
                    canvas.drawArc(RectF(cx - dp(8.5f), cy - dp(8.5f), cx + dp(8.5f), cy + dp(8.5f)), a, 260f, false, ring)
                }
                AgentState.WAITING -> {
                    // Live reacting mic waves inside red confirm orb so the user clearly sees hands-free voice is open!
                    val bw = dp(3.2f); val gap = dp(3.2f)
                    val t = SystemClock.uptimeMillis() / 220.0
                    for (i in -1..1) {
                        val idle = dp(1.5f) * (1f + sin(t + i).toFloat())
                        val hgt = dp(6.5f) + idle + dp(13f) * level * (if (i == 0) 1f else 0.65f)
                        val x = cx + i * (bw + gap)
                        canvas.drawRoundRect(RectF(x - bw / 2, cy - hgt / 2, x + bw / 2, cy + hgt / 2), bw, bw, paint)
                    }
                }
                AgentState.ACTING -> {
                    val sz = dp(6.2f) + dp(1.1f) * sin(SystemClock.uptimeMillis() / 180.0).toFloat()
                    canvas.drawRoundRect(RectF(cx - sz, cy - sz, cx + sz, cy + sz), dp(2.4f), dp(2.4f), paint)
                }
                AgentState.RECORDING -> {
                    val r = dp(6.5f) + dp(1.5f) * sin(SystemClock.uptimeMillis() / 200.0).toFloat()
                    canvas.drawCircle(cx, cy, r, paint)
                }
            }
            paint.alpha = 255; ring.alpha = 255
        }

        @SuppressLint("ClickableViewAccessibility")
        override fun onTouchEvent(e: MotionEvent): Boolean {
            when (e.actionMasked) {
                MotionEvent.ACTION_OUTSIDE -> { svc.agent.userTouched(); return false }
                MotionEvent.ACTION_DOWN -> {
                    if (SystemClock.uptimeMillis() < svc.ownTouchUntil) return false
                    downX = e.rawX; downY = e.rawY
                    startX = pillParams?.x ?: 0; startY = pillParams?.y ?: 0
                    downAt = SystemClock.uptimeMillis()
                    dragged = false; swipedLeft = false
                    postDelayed(longPress, 950)
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = downX - e.rawX
                    val dy = abs(e.rawY - downY)
                    val dxAbs = abs(e.rawX - downX)
                    if (!dragged && dx > dp(34f) && dx > dy * 1.4f) {
                        swipedLeft = true
                        removeCallbacks(longPress)
                    } else if (!swipedLeft && (dxAbs > dp(6f) || dy > dp(6f))) {
                        dragged = true
                        removeCallbacks(longPress)
                        pillParams?.let {
                            val (sw, sh) = svc.screen.size()
                            it.x = (startX + (e.rawX - downX)).toInt().coerceIn(dp(2f).toInt(), (sw - it.width - dp(2f).toInt()).coerceAtLeast(dp(2f).toInt()))
                            it.y = (startY + (e.rawY - downY)).toInt().coerceIn(dp(2f).toInt(), (sh - it.height - dp(2f).toInt()).coerceAtLeast(dp(2f).toInt()))
                            wm.updateViewLayout(this, it)
                            canvasView.invalidate()
                        }
                    }
                }
                MotionEvent.ACTION_UP -> {
                    removeCallbacks(longPress)
                    when {
                        swipedLeft -> toggleCommandBar()
                        dragged -> persistPillPosition()
                        SystemClock.uptimeMillis() - downAt < 950 -> svc.agent.pillTapped()
                    }
                }
                MotionEvent.ACTION_CANCEL -> removeCallbacks(longPress)
            }
            return true
        }
    }

    private companion object {
        const val PILL_H = 44f
        const val CHAT_MAX = 24
        const val BUBBLE_MS = 520L
        const val ANIM_MS = 240L
        const val MIN_DWELL_MS = 280L
        const val CURSOR_W_DP = 40f
        const val CURSOR_ASPECT = 228f / 256f
        const val CURSOR_TIP_X = 0.0436f
        const val CURSOR_TIP_Y = 0.0489f
        const val CURSOR_IDLE_MS = 4500L
    }
}

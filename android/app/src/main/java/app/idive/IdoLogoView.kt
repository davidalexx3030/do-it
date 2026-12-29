package app.idive

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.util.AttributeSet
import android.view.HapticFeedbackConstants
import android.view.View
import android.view.animation.LinearInterpolator
import android.graphics.Path
import android.os.SystemClock
import android.view.animation.OvershootInterpolator
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/**
 * Glass "do it" cloud hero painted from the ORIGINAL logo artwork (the sent picture, keyed
 * transparent — never redrawn): the cloud bobs and breathes, a light shimmer sweeps across the
 * glass, taps ripple rings out of the cloud, and a soft glow breathes while a session runs.
 * [live] turns the glow on, [alert] tints the glow and rings coral on a fault.
 */
class IdoLogoView @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : View(context, attrs) {

    @Volatile var live: Boolean = false
        set(v) { field = v; invalidate() }
    @Volatile var alert: Boolean = false
        set(v) { field = v; invalidate() }

    private val bitmap: Bitmap? = runCatching {
        BitmapFactory.decodeResource(resources, R.drawable.doit_logo)
    }.getOrNull()

    private var phase = 0f
    private var tapAt = -1f
    private var entrance = 1f

    /** Idle-on-home detection: after this long without a touch the logo melts into the waving cat. */
    private var lastActiveAt = 0L
    private var morph = 0f
    private val idleMs = 4200L
    private val catPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND
        color = 0xFF141414.toInt()
    }

    private val animator = ValueAnimator.ofFloat(0f, 1f).apply {
        duration = 5200
        repeatCount = ValueAnimator.INFINITE
        interpolator = LinearInterpolator()
        addUpdateListener { phase = it.animatedValue as Float; invalidate() }
    }

    private val entranceAnim = ValueAnimator.ofFloat(0f, 1f).apply {
        duration = 760
        interpolator = OvershootInterpolator(1.35f)
        addUpdateListener { entrance = it.animatedValue as Float; invalidate() }
    }

    private val markPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val layerPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val shimmerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        xfermode = PorterDuffXfermode(PorterDuff.Mode.SRC_ATOP)
    }
    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }

    private val dest = RectF()

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        lastActiveAt = SystemClock.uptimeMillis()
        animator.start()
        entrance = 0f
        entranceAnim.start()
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        animator.cancel()
        entranceAnim.cancel()
    }

    override fun onVisibilityChanged(changed: View, visibility: Int) {
        super.onVisibilityChanged(changed, visibility)
        if (visibility == VISIBLE && windowToken != null) {
            animator.start()
            if (entranceAnim.isRunning.not() && entrance < 1f) entranceAnim.start()
        } else {
            animator.cancel()
        }
    }

    override fun performClick(): Boolean {
        super.performClick()
        performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        tapAt = phase
        lastActiveAt = SystemClock.uptimeMillis()
        postInvalidateOnAnimation()
        return true
    }

    override fun onTouchEvent(event: android.view.MotionEvent): Boolean {
        if (event.actionMasked == android.view.MotionEvent.ACTION_DOWN) lastActiveAt = SystemClock.uptimeMillis()
        return super.onTouchEvent(event)
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat(); val h = height.toFloat()
        val bmp = bitmap ?: return
        if (w <= 0f || h <= 0f || bmp.isRecycled) return

        val p = phase
        val twoPi = 2f * PI.toFloat()
        val bob = sin(p * twoPi) * h * 0.012f
        val breathe = 1f + 0.012f * sin(p * twoPi + 0.9f)
        val pop = 0.74f + 0.26f * entrance          // entrance bounce, overshoots past 1
        val fit = min(w * 0.94f / bmp.width, h * 0.94f / bmp.height)
        val scale = fit * breathe * pop
        val dw = bmp.width * scale
        val dh = bmp.height * scale
        val cx = w / 2f
        val cy = h / 2f + bob
        val left = cx - dw / 2f
        val top = cy - dh / 2f
        dest.set(left, top, left + dw, top + dh)

        val accent = if (alert) DivePalette.CORAL_DEEP else DivePalette.SKY_START

        if (live) {
            val gr = maxOf(dw, dh) * 0.74f
            glowPaint.shader = RadialGradient(cx, cy, gr,
                intArrayOf((if (alert) 0x52 else 0x46) shl 24 or ((accent and 0x00FFFFFF)), 0x00000000 or (accent and 0x00FFFFFF)),
                floatArrayOf(0f, 1f), Shader.TileMode.CLAMP)
            canvas.drawCircle(cx, cy, gr, glowPaint)
        }

        // Idle on the home screen -> the letters melt into a doodle cat that waves at the user.
        val nowMs = SystemClock.uptimeMillis()
        val morphTarget = if (nowMs - lastActiveAt > idleMs) 1f else 0f
        if (abs(morphTarget - morph) > 0.004f) {
            morph += (morphTarget - morph) * 0.10f
            postInvalidateOnAnimation()
        } else {
            morph = morphTarget
        }

        // Letter-run: the logo hops slice-by-slice, letters running after each other in a funny wave.
        markPaint.alpha = ((1f - morph) * 255f).toInt().coerceIn(0, 255)
        val slices = 7
        val runT = (p * 1.5f) % 1f
        val srcR = android.graphics.Rect()
        val dstR = RectF()
        for (i in 0 until slices) {
            val sl = i.toFloat() / slices
            val sr = (i + 1).toFloat() / slices + 0.006f
            var local = (runT - i * 0.12f) % 1f
            if (local < 0f) local += 1f
            val hop = if (local < 0.45f) sin(local / 0.45f * PI.toFloat()) else 0f
            val dy = -hop * dh * 0.15f
            srcR.set((sl * bmp.width).toInt(), 0, (sr * bmp.width).toInt().coerceAtMost(bmp.width), bmp.height)
            dstR.set(left + sl * dw, top + dy, left + sr * dw, top + dh + dy)
            canvas.drawBitmap(bmp, srcR, dstR, markPaint)
        }
        markPaint.alpha = 255

        // Shimmer band sweeping SRC_ATOP over the glass (while the letters are still there).
        if (morph < 0.5f) {
            val saved = canvas.saveLayer(left, top, left + dw, top + dh, layerPaint)
            val sp = p % 1f
            if (sp < 0.55f) {
                val t = sp / 0.55f
                val x0 = left - dw * 0.25f + t * dw * 1.5f
                val half = dw * 0.11f
                shimmerPaint.shader = LinearGradient(x0 - half, 0f, x0 + half, 0f,
                    intArrayOf(0x00FFFFFF, 0x66FFFFFF, 0x00FFFFFF), floatArrayOf(0f, 0.5f, 1f), Shader.TileMode.CLAMP)
                canvas.drawRect(left, top, left + dw, top + dh, shimmerPaint)
            }
            canvas.restoreToCount(saved)
        }

        // The waving doodle cat takes over while the user sits on the home screen.
        if (morph > 0.01f) drawCat(canvas, cx, cy, min(w, h) * 0.66f, nowMs / 1000f, morph)

        // Ripples on tap (and a slow celebratory ring while live)
        if (tapAt >= 0f) {
            val dt = p - tapAt
            val d = if (dt < 0f) dt + 1f else dt
            if (d <= 0.4f) drawRing(canvas, cx, cy, d / 0.4f, maxOf(dw, dh), accent) else tapAt = -1f
        }
        if (tapAt >= 0f) postInvalidateOnAnimation()
    }

    /** Doodle cat of short black strokes: waves a paw at the user as if saying "type something". */
    private fun drawCat(canvas: Canvas, cx: Float, cy: Float, size: Float, t: Float, a: Float) {
        val u = size / 100f
        catPaint.alpha = (a * 255f).toInt().coerceIn(0, 255)
        catPaint.strokeWidth = u * 2.6f
        canvas.save()
        canvas.translate(cx, cy + u * 4f)
        val sc = 0.82f + 0.18f * a
        canvas.scale(sc, sc)
        val line = { x1: Float, y1: Float, x2: Float, y2: Float -> canvas.drawLine(x1, y1, x2, y2, catPaint) }
        // Head + pointy ears
        canvas.drawCircle(0f, -26f * u, 15f * u, catPaint)
        val head = Path()
        head.moveTo(-10f * u, -37f * u); head.lineTo(-15f * u, -49f * u); head.lineTo(-4f * u, -42f * u)
        head.moveTo(10f * u, -37f * u); head.lineTo(15f * u, -49f * u); head.lineTo(4f * u, -42f * u)
        canvas.drawPath(head, catPaint)
        // Eyes (blink now and then), smile, whiskers
        if ((t % 3.2f) < 0.14f) {
            line(-8f * u, -28f * u, -4f * u, -28f * u); line(4f * u, -28f * u, 8f * u, -28f * u)
        } else {
            canvas.drawCircle(-6f * u, -28f * u, 1.8f * u, catPaint)
            canvas.drawCircle(6f * u, -28f * u, 1.8f * u, catPaint)
        }
        canvas.drawArc(-6f * u, -26f * u, 6f * u, -16f * u, 20f, 140f, false, catPaint)
        line(-15f * u, -24f * u, -27f * u, -26f * u); line(-15f * u, -21f * u, -27f * u, -20f * u)
        line(15f * u, -24f * u, 27f * u, -26f * u); line(15f * u, -21f * u, 27f * u, -20f * u)
        // Body + little legs
        line(-9f * u, -11f * u, -12f * u, 20f * u); line(9f * u, -11f * u, 12f * u, 20f * u)
        line(-12f * u, 20f * u, -19f * u, 22f * u); line(12f * u, 20f * u, 19f * u, 22f * u)
        // Swishing tail
        val sw = sin(t * 2.4f) * 4f * u
        val tail = Path()
        tail.moveTo(12f * u, 18f * u); tail.quadTo(30f * u, 26f * u + sw, 26f * u, 2f * u + sw)
        canvas.drawPath(tail, catPaint)
        // Resting arm + the WAVING arm with a paw dot
        line(-9f * u, -4f * u, -15f * u, 10f * u)
        val ang = -1.9f + sin(t * 2f * PI.toFloat() * 1.3f) * 0.5f
        val hx = 9f * u + cos(ang) * 18f * u
        val hy = -4f * u + sin(ang) * 18f * u
        line(9f * u, -4f * u, hx, hy)
        canvas.drawCircle(hx, hy, 2.6f * u, catPaint)
        canvas.restore()
    }

    private fun drawRing(canvas: Canvas, cx: Float, cy: Float, t: Float, size: Float, color: Int) {
        val e = 1f - (1f - t) * (1f - t)
        ringPaint.color = ((1f - t) * 165f).toInt() shl 24 or (color and 0x00FFFFFF)
        ringPaint.strokeWidth = (1f - t) * size * 0.016f + size * 0.004f
        canvas.drawCircle(cx, cy, size * (0.16f + e * 0.42f), ringPaint)
    }
}

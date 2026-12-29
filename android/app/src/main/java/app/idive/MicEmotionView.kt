package app.idive

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.util.AttributeSet
import android.view.View
import android.view.animation.LinearInterpolator
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.sin

/**
 * The mic chip's little face: a mic glyph that emotes with the session.
 * CALM sleeps and breathes, LISTENING opens round eyes and pulses sound rings,
 * THINKING glances upward with orbiting thoughts, SPEAKING grins with a bouncing
 * equalizer, ALERT goes wide-eyed and shivers in coral.
 */
class MicEmotionView @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : View(context, attrs) {

    enum class Mood(val color: Int, val periodMs: Long) {
        CALM(0xFF8B7FD0.toInt(), 2600),
        LISTENING(0xFF6366F1.toInt(), 1500),
        THINKING(0xFFF59E0B.toInt(), 1300),
        SPEAKING(0xFF10B981.toInt(), 1100),
        ALERT(0xFFE11D48.toInt(), 900)
    }

    @Volatile var mood: Mood = Mood.CALM
        set(v) {
            if (field == v) return
            field = v
            animator.duration = v.periodMs
            if (windowToken != null && visibility == VISIBLE) { animator.cancel(); animator.start() }
            invalidate()
        }

    private var phase = 0f
    private val animator = ValueAnimator.ofFloat(0f, 1f).apply {
        duration = Mood.CALM.periodMs
        repeatCount = ValueAnimator.INFINITE
        interpolator = LinearInterpolator()
        addUpdateListener { phase = it.animatedValue as Float; invalidate() }
    }

    private val glyph = Paint(Paint.ANTI_ALIAS_FLAG)
    private val accent = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND }
    private val glint = Paint(Paint.ANTI_ALIAS_FLAG)

    override fun onAttachedToWindow() { super.onAttachedToWindow(); animator.start() }
    override fun onDetachedFromWindow() { super.onDetachedFromWindow(); animator.cancel() }
    override fun onVisibilityChanged(changed: View, visibility: Int) {
        super.onVisibilityChanged(changed, visibility)
        if (visibility == VISIBLE && windowToken != null) animator.start() else animator.cancel()
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat(); val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val s = min(w, h) / 24f
        val p = phase
        val m = mood
        val ac = m.color
        glyph.color = 0xD92A1650.toInt()
        accent.color = ac

        canvas.save()
        // mood-level body language
        val shake = if (m == Mood.ALERT) sin(p * 12f * PI.toFloat()) * 0.4f * s else 0f
        val breathe = if (m == Mood.CALM) 1f + 0.035f * sin(p * 2f * PI.toFloat()) else 1f
        canvas.translate(w / 2f + shake, h / 2f)
        canvas.scale(breathe, breathe)
        canvas.translate(-12f * s, -12f * s)

        // mic glyph: capsule, U-arc, stem, base
        canvas.drawRoundRect(9.4f * s, 4f * s, 14.6f * s, 11.5f * s, 2.6f * s, 2.6f * s, glyph)
        accent.strokeWidth = 1.5f * s
        val arcRect = android.graphics.RectF(7.4f * s, 7.5f * s, 16.6f * s, 16.1f * s)
        canvas.drawArc(arcRect, 0f, 180f, false, accent)
        accent.strokeWidth = 1.5f * s
        canvas.drawLine(12f * s, 15.8f * s, 12f * s, 19.4f * s, accent)
        canvas.drawLine(9.2f * s, 19.4f * s, 14.8f * s, 19.4f * s, accent)

        // eyes on the capsule
        val e1x = 10.7f * s; val e2x = 13.3f * s; val ey = 7.7f * s
        accent.strokeWidth = 0.95f * s
        when (m) {
            Mood.CALM -> {
                canvas.drawArc(android.graphics.RectF(e1x - 1f * s, ey - 0.5f * s, e1x + 1f * s, ey + 1.1f * s), 180f, 180f, false, accent)
                canvas.drawArc(android.graphics.RectF(e2x - 1f * s, ey - 0.5f * s, e2x + 1f * s, ey + 1.1f * s), 180f, 180f, false, accent)
            }
            Mood.LISTENING -> {
                val blink = p > 0.86f && p < 0.94f
                if (blink) {
                    canvas.drawLine((e1x - 1f) * s, ey, (e1x + 1f) * s, ey, accent)
                    canvas.drawLine((e2x - 1f) * s, ey, (e2x + 1f) * s, ey, accent)
                } else {
                    glyph.color = ac
                    canvas.drawCircle(e1x, ey, 0.95f * s, glyph)
                    canvas.drawCircle(e2x, ey, 0.95f * s, glyph)
                    glyph.color = 0xD92A1650.toInt()
                }
            }
            Mood.THINKING -> {
                val ox = 0.55f * s; val oy = -0.55f * s
                canvas.drawCircle(e1x + ox, ey + oy, 0.8f * s, glyph)
                canvas.drawCircle(e2x + ox, ey + oy, 0.8f * s, glyph)
            }
            Mood.SPEAKING -> {
                canvas.drawArc(android.graphics.RectF(e1x - 1.1f * s, ey - 0.9f * s, e1x + 1.1f * s, ey + 0.9f * s), 180f, 180f, false, accent)
                canvas.drawArc(android.graphics.RectF(e2x - 1.1f * s, ey - 0.9f * s, e2x + 1.1f * s, ey + 0.9f * s), 180f, 180f, false, accent)
            }
            Mood.ALERT -> {
                glyph.color = ac
                canvas.drawCircle(e1x, ey, 1.2f * s, glyph)
                canvas.drawCircle(e2x, ey, 1.2f * s, glyph)
                glint.color = 0xE6FFFFFF.toInt()
                canvas.drawCircle(e1x - 0.35f * s, ey - 0.35f * s, 0.32f * s, glint)
                canvas.drawCircle(e2x - 0.35f * s, ey - 0.35f * s, 0.32f * s, glint)
                glyph.color = 0xD92A1650.toInt()
            }
        }

        // mood props
        when (m) {
            Mood.LISTENING -> {
                accent.strokeWidth = 1.1f * s
                val rr = (5.5f + p * 6.5f) * s
                accent.alpha = ((1f - p) * 150f).toInt()
                canvas.drawCircle(12f * s, 9.5f * s, rr, accent)
                accent.alpha = 255
            }
            Mood.THINKING -> {
                glyph.color = ac
                for (k in 0..1) {
                    val a = p * 2f * PI.toFloat() + k * PI.toFloat()
                    canvas.drawCircle(12f * s + kotlin.math.cos(a) * 7f * s, 9f * s + kotlin.math.sin(a) * 7f * s, 0.7f * s, glyph)
                }
                glyph.color = 0xD92A1650.toInt()
            }
            Mood.SPEAKING -> {
                accent.color = ac
                accent.strokeWidth = 1.2f * s
                for (i in 0..2) {
                    val bx = (8.6f + i * 3.4f) * s
                    val bh = (1.4f + abs(sin(p * 2f * PI.toFloat() + i * 1.35f)) * 2.6f) * s
                    canvas.drawLine(bx, 22.5f * s, bx, 22.5f * s - bh, accent)
                }
            }
            Mood.ALERT -> {
                accent.strokeWidth = 1.1f * s
                accent.alpha = ((1f - p) * 170f).toInt()
                canvas.drawCircle(12f * s, 10f * s, (6f + p * 5f) * s, accent)
                accent.alpha = ((1f - (p + 0.5f) % 1f) * 120f).toInt()
                canvas.drawCircle(12f * s, 10f * s, (6f + ((p + 0.5f) % 1f) * 5f) * s, accent)
                accent.alpha = 255
            }
            Mood.CALM -> {
                // a slow sleepy z-z shimmer: three fading dots rising
                glyph.color = ac
                for (k in 0..2) {
                    val t = (p + k / 3f) % 1f
                    glyph.alpha = ((1f - t) * 160f).toInt()
                    canvas.drawCircle((17.5f + t * 2f) * s, (7f - t * 4f) * s, 0.5f * s, glyph)
                }
                glyph.alpha = 255
                glyph.color = 0xD92A1650.toInt()
            }
        }
        canvas.restore()
    }
}

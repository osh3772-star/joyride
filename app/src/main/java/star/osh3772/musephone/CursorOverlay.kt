package star.osh3772.musephone

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RectF
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.view.animation.LinearInterpolator
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Muse's on-screen pointer, shown for the whole session like Skydive's cursor.
 * An accessibility overlay: no extra permission, never touchable, so taps pass through.
 * All drawing on the main thread; the command thread calls the blocking helpers.
 */
class CursorOverlay(private val ctx: Context) {
    private val main = Handler(Looper.getMainLooper())
    private val wm = ctx.getSystemService(WindowManager::class.java)!!
    private var view: CursorView? = null

    val showing get() = view != null

    fun show() = main.post {
        if (view != null) return@post
        val v = CursorView(ctx)
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT,
        ).apply {
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            fitInsetsTypes = 0
            title = "MuseCursor"
        }
        try { wm.addView(v, lp); view = v } catch (_: Exception) {}
    }

    fun hide() = main.post {
        view?.let { runCatching { wm.removeViewImmediate(it) } }
        view = null
    }

    fun setState(connected: Boolean, busy: Boolean, name: String) = main.post { view?.setState(connected, busy, name) }

    /** Glide to (x, y) screen px and wait until it arrives, so the user sees where Muse acts. */
    fun moveTo(x: Float, y: Float, ms: Long = 220) {
        if (view == null) return
        onMain { view?.glide(x, y, ms) }
        Thread.sleep(ms)
    }

    fun ripple(x: Float, y: Float, long: Boolean = false) = main.post { view?.ripple(x, y, long) }

    /** Follow a swipe path over the gesture's duration (non-blocking; the gesture itself blocks). */
    fun trail(x1: Float, y1: Float, x2: Float, y2: Float, ms: Long) = main.post { view?.trail(x1, y1, x2, y2, ms) }

    /** Run [block] with the cursor invisible so screenshots show the real screen. */
    fun <T> hidden(block: () -> T): T {
        if (view == null) return block()
        onMain { view?.visibility = View.INVISIBLE }
        Thread.sleep(70) // let one frame without the cursor reach the compositor
        try { return block() } finally { main.post { view?.visibility = View.VISIBLE } }
    }

    private fun onMain(r: () -> Unit) {
        val latch = CountDownLatch(1)
        main.post { try { r() } finally { latch.countDown() } }
        latch.await(1, TimeUnit.SECONDS)
    }
}

private class CursorView(ctx: Context) : View(ctx) {
    private val d = ctx.resources.displayMetrics.density
    private var cx = -1f
    private var cy = -1f
    private var connected = false
    private var busy = false
    private var name = "뮤즈"
    private var mover: ValueAnimator? = null

    private class Ripple(val x: Float, val y: Float, val start: Long, val long: Boolean)
    private class Trail(val x1: Float, val y1: Float, val x2: Float, val y2: Float, val start: Long, val ms: Long)
    private val ripples = mutableListOf<Ripple>()
    private var trail: Trail? = null

    private val orange = Color.rgb(0xFC, 0xA3, 0x11)
    private val grey = Color.rgb(0x9A, 0xA0, 0xA6)
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; color = Color.WHITE; strokeWidth = 2.2f * d; strokeJoin = Paint.Join.ROUND }
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND }
    private val pill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; textSize = 12f * d; isFakeBoldText = true }

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS // never part of what the agent reads
        setLayerType(LAYER_TYPE_HARDWARE, null)
        fill.setShadowLayer(4 * d, 0f, 1.5f * d, 0x66000000)
    }

    fun setState(c: Boolean, b: Boolean, n: String) { connected = c; busy = b; name = n; invalidate() }

    private fun ensurePlaced() {
        if (cx < 0 && width > 0) { cx = width * 0.78f; cy = height * 0.62f }
    }

    fun glide(x: Float, y: Float, ms: Long) {
        ensurePlaced()
        mover?.cancel()
        val sx = cx; val sy = cy
        mover = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = ms
            interpolator = DecelerateInterpolator(1.6f)
            addUpdateListener { val t = it.animatedValue as Float; cx = sx + (x - sx) * t; cy = sy + (y - sy) * t; invalidate() }
            start()
        }
    }

    fun ripple(x: Float, y: Float, long: Boolean) {
        ripples += Ripple(x, y, SystemClock.uptimeMillis(), long)
        invalidate()
    }

    fun trail(x1: Float, y1: Float, x2: Float, y2: Float, ms: Long) {
        trail = Trail(x1, y1, x2, y2, SystemClock.uptimeMillis(), ms)
        mover?.cancel()
        mover = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = ms
            interpolator = LinearInterpolator()
            addUpdateListener { val t = it.animatedValue as Float; cx = x1 + (x2 - x1) * t; cy = y1 + (y2 - y1) * t; invalidate() }
            start()
        }
    }

    override fun onDraw(c: Canvas) {
        ensurePlaced()
        if (cx < 0) return
        val now = SystemClock.uptimeMillis()
        var animating = false
        val accent = if (connected) orange else grey

        trail?.let { t ->
            val age = now - t.start
            val life = t.ms + 500
            if (age > life) trail = null else {
                val p = (age.toFloat() / t.ms).coerceAtMost(1f)
                val fade = if (age <= t.ms) 1f else 1f - (age - t.ms) / 500f
                line.color = accent; line.alpha = (150 * fade).toInt(); line.strokeWidth = 6 * d
                c.drawLine(t.x1, t.y1, t.x1 + (t.x2 - t.x1) * p, t.y1 + (t.y2 - t.y1) * p, line)
                animating = true
            }
        }

        val it = ripples.iterator()
        while (it.hasNext()) {
            val r = it.next()
            val life = if (r.long) 900L else 480L
            val age = now - r.start
            if (age > life) { it.remove(); continue }
            val p = age.toFloat() / life
            ring.color = accent; ring.alpha = (230 * (1 - p)).toInt(); ring.strokeWidth = 3 * d
            c.drawCircle(r.x, r.y, (10 + 26 * p) * d, ring)
            fill.color = accent; fill.alpha = (90 * (1 - p)).toInt()
            c.drawCircle(r.x, r.y, 9 * d, fill)
            animating = true
        }

        // Pointer arrow with its tip exactly at (cx, cy).
        val s = d * 1.15f
        val arrow = Path().apply {
            moveTo(cx, cy)
            lineTo(cx, cy + 22 * s)
            lineTo(cx + 6 * s, cy + 16.5f * s)
            lineTo(cx + 10.5f * s, cy + 25.5f * s)
            lineTo(cx + 14 * s, cy + 24 * s)
            lineTo(cx + 9.5f * s, cy + 15 * s)
            lineTo(cx + 17 * s, cy + 15 * s)
            close()
        }
        fill.color = accent; fill.alpha = 255
        c.drawPath(arrow, fill)
        c.drawPath(arrow, stroke)

        // Name tag; a pulsing dot while a command runs.
        val label = if (busy) "$name 조종 중" else if (connected) name else "$name 대기"
        val tw = text.measureText(label)
        val left = cx + 18 * s; val top = cy + 22 * s
        val dot = if (busy) 10 * d else 0f
        pill.color = accent; pill.alpha = 235
        c.drawRoundRect(RectF(left, top, left + tw + 16 * d + dot, top + 20 * d), 10 * d, 10 * d, pill)
        if (busy) {
            val pulse = 0.5f + 0.5f * kotlin.math.sin(now / 140.0).toFloat()
            fill.color = Color.WHITE; fill.alpha = (120 + 135 * pulse).toInt()
            c.drawCircle(left + 9 * d, top + 10 * d, 3.2f * d, fill)
            animating = true
        }
        c.drawText(label, left + 8 * d + dot, top + 14.5f * d, text)

        if (animating) postInvalidateOnAnimation()
    }
}

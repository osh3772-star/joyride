package star.osh3772.musephone

import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * "Really do this?" card above every app. Only a finger can answer it: [ask] blocks the one
 * command thread, so no gesture of ours can be running while the card is up.
 */
class ConfirmOverlay(private val ax: ControlService) {
    private class Pending(val done: CountDownLatch = CountDownLatch(1)) { @Volatile var yes = false }

    private val main = Handler(Looper.getMainLooper())
    @Volatile private var pending: Pending? = null
    val showing: Boolean get() = pending != null

    /** Call from the command thread. No answer within [timeoutMs] means no. */
    fun ask(title: String, detail: String, timeoutMs: Long = 20_000): Boolean {
        val p = Pending()
        pending = p
        val wm = ax.getSystemService(WindowManager::class.java)!!
        var card: View? = null
        main.post {
            try { card = build(title, detail, p).also { wm.addView(it, params()) } }
            catch (_: Exception) { p.done.countDown() }
        }
        var yes = false
        try {
            p.done.await(timeoutMs, TimeUnit.MILLISECONDS)
            yes = p.yes
        } catch (_: InterruptedException) {
            // The session ended. The card still has to go, and the answer is no.
        }
        val gone = CountDownLatch(1)
        main.post {
            card?.let { runCatching { wm.removeViewImmediate(it) } }
            gone.countDown()
        }
        pending = null
        try {
            gone.await(1, TimeUnit.SECONDS)
            Thread.sleep(150) // let the app underneath become the active window again
        } catch (_: InterruptedException) { return false }
        return yes
    }

    /** The task was cancelled elsewhere; counts as no. */
    fun dismiss() { pending?.done?.countDown() }

    private fun params() = WindowManager.LayoutParams(
        WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.WRAP_CONTENT,
        WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE, PixelFormat.TRANSLUCENT,
    ).apply { gravity = Gravity.BOTTOM }

    private fun build(title: String, detail: String, p: Pending): View {
        val d = ax.resources.displayMetrics.density
        fun dp(v: Int) = (v * d).toInt()
        fun label(t: String, size: Float, color: Int) = TextView(ax).apply { text = t; textSize = size; setTextColor(color) }
        fun choice(t: String, bg: Int, yes: Boolean) = Button(ax).apply {
            text = t; textSize = 17f; isAllCaps = false; setTextColor(Color.WHITE)
            background = GradientDrawable().apply { cornerRadius = 14 * d; setColor(bg) }
            filterTouchesWhenObscured = true
            setOnClickListener { p.yes = yes; p.done.countDown() }
            layoutParams = LinearLayout.LayoutParams(0, dp(54), 1f).apply { setMargins(dp(5), dp(14), dp(5), 0) }
        }
        val row = LinearLayout(ax).apply {
            addView(choice("취소", Color.rgb(0x55, 0x5B, 0x64), false))
            addView(choice("실행", Color.rgb(0xC2, 0x41, 0x0C), true))
        }
        return LinearLayout(ax).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(18), dp(20), dp(30))
            background = GradientDrawable().apply {
                setColor(Color.rgb(0x1B, 0x1E, 0x23))
                cornerRadii = floatArrayOf(22 * d, 22 * d, 22 * d, 22 * d, 0f, 0f, 0f, 0f)
            }
            addView(label(title, 18f, Color.WHITE))
            addView(label(detail, 14f, Color.rgb(0xC9, 0xCE, 0xD6)).apply { setPadding(0, dp(6), 0, 0); maxLines = 4 })
            addView(row)
        }
    }
}

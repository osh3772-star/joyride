package star.osh3772.musephone

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.os.SystemClock
import android.view.accessibility.AccessibilityEvent

/**
 * Screen reading, gestures and input. Does nothing on its own: every action comes from a
 * command of a session the user started (see SessionService / Commands).
 * Derived from Joyride's SkydiveWindows (MIT, Thomas Dimson and contributors).
 */
class ControlService : AccessibilityService() {
    companion object {
        @Volatile var instance: ControlService? = null
            private set
    }

    val cursor by lazy { CursorOverlay(this) }
    val confirm by lazy { ConfirmOverlay(this) }

    /** Clicks reported before this uptime are our own actions, not the user's. */
    @Volatile var ownActionUntil = 0L

    fun markOwnAction(durationMs: Long) {
        ownActionUntil = maxOf(ownActionUntil, SystemClock.uptimeMillis() + durationMs + 1500)
    }

    override fun onServiceConnected() {
        instance = this
        AppState.changed(this)
    }

    override fun onUnbind(intent: Intent?): Boolean {
        instance = null
        SessionService.current?.stop("접근성 권한이 꺼졌습니다")
        AppState.changed(this)
        return super.onUnbind(intent)
    }

    override fun onInterrupt() {}

    override fun onAccessibilityEvent(event: AccessibilityEvent) {
        val session = SessionService.current ?: return
        when (event.eventType) {
            AccessibilityEvent.TYPE_TOUCH_INTERACTION_START -> session.userTouched()
            AccessibilityEvent.TYPE_VIEW_CLICKED, AccessibilityEvent.TYPE_VIEW_LONG_CLICKED ->
                // A click we did not cause means the user's finger is on the screen.
                if (SystemClock.uptimeMillis() > ownActionUntil && event.packageName?.toString() != packageName)
                    session.userTouched()
        }
    }
}

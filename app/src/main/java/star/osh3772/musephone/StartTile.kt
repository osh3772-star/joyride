package star.osh3772.musephone

import android.app.PendingIntent
import android.content.Intent
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService

/** Quick-settings toggle. Starting goes through the activity so the user always sees it begin. */
class StartTile : TileService() {
    override fun onStartListening() { show() }

    private fun show() {
        val tile = qsTile ?: return
        val active = SessionService.current != null
        tile.state = if (active) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.subtitle = if (active) "세션 중" else "꺼짐"
        tile.updateTile()
    }

    override fun onClick() {
        val session = SessionService.current
        if (session != null) { session.stop("빠른 설정에서 정지"); show(); return }
        val pi = PendingIntent.getActivity(this, 0,
            Intent(this, MainActivity::class.java).setAction(MainActivity.ACTION_START).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE)
        if (isLocked) unlockAndRun { startActivityAndCollapse(pi) } else startActivityAndCollapse(pi)
    }
}

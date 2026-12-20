package star.osh3772.musephone

import android.accessibilityservice.AccessibilityService
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.service.quicksettings.TileService
import android.util.Log
import org.java_websocket.WebSocket
import org.java_websocket.handshake.ClientHandshake
import org.java_websocket.server.WebSocketServer
import org.json.JSONObject
import java.net.InetAddress
import java.net.InetSocketAddress
import java.time.Instant
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/** UI/tile observers. Main thread only. */
object AppState {
    private val main = Handler(Looper.getMainLooper())
    private val listeners = mutableSetOf<() -> Unit>()
    @Volatile var lastEnd: String? = null

    fun listen(l: () -> Unit) { listeners += l }
    fun unlisten(l: () -> Unit) { listeners -= l }
    fun changed(ctx: Context) {
        main.post { listeners.toList().forEach { it() } }
        TileService.requestListeningState(ctx, ComponentName(ctx, StartTile::class.java))
    }
}

/**
 * The session: exists only between the user's Start and Stop/timeout. While it exists a
 * WebSocket server listens on the tailnet address only (plus loopback when the user enabled the
 * USB test switch). No session means no listening socket at all.
 */
class SessionService : Service() {
    companion object {
        @Volatile var current: SessionService? = null
            private set
        const val ACTION_START = "start"
        const val ACTION_STOP = "stop"
        const val ACTION_FAST = "fast"
        private const val NOTE_ID = 1
        private const val WARN_ID = 2
        private const val TAG = "MusePhone"
    }

    private val main = Handler(Looper.getMainLooper())
    private val exec = Executors.newSingleThreadExecutor { Thread(it, "musephone-cmd") }
    /** Muse waiting for push-to-talk must not hold up anyone else's commands. */
    private val voiceExec = Executors.newSingleThreadExecutor { Thread(it, "musephone-voice") }
    private val pending = AtomicInteger()
    private val queued = AtomicInteger()
    val judge: Judge by lazy { Judge(this) }
    @Volatile var fast: FastLane? = null
        private set
    /** The user turned the fast lane on; it starts when Muse sends a token. */
    @Volatile var fastWanted = false
        private set
    lateinit var commands: Commands
        private set
    @Volatile var endsAt = 0L
        private set
    @Volatile private var pausedUntil = 0L
    @Volatile var client: WebSocket? = null
        private set
    @Volatile var boundAddress: String? = null
        private set
    @Volatile var waitingForTailnet = false
        private set
    private var servers = listOf<Server>()
    private var wentHome = false
    private var stopped = false

    private val expire = Runnable { stop("자동 종료(${Prefs.minutes(this)}분)") }
    private val warn = Runnable { warnSoon() }
    private val tick = object : Runnable {
        override fun run() { if (current === this@SessionService) { rebind(); updateNote(); main.postDelayed(this, 10_000) } }
    }

    override fun onBind(intent: Intent?) = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> { if (current === this) stop("사용자가 정지") else stopSelf(); return START_NOT_STICKY }
            ACTION_START -> if (current == null) begin() else updateNote()
            ACTION_FAST -> { if (current == null) begin(); if (current === this) wantFast() }
            else -> if (current == null) stopSelf()
        }
        return START_NOT_STICKY
    }

    private fun begin() {
        val nm = getSystemService(NotificationManager::class.java)!!
        nm.createNotificationChannel(NotificationChannel("session", "세션", NotificationManager.IMPORTANCE_LOW))
        nm.createNotificationChannel(NotificationChannel("warn", "세션 종료 예고", NotificationManager.IMPORTANCE_HIGH))
        startForeground(NOTE_ID, note(), ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        if (ControlService.instance == null) { AppState.lastEnd = "접근성 권한을 먼저 켜세요"; finish(); return }
        commands = Commands(this)
        current = this
        AppState.lastEnd = null
        LaneLog.clear()
        judge.warmUp()
        endsAt = System.currentTimeMillis() + Prefs.minutes(this) * 60_000L
        main.postDelayed(expire, endsAt - System.currentTimeMillis())
        main.postDelayed(warn, (endsAt - System.currentTimeMillis() - 60_000).coerceAtLeast(0))
        rebind()
        updateNote()
        main.postDelayed(tick, 10_000)
        ControlService.instance?.cursor?.show()
        AppState.changed(this)
    }

    /** Bind to the current tailnet address; rebind when Tailscale reconnects with a new one. */
    private fun rebind() {
        val tail = Net.tailnetAddress(this)
        val wanted = buildList {
            if (tail != null) add(tail)
            if (Prefs.loopback(this@SessionService)) add(InetAddress.getByName("127.0.0.1"))
        }
        val have = servers.map { it.address.address }
        waitingForTailnet = tail == null
        if (wanted == have) return
        val old = servers
        servers = emptyList()
        Thread { old.forEach { runCatching { it.stop(500) } } }.start()
        servers = wanted.map { Server(InetSocketAddress(it, Prefs.PORT)).also { s -> s.start() } }
        boundAddress = tail?.hostAddress
        Log.i(TAG, "listening on ${wanted.joinToString { it.hostAddress ?: "?" }}")
        AppState.changed(this)
        if (servers.isNotEmpty() && !wentHome) {
            // Leave our own (protected) screen so Muse sees the user's home screen.
            wentHome = true
            main.postDelayed({ ControlService.instance?.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME) }, 600)
        }
    }

    // ---------- fast lane ----------
    /** Only from the app's own button, so the microphone type is granted while the app is visible. */
    private fun wantFast() {
        try {
            startForeground(NOTE_ID, note(),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        } catch (e: Exception) { // permission missing, or the app is not in front
            AppState.lastEnd = "마이크를 쓸 수 없습니다: ${e.javaClass.simpleName}"
            dropMic()
            return
        }
        if (fast != null || fastWanted) return
        fastWanted = true
        VoiceInbox.add("[빠른 차선 요청] 사용자가 폰에서 빠른 차선을 켰습니다. phone fastlane-token 을 실행하세요")
        updateNote()
        AppState.changed(this)
        main.postDelayed({ ControlService.instance?.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME) }, 900)
    }

    /** Command thread. The microphone opens here, never before the user's own tap. */
    fun startFast(token: String, expiresAt: Long, briefing: String): JSONObject {
        if (!fastWanted) throw CmdError("fastlane_off", "폰 앱에서 '빠른 차선 켜기'를 먼저 눌러야 합니다")
        if (fast != null) throw CmdError("fastlane_running", "빠른 차선이 이미 켜져 있습니다")
        if (token.length !in 8..4096 || expiresAt <= System.currentTimeMillis())
            throw CmdError("invalid_args", "토큰이 없거나 만료되었습니다")
        val lane = FastLane(this, token, minOf(expiresAt, endsAt), briefing)
        fast = lane
        lane.start()
        refresh()
        return JSONObject().put("state", fastState())
    }

    fun fastState(): String = fast?.state ?: if (fastWanted) "waiting_token" else "off"

    /** The user changed their mind before a token came. */
    fun cancelFast() {
        if (fast == null && fastWanted) { fastWanted = false; dropMic() }
    }

    /** Main thread, from [FastLane.end]. Gives the microphone type back and goes on in the Muse lane. */
    fun fastEnded(lane: FastLane, reason: String) {
        if (fast !== lane) return
        fast = null
        fastWanted = false
        if (stopped) return
        AppState.lastEnd = "빠른 차선: $reason"
        event("fastlane_ended", JSONObject().put("reason", reason))
        dropMic()
    }

    private fun dropMic() {
        runCatching { startForeground(NOTE_ID, note(), ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE) }
        refresh()
    }

    fun refresh() { main.post { updateNote(); showCursor(false); AppState.changed(this) } }

    private fun showCursor(busy: Boolean) {
        ControlService.instance?.cursor?.setState(client != null || fast != null, busy, if (fast != null) "빠른 차선" else "뮤즈")
    }

    /** Runs [job] on the one command thread. False when the session is over or too much is waiting. */
    fun submit(job: () -> Unit): Boolean {
        if (queued.incrementAndGet() > 12) { queued.decrementAndGet(); return false }
        return try {
            exec.execute { try { job() } finally { queued.decrementAndGet() } }
            true
        } catch (_: Exception) {
            queued.decrementAndGet()
            false
        }
    }

    fun idle(): Boolean = queued.get() == 0

    fun paused(): Boolean = SystemClock.uptimeMillis() < pausedUntil

    fun userTouched() {
        val wasPaused = paused()
        pausedUntil = SystemClock.uptimeMillis() + 5000
        if (!wasPaused) event("user_touch", JSONObject().put("pause_ms", 5000))
    }

    fun event(name: String, data: JSONObject) {
        val c = client ?: return
        runCatching { if (c.isOpen) c.send(JSONObject().put("type", "event").put("event", name).put("data", data).toString()) }
    }

    fun stop(reason: String) {
        main.post {
            if (stopped) return@post
            stopped = true
            fast?.end(reason)
            ControlService.instance?.confirm?.dismiss()
            AppState.lastEnd = reason
            if (current === this) current = null
            main.removeCallbacksAndMessages(null)
            val old = servers; servers = emptyList()
            Thread { old.forEach { runCatching { it.stop(500) } } }.start()
            exec.shutdownNow()
            voiceExec.shutdownNow()
            client = null
            // The USB test switch never outlives a session.
            Prefs.setLoopback(this, false)
            ControlService.instance?.cursor?.hide()
            getSystemService(NotificationManager::class.java)?.cancel(WARN_ID)
            finish()
            AppState.changed(this)
        }
    }

    private fun finish() {
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        if (current === this) stop("서비스 종료")
        super.onDestroy()
    }

    private fun note(): Notification {
        val stopPi = PendingIntent.getService(this, 0, Intent(this, SessionService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE)
        val openPi = PendingIntent.getActivity(this, 1, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val left = ((endsAt - System.currentTimeMillis()) / 60_000).coerceAtLeast(0)
        val text = when {
            endsAt == 0L -> "준비 중"
            fast != null -> "빠른 차선: 마이크·화면을 Google로 전송 중 · 남은 ${left}분"
            fastWanted -> "빠른 차선 준비: 뮤즈의 토큰을 기다리는 중"
            waitingForTailnet && servers.isEmpty() -> "Tailscale 연결 필요 · 남은 ${left}분"
            client != null -> "뮤즈 접속 중 · 남은 ${left}분"
            else -> "대기 중 ${boundAddress ?: ""}:${Prefs.PORT} · 남은 ${left}분"
        }
        return Notification.Builder(this, "session").setSmallIcon(R.drawable.ic_stat)
            .setContentTitle("뮤즈 폰 조종 세션").setContentText(text).setOngoing(true)
            .setContentIntent(openPi)
            .addAction(Notification.Action.Builder(null, "Stop", stopPi).build())
            .build()
    }

    private fun updateNote() {
        if (current !== this) return
        getSystemService(NotificationManager::class.java)?.notify(NOTE_ID, note())
    }

    private fun warnSoon() {
        val pi = PendingIntent.getActivity(this, 2, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val n = Notification.Builder(this, "warn").setSmallIcon(R.drawable.ic_stat)
            .setContentTitle("1분 후 뮤즈 조종 세션 종료").setContentText("계속하려면 앱에서 다시 Start 하세요")
            .setContentIntent(pi).setAutoCancel(true).build()
        getSystemService(NotificationManager::class.java)?.notify(WARN_ID, n)
    }

    private fun welcome(): JSONObject {
        val s = ControlService.instance?.getSystemService(android.view.WindowManager::class.java)?.maximumWindowMetrics?.bounds
        return JSONObject().put("type", "welcome").put("version", 1)
            .put("device", JSONObject().put("model", android.os.Build.MODEL).put("android", android.os.Build.VERSION.RELEASE)
                .put("screen", JSONObject().put("w", s?.width() ?: 0).put("h", s?.height() ?: 0)))
            .put("session_ends_at", Instant.ofEpochMilli(endsAt).toString())
    }

    /** One listening socket. All of them share the session's single client and command thread. */
    private inner class Server(addr: InetSocketAddress) : WebSocketServer(addr) {
        init { isReuseAddr = true; connectionLostTimeout = 30 }

        override fun onStart() {}

        override fun onOpen(conn: WebSocket, handshake: ClientHandshake) {
            conn.setAttachment(false)
            // Unauthenticated sockets get 5 s to say hello.
            main.postDelayed({ if (conn.getAttachment<Boolean>() != true && conn.isOpen) conn.close(4001, "unauthorized") }, 5000)
        }

        override fun onMessage(conn: WebSocket, message: String) {
            val m = try { JSONObject(message) } catch (_: Exception) { return }
            if (conn.getAttachment<Boolean>() != true) {
                if (m.optString("type") == "hello" && Tokens.matches(Prefs.token(this@SessionService), m.optString("token"))) {
                    conn.setAttachment(true)
                    val prev = client
                    client = conn
                    if (prev != null && prev !== conn) runCatching { prev.close(4002, "replaced") }
                    conn.send(welcome().toString())
                    showCursor(false)
                    updateNote(); AppState.changed(this@SessionService)
                } else {
                    Log.w(TAG, "rejected connection: bad token")
                    runCatching { conn.send("""{"type":"error","error":"unauthorized"}""") }
                    conn.close(4001, "unauthorized")
                }
                return
            }
            if (conn !== client || m.optString("type") != "cmd") return
            val id = m.optString("id")
            if (pending.incrementAndGet() > 8) {
                pending.decrementAndGet()
                conn.send(JSONObject().put("type", "result").put("id", id).put("ok", false).put("error", "busy").toString())
                return
            }
            val cmd = m.optString("cmd")
            val waits = cmd == "wait_voice"
            val work: () -> Unit = {
                if (!waits) showCursor(true)
                try {
                    val r = commands.run(cmd, m.optJSONObject("args") ?: JSONObject())
                    r.put("type", "result").put("id", id)
                    if (conn.isOpen) conn.send(r.toString())
                } finally {
                    pending.decrementAndGet()
                    if (!waits) showCursor(false)
                }
            }
            val accepted = if (waits) runCatching { voiceExec.execute { work() } }.isSuccess else submit(work)
            if (!accepted) {
                pending.decrementAndGet()
                conn.send(JSONObject().put("type", "result").put("id", id).put("ok", false).put("error", "busy").toString())
            }
        }

        override fun onClose(conn: WebSocket, code: Int, reason: String?, remote: Boolean) {
            if (client === conn) { client = null; showCursor(false); updateNote(); AppState.changed(this@SessionService) }
        }

        override fun onError(conn: WebSocket?, ex: Exception) {
            // Never log payloads; only the failure type.
            Log.w(TAG, "socket error: ${ex.javaClass.simpleName}")
            if (conn == null) main.post { AppState.lastEnd = "서버 바인딩 실패: ${ex.javaClass.simpleName}"; AppState.changed(this@SessionService) }
        }
    }
}

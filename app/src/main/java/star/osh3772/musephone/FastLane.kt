package star.osh3772.musephone

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Base64
import android.util.Log
import org.java_websocket.client.WebSocketClient
import org.java_websocket.handshake.ServerHandshake
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.net.URI
import java.nio.ByteBuffer
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * The fast lane: Gemini Live hears the user and watches the screen, and its tool calls run through
 * the same [Commands] and the same gate as Muse's. The phone talks to Google directly with a
 * short-lived token Muse minted; no Gemini API key is ever on the phone.
 *
 * Batches, numbered elements, settling and the repeat stop follow Stardive (Apache-2.0, ideas only);
 * frame pacing follows Open Skydive (MIT).
 */
class FastLane(private val session: SessionService, private val token: String,
    private val expiresAt: Long, private val briefing: String) {

    private val main = Handler(Looper.getMainLooper())
    private val timer = Executors.newSingleThreadScheduledExecutor { Thread(it, "musephone-frames") }
    private val speaker = Speaker()
    private val mic = Mic(::onMic) { end(it) }
    @Volatile private var link: Link? = null
    @Volatile private var handle: String? = null
    @Volatile private var ready = false
    @Volatile private var ended = false
    @Volatile private var retries = 0
    @Volatile var state: String = "connecting"
        private set

    /** Raised to cancel every step not yet performed. */
    private val epoch = AtomicInteger()
    private val cancelled: MutableSet<String> = ConcurrentHashMap.newKeySet()

    // What was said. Guarded by [words].
    private val words = Any()
    private val utterance = StringBuilder()
    private val recent = ArrayDeque<String>()
    private val reply = StringBuilder()

    @Volatile private var voiceAt = 0L
    @Volatile private var toolAt = 0L
    @Volatile private var frameAt = 0L

    /** No transcript came for this turn; do not wait for one before every tap. */
    @Volatile private var silent = false

    /** Steps since the user last spoke. */
    @Volatile private var steps = 0

    // Command thread only.
    private var seen: Screen? = null
    private var seenAt = 0L
    private var lastTap = ""
    private var sameTaps = 0
    private var lastError = fail("no_screen", "화면을 읽지 못했습니다")

    private val confirm: ConfirmOverlay? get() = ControlService.instance?.confirm
    private val screenOff = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) { end("화면이 꺼졌습니다") }
    }

    // ---------- lifecycle ----------
    fun start() {
        session.registerReceiver(screenOff, IntentFilter(Intent.ACTION_SCREEN_OFF), Context.RECEIVER_NOT_EXPORTED)
        main.postDelayed({ end("임시 토큰이 만료되었습니다") }, (expiresAt - System.currentTimeMillis()).coerceAtLeast(0))
        speaker.start()
        mic.start()
        timer.scheduleWithFixedDelay({ pace() }, 300, 250, TimeUnit.MILLISECONDS)
        main.post { if (!ended) connect() }
    }

    /** Any thread. The Muse session goes on; only this lane and the microphone stop. */
    fun end(reason: String) {
        main.post {
            if (ended) return@post
            ended = true
            ready = false
            state = "off"
            epoch.incrementAndGet()
            main.removeCallbacksAndMessages(null)
            confirm?.dismiss()
            mic.stop()
            speaker.stop()
            timer.shutdownNow()
            runCatching { session.unregisterReceiver(screenOff) }
            val old = link
            link = null
            runCatching { old?.close(1000) }
            LaneLog.add("system", "빠른 차선 종료: $reason")
            session.fastEnded(this, reason)
        }
    }

    // ---------- connection (state changes on the main thread) ----------
    private inner class Link : WebSocketClient(URI(LiveProtocol.URL), mapOf("Authorization" to "Token $token")) {
        init { connectionLostTimeout = 30 }
        override fun onOpen(handshake: ServerHandshake?) { emit(LiveProtocol.setup(briefing, handle)) }
        override fun onMessage(message: String?) { if (message != null && link === this) receive(message) }
        override fun onMessage(bytes: ByteBuffer?) {
            if (bytes != null && link === this) receive(Charsets.UTF_8.decode(bytes).toString())
        }
        override fun onClose(code: Int, reason: String?, remote: Boolean) {
            main.post { lost(this, code, reason.orEmpty()) }
        }
        override fun onError(ex: Exception?) { Log.w("MusePhone", "live link: ${ex?.javaClass?.simpleName}") }
        fun emit(o: JSONObject): Boolean = try { send(o.toString()); true } catch (_: RuntimeException) { false }
    }

    private fun connect() {
        val next = Link()
        link = next
        next.connect()
    }

    private fun send(o: JSONObject): Boolean = ready && link?.emit(o) == true

    private fun lost(old: Link, code: Int, reason: String) {
        if (ended || old !== link) return
        ready = false
        link = null
        // Only a session that can be resumed is worth another try; a one-use token cannot start a second one.
        if (handle == null || retries >= 4) {
            end("Gemini 연결 종료($code${if (reason.isBlank()) "" else " " + reason.take(80)})")
            return
        }
        state = "reconnecting"
        val wait = 300L shl retries
        retries++
        main.postDelayed({ if (!ended && link == null) connect() }, wait)
    }

    /** The server announced it will hang up: move to a new connection first. */
    private fun rotate() {
        main.post {
            val old = link
            if (old == null || ended || handle == null) return@post
            ready = false
            state = "reconnecting"
            link = null
            runCatching { old.close(1000) }
            main.postDelayed({ if (!ended && link == null) connect() }, 150)
        }
    }

    // ---------- in ----------
    private fun receive(text: String) {
        val m = try { JSONObject(text) } catch (_: JSONException) { return }
        if (m.has("setupComplete")) {
            ready = true
            retries = 0
            state = "live"
            frameAt = 0
            LaneLog.add("system", "Gemini Live 연결됨")
            session.refresh()
        }
        m.optJSONObject("sessionResumptionUpdate")?.let {
            val next = it.optString("newHandle")
            if (it.optBoolean("resumable") && next.isNotBlank()) handle = next
        }
        if (m.has("goAway")) rotate()
        m.optJSONObject("toolCallCancellation")?.optJSONArray("ids")?.let { ids ->
            for (i in 0 until ids.length()) cancelled += ids.getString(i)
            confirm?.dismiss()
        }
        m.optJSONObject("serverContent")?.let { content(it) }
        m.optJSONObject("toolCall")?.optJSONArray("functionCalls")?.let { calls ->
            for (i in 0 until calls.length()) call(calls.getJSONObject(i))
        }
    }

    private fun content(c: JSONObject) {
        val heard = c.optJSONObject("inputTranscription")?.optString("text").orEmpty()
        if (heard.isNotEmpty()) hear(heard)
        if (c.optBoolean("interrupted")) speaker.flush()
        c.optJSONObject("modelTurn")?.optJSONArray("parts")?.let { parts ->
            for (i in 0 until parts.length()) {
                val data = parts.getJSONObject(i).optJSONObject("inlineData")?.optString("data").orEmpty()
                if (data.isNotEmpty()) speaker.play(Base64.decode(data, Base64.DEFAULT))
            }
        }
        val said = c.optJSONObject("outputTranscription")?.optString("text").orEmpty()
        if (said.isNotEmpty()) synchronized(words) { reply.append(said) }
        if (c.optBoolean("turnComplete") && c.optString("interactionStatus") != "IN_PROGRESS") turnOver()
    }

    private fun hear(text: String) {
        val all = synchronized(words) { utterance.append(text).toString() }
        steps = 0
        silent = false
        if (LocalVoice.isStop(all)) {
            epoch.incrementAndGet()
            confirm?.dismiss()
            speaker.flush()
            LaneLog.add("system", "사용자가 멈춤")
        }
    }

    private fun turnOver() {
        val (user, gemini) = synchronized(words) {
            val u = utterance.toString().trim()
            val g = reply.toString().trim()
            utterance.setLength(0)
            reply.setLength(0)
            if (u.isNotEmpty()) {
                recent.addLast(u)
                while (recent.size > 2) recent.removeFirst()
            }
            Pair(u, g)
        }
        silent = false
        if (user.isNotEmpty()) LaneLog.add("user", user)
        if (gemini.isNotEmpty()) LaneLog.add("gemini", gemini)
    }

    private fun said(): String = synchronized(words) {
        (recent.toList() + utterance.toString().trim()).filter { it.isNotBlank() }.joinToString(" / ").takeLast(400)
    }

    /** The user's words for Jev. The transcript may trail the tool call it caused, so wait briefly. */
    private fun request(): String? {
        val until = SystemClock.uptimeMillis() + 600
        while (!silent && synchronized(words) { utterance.isBlank() }) {
            if (SystemClock.uptimeMillis() > until) silent = true else Thread.sleep(40)
        }
        return said().ifBlank { null }
    }

    // ---------- out ----------
    private fun onMic(pcm: ByteArray, voiced: Boolean) {
        if (voiced) voiceAt = SystemClock.uptimeMillis()
        // While the card is up its buttons are the answer. Speech would cancel the step instead.
        if (confirm?.showing == true) return
        send(LiveProtocol.media("audio", "audio/pcm;rate=16000", Base64.encodeToString(pcm, Base64.NO_WRAP)))
    }

    /** One frame a second while something is going on, one in three seconds otherwise. */
    private fun pace() {
        if (!ready || confirm?.showing == true) return
        val now = SystemClock.uptimeMillis()
        val busy = now - voiceAt < 1500 || now - toolAt < 4000
        if (now - frameAt < (if (busy) 1000 else 3000) || !session.idle()) return
        frameAt = now
        session.submit {
            val jpeg = if (ready) session.commands.frame() else null
            if (jpeg != null) send(LiveProtocol.media("video", "image/jpeg", Base64.encodeToString(jpeg, Base64.NO_WRAP)))
        }
    }

    // ---------- tools (command thread) ----------
    private val caller = Caller({ request() }, { title, detail -> confirm?.ask(title, detail) == true })

    private fun call(c: JSONObject) {
        val id = c.optString("id")
        val name = c.optString("name")
        val args = c.optJSONObject("args") ?: JSONObject()
        val at = epoch.get()
        toolAt = SystemClock.uptimeMillis()
        val accepted = session.submit {
            val result = try {
                if (id in cancelled) fail("cancelled", "사용자가 끼어들어 취소됨") else tool(name, args, at, id)
            } catch (e: Exception) { fail("internal", e.javaClass.simpleName) }
            toolAt = SystemClock.uptimeMillis()
            if (!cancelled.remove(id)) send(LiveProtocol.toolResponse(id, name, result))
        }
        if (!accepted) send(LiveProtocol.toolResponse(id, name, fail("busy", "잠시 후 다시")))
    }

    private fun fail(code: String, message: String): JSONObject =
        JSONObject().put("ok", false).put("error", code).put("message", message)

    private fun run(cmd: String, args: JSONObject = JSONObject()): JSONObject = session.commands.run(cmd, args, caller)

    private fun tool(name: String, args: JSONObject, at: Int, id: String): JSONObject = when (name) {
        "act" -> act(args.optJSONArray("lines") ?: JSONArray(), at, id)
        "look" -> settled()?.let { JSONObject().put("ok", true).put("screen", it.text()) } ?: lastError
        "check" -> run("check", JSONObject().put("condition", args.optString("question").take(300)))
        "ask_muse" -> {
            val why = args.optString("reason").take(500)
            VoiceInbox.add("[빠른 차선에서 넘김] $why (사용자 말: ${said()})")
            LaneLog.add("gemini", "뮤즈에게 넘김: $why")
            main.postDelayed({ end("뮤즈에게 넘겼습니다") }, 4000) // time to say so
            JSONObject().put("ok", true).put("note", "Muse has it. Tell the user in one short sentence.")
        }
        else -> fail("unknown_tool", name)
    }

    private fun act(lines: JSONArray, at: Int, id: String): JSONObject {
        if (lines.length() == 0) return fail("invalid_args", "no lines")
        val start = seen ?: settled() ?: return lastError
        val done = JSONArray()
        var trust = Trust.AS_SEEN
        var error: JSONObject? = null
        var tapped: Element? = null
        for (i in 0 until minOf(lines.length(), 12)) {
            val raw = lines.optString(i)
            val a = Act.parse(raw)
            if (a == null) { error = fail("invalid_line", raw.take(80)); break }
            if (epoch.get() != at || id in cancelled) { error = fail("stopped_by_user", "사용자가 멈추라고 했습니다"); break }
            if (!trust.permits(a)) { done.put("$raw: not run, the screen may have changed; decide from the new list"); break }
            if (++steps > MAX_STEPS) {
                error = fail("too_many_steps", "한 번의 지시로 ${MAX_STEPS}단계를 넘었습니다. 계속할지 사용자에게 물어보세요"); break
            }
            val target = when (a) {
                is Act.Tap -> start.element(a.n)
                is Act.LongPress -> start.element(a.n)
                else -> null
            }
            val r = perform(a, target, start)
            val ok = r.optBoolean("ok")
            LaneLog.add("action", describe(a, target) + if (ok) "" else " ✕ " + r.optString("error"))
            done.put("$raw: " + if (ok) "ok" else r.optString("error"))
            if (!ok) { error = r; break }
            tapped = if (a is Act.Tap) target else null
            trust = trust.after(a, target)
        }
        val now = settled()
        val out = JSONObject().put("ok", error == null).put("done", done)
        if (error != null) out.put("error", error.optString("error")).put("message", error.optString("message"))
        if (now == null) return out.put("screen_error", lastError.optString("error"))
        if (error == null && tapped != null && !tapped.isKey && !tapped.editable && now.signature == start.signature) out.put("unchanged", true)
        return out.put("screen", now.text())
    }

    private fun perform(a: Act, target: Element?, look: Screen): JSONObject = when (a) {
        is Act.Tap -> touch(target, look, false)
        is Act.LongPress -> touch(target, look, true)
        is Act.TapAt -> run("tap", JSONObject().put("x", a.x).put("y", a.y).put("what", a.what))
        is Act.Type -> run("type", JSONObject().put("text", a.text).put("replace", a.replace))
        is Act.Enter -> run("key", JSONObject().put("key", "enter"))
        is Act.Key -> run("key", JSONObject().put("key", a.name))
        // App names and plain web links only: an intent URI could carry an action of its own.
        is Act.Open ->
            if (a.app.contains(':') && !a.app.startsWith("https://")) fail("invalid_args", "앱 이름이나 https 주소만 됩니다")
            else run("launch", JSONObject().put("target", a.app))
        is Act.Scroll -> {
            val v = when (a.dir) {
                "down" -> intArrayOf(500, 750, 500, 300)
                "up" -> intArrayOf(500, 300, 500, 750)
                "left" -> intArrayOf(200, 500, 800, 500)
                else -> intArrayOf(800, 500, 200, 500)
            }
            run("swipe", JSONObject().put("x1", v[0]).put("y1", v[1]).put("x2", v[2]).put("y2", v[3]).put("ms", 300))
        }
        is Act.Wait -> run("wait", JSONObject().put("ms", a.ms))
    }

    private fun touch(target: Element?, look: Screen, long: Boolean): JSONObject {
        if (target == null) return fail("no_such_element", "목록에 없는 번호입니다")
        val e = current(target) ?: return fail("screen_changed", "그 요소가 사라졌거나 움직였습니다. 새 목록에서 고르세요")
        if (long) return run("long_press", JSONObject().put("x", e.x).put("y", e.y))
        if (!e.isKey && !e.editable) {
            val key = "${e.label}|${e.id}|${e.x},${e.y}|${look.signature}"
            sameTaps = if (key == lastTap) sameTaps + 1 else 0
            lastTap = key
            if (sameTaps >= 2) return fail("repeat_blocked", "같은 곳을 두 번 눌러도 변화가 없었습니다. 다른 방법을 쓰세요")
        }
        return run("tap", JSONObject().put("x", e.x).put("y", e.y).put("expect", if (e.editable) "" else e.label))
    }

    /** The element where it is now. An old look is read again, since pages move while people talk. */
    private fun current(e: Element): Element? {
        if (e.label.isNotEmpty() && SystemClock.uptimeMillis() - seenAt < 1500) return e
        val same = read()?.elements?.filter { it.sameControl(e) } ?: return null
        return same.firstOrNull { it.left == e.left && it.top == e.top } ?: same.singleOrNull()
    }

    private fun read(): Screen? {
        val r = run("ui_tree")
        val data = r.optJSONObject("data")
        if (!r.optBoolean("ok") || data == null) { lastError = r; return null }
        return Screen.parse(data)
    }

    /** Looks until two looks in a row are equal, at most about 1.5 s. */
    private fun settled(): Screen? {
        var last: Screen? = null
        for (i in 0 until 8) {
            Thread.sleep(150)
            val now = read()
            if (now == null) { seen = null; return null }
            val still = now.signature == last?.signature
            last = now
            if (still) break
        }
        seen = last
        seenAt = SystemClock.uptimeMillis()
        return last
    }

    /** For the log: what was done, never the text that was typed. */
    private fun describe(a: Act, target: Element?): String = when (a) {
        is Act.Tap -> "탭 " + target?.label.orEmpty().take(40)
        is Act.LongPress -> "길게 누름 " + target?.label.orEmpty().take(40)
        is Act.TapAt -> "탭 " + a.what.take(40)
        is Act.Type -> "입력 ${a.text.length}자"
        is Act.Enter -> "엔터"
        is Act.Scroll -> "스크롤 ${a.dir}"
        is Act.Key -> a.name
        is Act.Open -> "열기 ${a.app.take(40)}"
        is Act.Wait -> "대기 ${a.ms}ms"
    }

    private companion object { const val MAX_STEPS = 30 }
}

/** What happened in the fast lane, for Muse to read afterwards. In memory, gone with the session. */
object LaneLog {
    private val lines = ArrayDeque<JSONObject>()

    @Synchronized fun add(who: String, text: String) {
        lines.addLast(JSONObject().put("at", Instant.now().toString()).put("who", who).put("text", text.take(300)))
        while (lines.size > 300) lines.removeFirst()
    }

    @Synchronized fun all(): JSONArray {
        val a = JSONArray()
        lines.forEach { a.put(it) }
        return a
    }

    @Synchronized fun clear() { lines.clear() }
}

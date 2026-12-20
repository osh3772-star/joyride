package star.osh3772.musephone

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.app.KeyguardManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Path
import android.graphics.Rect
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Base64
import android.view.Display
import android.view.KeyEvent
import android.view.WindowManager
import android.view.accessibility.AccessibilityNodeInfo
import android.view.inputmethod.EditorInfo
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.time.Instant
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Who is driving. Muse asks the user itself and repeats with `confirmed`; the fast lane has nobody
 * in between, so [approve] puts a card on the phone and `confirmed` from its model is ignored.
 */
class Caller(val request: () -> String? = { null }, val approve: ((title: String, detail: String) -> Boolean)? = null)

class CmdError(val code: String, msg: String? = null, val data: JSONObject? = null) : Exception(msg ?: code)

/**
 * Executes protocol v1 commands. Runs on the session's single command thread; a result is
 * sent only after the action completed (gesture callback, launch observed), never "sent".
 */
class Commands(private val session: SessionService) {
    private val main = Handler(Looper.getMainLooper())
    private val judge get() = session.judge
    private var caller = Caller()
    /** What the gate decided for the running command; added to its result. */
    private var verdict: JSONObject? = null
    private var lastShotAt = 0L
    @Volatile var last: JSONObject? = null
        private set

    fun run(cmd: String, args: JSONObject, by: Caller = Caller({ args.optString("request").take(400) })): JSONObject {
        // wait_voice runs on its own thread next to other commands and never reaches the gate.
        if (cmd != "wait_voice") {
            caller = by; verdict = null
            if (by.approve != null) args.remove("confirmed")
        }
        val res = try {
            val data = exec(cmd, args)
            if (cmd != "wait_voice") verdict?.let { data.put("judge", it) }
            JSONObject().put("ok", true).put("data", data)
        } catch (e: CmdError) {
            JSONObject().put("ok", false).put("error", e.code).put("message", e.message).apply { e.data?.let { put("data", it) } }
        } catch (e: Exception) {
            JSONObject().put("ok", false).put("error", "internal").put("message", e.javaClass.simpleName)
        }
        // Remember the outcome only; never the screen content or typed text.
        last = JSONObject().put("cmd", cmd).put("ok", res.optBoolean("ok")).put("error", res.optString("error"))
            .put("at", Instant.now().toString())
        return res
    }

    private fun ax(): ControlService = ControlService.instance ?: throw CmdError("accessibility_off", "접근성 권한이 꺼져 있습니다")

    private fun locked(ax: ControlService): Boolean =
        ax.getSystemService(KeyguardManager::class.java)!!.isKeyguardLocked ||
            !ax.getSystemService(PowerManager::class.java)!!.isInteractive

    private fun screen(ax: ControlService): Rect = ax.getSystemService(WindowManager::class.java)!!.maximumWindowMetrics.bounds

    private fun activeRoot(ax: ControlService): AccessibilityNodeInfo? =
        ax.windows.firstOrNull { it.isActive }?.root ?: ax.rootInActiveWindow

    private fun foreground(ax: ControlService): String? = activeRoot(ax)?.packageName?.toString()

    private fun focusedField(ax: ControlService): AccessibilityNodeInfo? = ax.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)

    private fun passwordFocused(ax: ControlService): Boolean {
        val f = focusedField(ax)
        if (f != null && (f.isPassword || Safety.sensitiveInputType(f.inputType))) return true
        val info = ax.inputMethod?.currentInputEditorInfo
        return info != null && ax.inputMethod?.currentInputStarted == true && Safety.sensitiveInputType(info.inputType)
    }

    private fun blocked(pkg: String?): Boolean =
        pkg != null && (pkg == session.packageName || pkg in Safety.alwaysBlocked || pkg in Prefs.blockList(session))

    /** Gate every screen-touching command. */
    private fun guard(ax: ControlService, needsScreen: Boolean = true, passwordSensitive: Boolean = false) {
        if (locked(ax)) throw CmdError("screen_locked", "화면이 잠겨 있습니다. 잠금 해제는 대행하지 않습니다")
        if (session.paused()) throw CmdError("user_touch_pause", "사용자가 화면을 만지는 중입니다. 잠시 후 화면을 다시 확인하세요")
        if (needsScreen) {
            val pkg = foreground(ax)
            if (blocked(pkg)) throw CmdError("app_blocked", if (pkg == session.packageName)
                "뮤즈 폰 조종 앱 화면은 보호됩니다. key home 으로 나가세요" else "차단된 앱입니다: $pkg",
                JSONObject().put("package", pkg))
        }
        if (passwordSensitive && passwordFocused(ax)) throw CmdError("password_field_focused", "비밀번호 입력란이 포커스되어 있어 거부합니다. 사용자가 직접 입력해야 합니다")
    }

    private fun exec(cmd: String, a: JSONObject): JSONObject = when (cmd) {
        "status" -> status()
        "screenshot" -> screenshot()
        "ui_tree" -> uiTree(a.optBoolean("all"))
        "tap" -> tap(a)
        "long_press" -> longPress(a)
        "swipe" -> swipe(a)
        "type" -> type(a)
        "key" -> key(a.optString("key"), a.optBoolean("confirmed"))
        "launch" -> launch(a.optString("target"))
        "check" -> check(a.optString("condition"))
        "fastlane_start" -> session.startFast(a.optString("token"), a.optLong("expires_at"), a.optString("briefing"))
        "fastlane_stop" -> {
            val lane = session.fast ?: throw CmdError("fastlane_off", "빠른 차선이 켜져 있지 않습니다")
            lane.end("뮤즈가 정지")
            JSONObject()
        }
        "fastlane_log" -> JSONObject().put("state", session.fastState()).put("lines", LaneLog.all())
        "wait" -> { Thread.sleep(a.optLong("ms", 1000).coerceIn(0, 10_000)); JSONObject() }
        "wait_voice" -> waitVoice(a.optInt("timeout_s", 60).coerceIn(1, 300))
        else -> throw CmdError("invalid_args", "알 수 없는 명령: $cmd")
    }

    // ---------- status ----------
    private fun status(): JSONObject {
        val ax = ControlService.instance
        val out = JSONObject()
            .put("online", true)
            .put("lane", if (session.fast != null) "fast" else "muse")
            .put("fastlane", session.fastState())
            .put("judge", judge.state)
            .put("app_version", BuildConfigShim.versionName(session))
            .put("session_ends_at", Instant.ofEpochMilli(session.endsAt).toString())
            .put("remaining_s", ((session.endsAt - System.currentTimeMillis()) / 1000).coerceAtLeast(0))
            .put("accessibility", ax != null)
            .put("paused", session.paused())
            .put("voice_queue", VoiceInbox.size())
        last?.let { out.put("last", it) }
        if (ax != null) {
            val isLocked = locked(ax)
            out.put("screen_locked", isLocked)
            if (!isLocked) out.put("foreground", foreground(ax))
            val s = screen(ax)
            out.put("screen", JSONObject().put("w", s.width()).put("h", s.height()))
        }
        return out
    }

    // ---------- screenshot ----------
    private fun screenshot(): JSONObject {
        val ax = ax()
        guard(ax, passwordSensitive = true)
        val bmp = grab(ax) { ax.cursor.hidden { capture(ax) ?: run { Thread.sleep(400); capture(ax) } } }
        val w = bmp.width; val h = bmp.height
        return JSONObject().put("mime", "image/jpeg").put("width", w).put("height", h)
            .put("base64", Base64.encodeToString(jpeg(bmp, 70), Base64.NO_WRAP))
    }

    private fun grab(ax: ControlService, shoot: () -> Bitmap?): Bitmap {
        val wait = 350 - (SystemClock.uptimeMillis() - lastShotAt)
        if (wait > 0) Thread.sleep(wait)
        val bmp = shoot() ?: throw CmdError("screenshot_failed", "스크린샷 실패")
        lastShotAt = SystemClock.uptimeMillis()
        // Re-check after capture: a password field may have taken focus meanwhile.
        if (passwordFocused(ax)) { bmp.recycle(); throw CmdError("password_field_focused", "비밀번호 입력란이 포커스되어 있어 거부합니다") }
        if (bmp.width <= 720) return bmp
        val scaled = Bitmap.createScaledBitmap(bmp, 720, (bmp.height * 720L / bmp.width).toInt(), true)
        bmp.recycle()
        return scaled
    }

    private fun jpeg(bmp: Bitmap, quality: Int): ByteArray {
        val out = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.JPEG, quality, out)
        bmp.recycle()
        return out.toByteArray()
    }

    private var lastFrame = 0
    private var lastFrameAt = 0L

    /** One video frame for the fast lane, or null when there is nothing new or nothing allowed to show. */
    fun frame(): ByteArray? {
        val ax = ControlService.instance ?: return null
        if (locked(ax) || blocked(foreground(ax)) || passwordFocused(ax)) return null
        val bmp = try { grab(ax) { capture(ax) } } catch (_: CmdError) { return null }
        // A still screen is sent again only now and then; it would just fill the model's context.
        val tiny = Bitmap.createScaledBitmap(bmp, 36, 78, true)
        val px = IntArray(36 * 78)
        tiny.getPixels(px, 0, 36, 0, 0, 36, 78)
        if (tiny !== bmp) tiny.recycle()
        val sum = px.contentHashCode()
        val now = SystemClock.uptimeMillis()
        if (sum == lastFrame && now - lastFrameAt < 10_000) { bmp.recycle(); return null }
        lastFrame = sum; lastFrameAt = now
        return jpeg(bmp, 60)
    }

    private fun capture(ax: ControlService): Bitmap? {
        val latch = CountDownLatch(1)
        var result: AccessibilityService.ScreenshotResult? = null
        var error = 0
        ax.takeScreenshot(Display.DEFAULT_DISPLAY, ax.mainExecutor, object : AccessibilityService.TakeScreenshotCallback {
            override fun onSuccess(r: AccessibilityService.ScreenshotResult) { result = r; latch.countDown() }
            override fun onFailure(code: Int) { error = code; latch.countDown() }
        })
        if (!latch.await(5, TimeUnit.SECONDS)) throw CmdError("timeout", "스크린샷 응답 없음")
        if (error == AccessibilityService.ERROR_TAKE_SCREENSHOT_SECURE_WINDOW)
            throw CmdError("secure_window", "보안 화면이라 캡처할 수 없습니다(FLAG_SECURE). UI 트리를 쓰세요")
        val r = result ?: return null
        val buffer = r.hardwareBuffer
        return try {
            val hw = Bitmap.wrapHardwareBuffer(buffer, r.colorSpace) ?: return null
            hw.copy(Bitmap.Config.ARGB_8888, false).also { hw.recycle() }
        } finally { buffer.close() }
    }

    // ---------- ui tree ----------
    private fun uiTree(all: Boolean): JSONObject {
        val ax = ax()
        guard(ax, passwordSensitive = true)
        val root = activeRoot(ax) ?: throw CmdError("no_window", "활성 창을 찾지 못했습니다")
        val s = screen(ax)
        val elements = JSONArray()
        val stack = ArrayDeque<AccessibilityNodeInfo>()
        stack.addLast(root)
        var visited = 0
        val r = Rect()
        while (stack.isNotEmpty() && elements.length() < 400 && visited < 4000) {
            val n = stack.removeLast()
            visited++
            if (!n.isVisibleToUser) continue
            for (i in n.childCount - 1 downTo 0) n.getChild(i)?.let(stack::addLast)
            n.getBoundsInScreen(r)
            if (!r.intersect(s) || r.isEmpty) continue
            val password = n.isPassword || Safety.sensitiveInputType(n.inputType)
            val text = if (password || n.isShowingHintText) "" else n.text?.toString().orEmpty()
            val desc = n.contentDescription?.toString().orEmpty()
            val interesting = text.isNotBlank() || desc.isNotBlank() || n.isClickable || n.isLongClickable ||
                n.isEditable || n.isScrollable || n.isCheckable || password
            if (!all && !interesting) continue
            val e = JSONObject()
                .put("text", text.take(200))
                .put("desc", desc.take(200))
                .put("class", n.className?.toString()?.substringAfterLast('.').orEmpty())
                .put("bounds", JSONArray().put(Coords.toNorm(r.left, s.width())).put(Coords.toNorm(r.top, s.height()))
                    .put(Coords.toNorm(r.right, s.width())).put(Coords.toNorm(r.bottom, s.height())))
                .put("clickable", n.isClickable)
                .put("editable", n.isEditable)
            n.viewIdResourceName?.substringAfter(":id/")?.let { e.put("id", it) }
            if (n.isScrollable) e.put("scrollable", true)
            if (n.isCheckable) e.put("checked", n.isChecked)
            if (n.isSelected) e.put("selected", true)
            if (n.isFocused) e.put("focused", true)
            if (!n.isEnabled) e.put("enabled", false)
            if (n.isShowingHintText && !password) e.put("hint", n.text?.toString().orEmpty().take(100))
            if (password) e.put("password", true)
            elements.put(e)
        }
        return JSONObject().put("package", root.packageName?.toString().orEmpty())
            .put("screen", JSONObject().put("w", s.width()).put("h", s.height()))
            .put("truncated", stack.isNotEmpty())
            .put("elements", elements)
    }

    // ---------- risky-label detection ----------
    private fun labelOf(node: AccessibilityNodeInfo): String {
        val parts = mutableListOf<String>()
        val q = ArrayDeque<AccessibilityNodeInfo>(); q.add(node)
        var seen = 0
        while (q.isNotEmpty() && seen < 12) {
            val n = q.removeFirst(); seen++
            // Hint text ("메시지 보내기") describes the field, not an action.
            if (!n.isPassword && !n.isShowingHintText) n.text?.let { parts += it.toString() }
            n.contentDescription?.let { parts += it.toString() }
            for (i in 0 until n.childCount) n.getChild(i)?.let(q::addLast)
        }
        return parts.joinToString(" ").take(300)
    }

    /** Deepest clickable node under the point. */
    private fun clickableAt(root: AccessibilityNodeInfo, x: Int, y: Int): AccessibilityNodeInfo? {
        var best: AccessibilityNodeInfo? = null
        val stack = ArrayDeque<AccessibilityNodeInfo>(); stack.add(root)
        val r = Rect(); var visited = 0
        while (stack.isNotEmpty() && visited < 3000) {
            val n = stack.removeLast(); visited++
            if (!n.isVisibleToUser) continue
            n.getBoundsInScreen(r)
            if (!r.contains(x, y)) continue
            if (n.isClickable || n.isLongClickable) best = n
            for (i in 0 until n.childCount) n.getChild(i)?.let(stack::addLast)
        }
        return best
    }

    /** Visible labels of the active window, without passwords, typed text, numbers or addresses. */
    private fun screenText(root: AccessibilityNodeInfo, maxItems: Int, maxChars: Int): String {
        val parts = LinkedHashSet<String>()
        val stack = ArrayDeque<AccessibilityNodeInfo>(); stack.add(root)
        var visited = 0; var chars = 0
        while (stack.isNotEmpty() && visited < 3000 && parts.size < maxItems && chars < maxChars) {
            val n = stack.removeLast(); visited++
            if (!n.isVisibleToUser) continue
            for (i in n.childCount - 1 downTo 0) n.getChild(i)?.let(stack::addLast)
            if (n.isPassword || n.isEditable || Safety.sensitiveInputType(n.inputType)) continue
            val t = (n.text ?: n.contentDescription)?.toString()?.trim().orEmpty()
            if (t.isNotEmpty() && parts.add(JudgePolicy.redact(t.take(120)))) chars += t.length.coerceAtMost(120)
        }
        return parts.joinToString(" | ")
    }

    /** System UI that is not the shade, quick settings or volume panel (Joyride's check). */
    private fun systemDialog(root: AccessibilityNodeInfo): Boolean =
        root.packageName?.toString() == "com.android.systemui" && Safety.systemPanels.none {
            root.findAccessibilityNodeInfosByViewId("com.android.systemui:id/$it").isNotEmpty()
        }

    private fun appName(ax: ControlService, pkg: String?): String = try {
        val pm = ax.packageManager
        pm.getApplicationLabel(pm.getApplicationInfo(pkg.orEmpty(), 0)).toString()
    } catch (_: Exception) { pkg.orEmpty() }

    /**
     * The one gate before a step that presses something, for both lanes: word rule plus Jev.
     * Returns when the step may run; throws when it needs, or was refused, the user's yes.
     */
    private fun gate(ax: ControlService, root: AccessibilityNodeInfo?, action: String, target: String, ruleWord: String?, confirmed: Boolean) {
        if (confirmed) return
        val app = appName(ax, root?.packageName?.toString())
        val facts = JSONObject().put("app", app).put("action", action).put("target", JudgePolicy.redact(target.take(160)))
        if (judge.enabled()) {
            caller.request()?.takeIf { it.isNotBlank() }?.let { facts.put("user_request", JudgePolicy.redact(it)) }
            if (root != null && Prefs.judgeContext(session)) facts.put("screen", screenText(root, 40, 1200))
        }
        val s = judge.risk(facts)
        // System dialogs (share the screen, allow USB debugging) are the user's to answer.
        val word = ruleWord ?: if (root != null && systemDialog(root)) "시스템 창" else null
        val why = JudgePolicy.reason(word, s, judge.threshold("irreversible"), judge.threshold("requested"))
        val info = JSONObject().put("by", if (s != null) "jev" else "rules")
        if (s != null) { info.put("irreversible", s.irreversible); s.requested?.let { info.put("requested", it) } }
        why?.let { info.put("reason", it) }
        word?.let { info.put("word", it) }
        verdict = info
        if (why == null) return
        val requested = s?.requested
        val offTask = requested != null && requested < judge.threshold("requested")
        val text = if (why == "off_task") "지시하신 일과 다른 동작으로 보입니다" else
            "되돌리기 어려운 동작으로 보입니다" + if (offTask) ". 지시하신 일과도 달라 보입니다" else ""
        val ask = caller.approve ?: throw CmdError("confirmation_required",
            "$text. 사용자 확인 후 --confirmed 로 다시 실행하세요", JSONObject().put("label", target.take(80)).put("judge", info))
        if (!ask("$app · ${target.take(60)}", text)) throw CmdError("user_declined", "사용자가 허락하지 않았습니다. 다시 시도하지 마세요")
        guard(ax) // the phone may have been locked or moved to a blocked app while the card was up
    }

    private fun describe(node: AccessibilityNodeInfo): String = labelOf(node).ifBlank {
        "(이름 없는 버튼" + node.viewIdResourceName?.substringAfter(":id/")?.let { ", id=$it" }.orEmpty() + ")"
    }

    /** Whether some element under the point still carries the label the caller chose it by. */
    private fun shows(root: AccessibilityNodeInfo, x: Int, y: Int, key: String): Boolean {
        val stack = ArrayDeque<AccessibilityNodeInfo>(); stack.add(root)
        val r = Rect(); var visited = 0
        while (stack.isNotEmpty() && visited < 3000) {
            val n = stack.removeLast(); visited++
            if (!n.isVisibleToUser) continue
            n.getBoundsInScreen(r)
            if (r.contains(x, y) && listOf(n.text, n.contentDescription).any { it != null && Safety.labelKey(it.toString()).contains(key) }) return true
            // Children may stick out of their parent, so the parent's bounds do not rule them out.
            for (i in 0 until n.childCount) n.getChild(i)?.let(stack::addLast)
        }
        return false
    }

    /** Asks Jev whether something is true of the current screen; cheaper than another look. */
    private fun check(condition: String): JSONObject {
        val ax = ax(); guard(ax, passwordSensitive = true)
        if (condition.isBlank() || condition.length > 300) throw CmdError("invalid_args", "확인할 내용은 1–300자")
        val root = activeRoot(ax) ?: throw CmdError("no_window", "활성 창을 찾지 못했습니다")
        val p = judge.check(appName(ax, root.packageName?.toString()), screenText(root, 150, 5000), condition)
        return JSONObject().put("answer", JudgePolicy.answer(p, judge.threshold("check"))).put("probability", p)
    }

    // ---------- gestures ----------
    private fun gesture(path: Path, durationMs: Long): Boolean {
        val ax = ax()
        ax.markOwnAction(durationMs)
        val latch = CountDownLatch(1)
        var ok = false
        main.post {
            val g = GestureDescription.Builder().addStroke(GestureDescription.StrokeDescription(path, 0, durationMs)).build()
            val accepted = try {
                ax.dispatchGesture(g, object : AccessibilityService.GestureResultCallback() {
                    override fun onCompleted(d: GestureDescription) { ok = true; latch.countDown() }
                    override fun onCancelled(d: GestureDescription) { latch.countDown() }
                }, main)
            } catch (_: RuntimeException) { false }
            if (!accepted) latch.countDown()
        }
        if (!latch.await(durationMs + 5000, TimeUnit.MILLISECONDS)) throw CmdError("timeout", "제스처 완료 신호 없음")
        if (!ok && session.paused()) throw CmdError("user_touch_pause", "사용자 터치로 제스처가 취소되었습니다")
        return ok
    }

    private fun point(a: JSONObject, xs: String, ys: String, s: Rect): Pair<Float, Float> {
        if (!a.has(xs) || !a.has(ys)) throw CmdError("invalid_args", "$xs/$ys 가 필요합니다")
        val x = a.getInt(xs); val y = a.getInt(ys)
        if (x !in 0..1000 || y !in 0..1000) throw CmdError("invalid_args", "좌표는 0–1000 정규화 값이어야 합니다")
        return s.left + Coords.toPx(x, s.width()) to s.top + Coords.toPx(y, s.height())
    }

    private fun tap(a: JSONObject): JSONObject {
        val ax = ax()
        guard(ax)
        val confirmed = a.optBoolean("confirmed")
        val s = screen(ax)
        val root = activeRoot(ax) ?: throw CmdError("no_window", "활성 창을 찾지 못했습니다")
        if (a.has("text")) return tapText(ax, root, a.getString("text"), confirmed, s)
        val (px, py) = point(a, "x", "y", s)
        // Focusing a text field is never the irreversible step; its submit key is gated instead.
        val node = clickableAt(root, px.toInt(), py.toInt())
        val before = node?.let(::describe)
        val expect = Safety.labelKey(a.optString("expect"))
        if (expect.isNotEmpty() && !shows(root, px.toInt(), py.toInt(), expect.take(40)))
            throw CmdError("screen_changed", "그 자리의 내용이 바뀌었습니다. 화면을 다시 확인하세요")
        if (node?.isEditable != true) {
            // Web pages and games expose no node; then the caller's own words are all there is to judge.
            val target = before ?: a.optString("what")
            if (target.isNotBlank()) gate(ax, root, "tap", target, Safety.riskyWord(if (node != null) labelOf(node) else target), confirmed)
            // The card may have been up for a while; never press something other than what was approved.
            if (verdict?.has("reason") == true && before != null &&
                activeRoot(ax)?.let { clickableAt(it, px.toInt(), py.toInt()) }?.let(::describe) != before)
                throw CmdError("screen_changed", "확인하는 동안 화면이 바뀌어 누르지 않았습니다")
        }
        ax.cursor.moveTo(px, py); ax.cursor.ripple(px, py)
        if (!gesture(Path().apply { moveTo(px, py) }, 50)) throw CmdError("gesture_failed", "탭이 취소되었습니다")
        return JSONObject().put("x", a.getInt("x")).put("y", a.getInt("y")).put("method", "gesture")
    }

    private fun tapText(ax: ControlService, root: AccessibilityNodeInfo, want: String, confirmed: Boolean, s: Rect): JSONObject {
        val key = want.trim()
        val exact = mutableListOf<AccessibilityNodeInfo>(); val partial = mutableListOf<AccessibilityNodeInfo>()
        val stack = ArrayDeque<AccessibilityNodeInfo>(); stack.add(root)
        var visited = 0
        while (stack.isNotEmpty() && visited < 3000) {
            val n = stack.removeLast(); visited++
            if (!n.isVisibleToUser) continue
            for (i in 0 until n.childCount) n.getChild(i)?.let(stack::addLast)
            if (n.isPassword) continue
            val labels = listOfNotNull(n.text?.toString()?.trim(), n.contentDescription?.toString()?.trim()).filter { it.isNotEmpty() }
            if (labels.any { it.equals(key, ignoreCase = true) }) exact += n
            else if (labels.any { it.contains(key, ignoreCase = true) }) partial += n
        }
        val found = exact.firstOrNull() ?: partial.firstOrNull()
            ?: throw CmdError("not_found", "화면에서 '$key' 를 찾지 못했습니다. ui 로 확인하세요")
        var target: AccessibilityNodeInfo? = found
        var depth = 0
        while (target != null && !target.isClickable && depth < 6) { target = target.parent; depth++ }
        // Judge by what was matched plus the clickable target's own label, not every text inside a
        // large container (a chat row would otherwise match its input hint "...메시지 보내기").
        val own = listOfNotNull(found.text, found.contentDescription, target?.text, target?.contentDescription)
            .joinToString(" ")
        val inner = target?.takeIf { it.childCount <= 3 }?.let(::labelOf).orEmpty()
        val label = listOf(own, inner).joinToString(" ").trim()
        if ((target ?: found).isEditable.not()) gate(ax, root, "tap", label, Safety.riskyWord(label), confirmed)
        if (verdict?.has("reason") == true && !found.refresh())
            throw CmdError("screen_changed", "확인하는 동안 화면이 바뀌어 누르지 않았습니다")
        val r = Rect(); (target ?: found).getBoundsInScreen(r)
        val bounds = JSONArray().put(Coords.toNorm(r.left, s.width())).put(Coords.toNorm(r.top, s.height()))
            .put(Coords.toNorm(r.right, s.width())).put(Coords.toNorm(r.bottom, s.height()))
        ax.cursor.moveTo(r.exactCenterX(), r.exactCenterY()); ax.cursor.ripple(r.exactCenterX(), r.exactCenterY())
        if (target != null && target.isClickable) {
            ax.markOwnAction(0)
            if (target.performAction(AccessibilityNodeInfo.ACTION_CLICK))
                return JSONObject().put("method", "node").put("matched", if (exact.isNotEmpty()) "exact" else "partial").put("bounds", bounds)
        }
        found.getBoundsInScreen(r)
        if (!gesture(Path().apply { moveTo(r.exactCenterX(), r.exactCenterY()) }, 50)) throw CmdError("gesture_failed", "탭이 취소되었습니다")
        return JSONObject().put("method", "gesture").put("matched", if (exact.isNotEmpty()) "exact" else "partial").put("bounds", bounds)
    }

    private fun longPress(a: JSONObject): JSONObject {
        val ax = ax(); guard(ax)
        val (px, py) = point(a, "x", "y", screen(ax))
        val ms = a.optLong("ms", 700).coerceIn(400, 5000)
        ax.cursor.moveTo(px, py); ax.cursor.ripple(px, py, long = true)
        if (!gesture(Path().apply { moveTo(px, py) }, ms)) throw CmdError("gesture_failed", "길게 누르기가 취소되었습니다")
        return JSONObject().put("ms", ms)
    }

    private fun swipe(a: JSONObject): JSONObject {
        val ax = ax(); guard(ax)
        val s = screen(ax)
        val (x1, y1) = point(a, "x1", "y1", s)
        val (x2, y2) = point(a, "x2", "y2", s)
        val ms = a.optLong("ms", 300).coerceIn(50, 5000)
        ax.cursor.moveTo(x1, y1, 150); ax.cursor.trail(x1, y1, x2, y2, ms)
        if (!gesture(Path().apply { moveTo(x1, y1); lineTo(x2, y2) }, ms)) throw CmdError("gesture_failed", "스와이프가 취소되었습니다")
        return JSONObject().put("ms", ms)
    }

    // ---------- text & keys ----------
    private fun type(a: JSONObject): JSONObject {
        val ax = ax(); guard(ax, passwordSensitive = true)
        val text = a.optString("text")
        if (text.isEmpty() || text.length > 8192) throw CmdError("invalid_args", "텍스트는 1–8192자")
        val node = focusedField(ax)?.takeIf { it.isEditable }
            ?: throw CmdError("no_focused_field", "포커스된 입력란이 없습니다. 먼저 입력란을 탭하세요")
        // Some apps ask for codes and card numbers in plain text fields; go by the field's own name.
        Safety.secretField("${node.hintText ?: ""} ${node.contentDescription ?: ""} ${node.viewIdResourceName?.substringAfter(":id/") ?: ""}")?.let {
            throw CmdError("sensitive_field", "'$it' 입력란입니다. 사용자가 직접 입력해야 합니다")
        }
        val existing = if (node.isShowingHintText) "" else node.text?.toString().orEmpty()
        val wanted = if (a.optBoolean("replace")) text else existing + text
        var method = "set_text"
        ax.markOwnAction(0)
        var ok = node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, wanted)
        })
        if (ok) { node.refresh(); ok = node.text?.toString()?.contains(text) == true }
        if (!ok) {
            val ime = ax.inputMethod
            val conn = if (ime?.currentInputStarted == true) ime.currentInputConnection else null
            if (conn != null) {
                if (a.optBoolean("replace")) conn.performContextMenuAction(android.R.id.selectAll)
                conn.commitText(text, 1, null); method = "ime_commit"; ok = true
            } else {
                // Last resort: paste through the clipboard (marked sensitive so it is not previewed).
                val cm = ax.getSystemService(ClipboardManager::class.java)!!
                val clip = ClipData.newPlainText("muse", text)
                clip.description.extras = android.os.PersistableBundle().apply { putBoolean("android.content.extra.IS_SENSITIVE", true) }
                cm.setPrimaryClip(clip)
                ok = node.performAction(AccessibilityNodeInfo.ACTION_PASTE); method = "paste"
            }
        }
        if (!ok) throw CmdError("type_failed", "입력에 실패했습니다")
        Thread.sleep(150)
        node.refresh()
        val verified = !node.isShowingHintText && node.text?.toString()?.contains(text) == true
        val out = JSONObject().put("method", method).put("verified", verified).put("length", text.length)
        if (a.optBoolean("submit")) out.put("submit", key("enter", a.optBoolean("confirmed")))
        return out
    }

    private fun key(name: String, confirmed: Boolean): JSONObject {
        val ax = ax()
        val global = when (name) {
            "back" -> AccessibilityService.GLOBAL_ACTION_BACK
            "home" -> AccessibilityService.GLOBAL_ACTION_HOME
            "recents" -> AccessibilityService.GLOBAL_ACTION_RECENTS
            "notifications" -> AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS
            "quick_settings" -> AccessibilityService.GLOBAL_ACTION_QUICK_SETTINGS
            else -> null
        }
        if (global != null) {
            guard(ax, needsScreen = false)
            ax.markOwnAction(0)
            if (!ax.performGlobalAction(global)) throw CmdError("key_failed", "$name 실패")
            Thread.sleep(250)
            return JSONObject().put("key", name)
        }
        guard(ax, passwordSensitive = true)
        val ime = ax.inputMethod
        val info = if (ime?.currentInputStarted == true) ime.currentInputEditorInfo else null
        val conn = if (info != null) ime?.currentInputConnection else null
        when (name) {
            "enter" -> {
                val action = (info?.imeOptions ?: 0) and EditorInfo.IME_MASK_ACTION
                val sends = action == EditorInfo.IME_ACTION_SEND
                if (action != EditorInfo.IME_ACTION_SEARCH && action != EditorInfo.IME_ACTION_NEXT) {
                    val field = focusedField(ax)
                    val hint = field?.hintText?.toString()?.ifBlank { null } ?: "입력란"
                    gate(ax, activeRoot(ax), if (sends) "press enter on the keyboard (send)" else "press enter on the keyboard",
                        hint, if (sends) "전송" else null, confirmed)
                }
                ax.markOwnAction(0)
                if (conn != null) {
                    if (action in EditorInfo.IME_ACTION_GO..EditorInfo.IME_ACTION_PREVIOUS &&
                        (info!!.imeOptions and EditorInfo.IME_FLAG_NO_ENTER_ACTION) == 0) conn.performEditorAction(action)
                    else sendKey(conn, KeyEvent.KEYCODE_ENTER)
                } else {
                    val node = focusedField(ax) ?: throw CmdError("no_focused_field", "포커스된 입력란이 없습니다")
                    if (!node.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id))
                        throw CmdError("key_failed", "enter 실패")
                }
                return JSONObject().put("key", name).put("ime_action", action)
            }
            "delete" -> {
                if (conn != null) sendKey(conn, KeyEvent.KEYCODE_DEL)
                else {
                    val node = focusedField(ax)?.takeIf { it.isEditable } ?: throw CmdError("no_focused_field", "포커스된 입력란이 없습니다")
                    val t = if (node.isShowingHintText) "" else node.text?.toString().orEmpty()
                    node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply {
                        putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, t.dropLast(1))
                    })
                }
                return JSONObject().put("key", name)
            }
        }
        throw CmdError("invalid_args", "지원하지 않는 키: $name")
    }

    private fun sendKey(conn: android.accessibilityservice.InputMethod.AccessibilityInputConnection?, code: Int) {
        conn ?: return
        val now = SystemClock.uptimeMillis()
        conn.sendKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_DOWN, code, 0))
        conn.sendKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_UP, code, 0))
    }

    // ---------- launch ----------
    private fun launch(target: String): JSONObject {
        val ax = ax()
        guard(ax, needsScreen = false)
        if (target.isBlank()) throw CmdError("invalid_args", "launch 대상이 필요합니다")
        val pm = ax.packageManager
        val intent: Intent
        var label: String? = null
        if (target.contains("://") || target.startsWith("intent:")) {
            intent = if (target.startsWith("intent:")) Intent.parseUri(target, Intent.URI_INTENT_SCHEME).apply { selector = null; component = null }
            else Intent(Intent.ACTION_VIEW, Uri.parse(target))
            intent.addCategory(Intent.CATEGORY_BROWSABLE)
        } else {
            val direct = if (target.contains('.') && !target.contains(' ')) pm.getLaunchIntentForPackage(target) else null
            if (direct != null) intent = direct
            else {
                val k = Safety.labelKey(target)
                fun find(apps: List<Pair<String, android.content.pm.ActivityInfo>>): List<Pair<String, android.content.pm.ActivityInfo>> {
                    var m = apps.filter { Safety.labelKey(it.first) == k }
                    if (m.isEmpty()) m = apps.filter { Safety.labelKey(it.first).contains(k) || it.second.packageName.contains(k) }
                    return m.distinctBy { it.second.packageName }
                }
                // Loading every label takes seconds; reuse it, and reload once on a miss (new install).
                var distinct = find(launcherApps(ax, fresh = false))
                if (distinct.isEmpty()) distinct = find(launcherApps(ax, fresh = true))
                when {
                    distinct.isEmpty() -> throw CmdError("not_found", "'$target' 앱을 찾지 못했습니다")
                    distinct.size > 1 -> throw CmdError("ambiguous", "여러 앱이 일치합니다. 패키지명으로 다시 지정하세요",
                        JSONObject().put("candidates", JSONArray().apply {
                            distinct.take(10).forEach { put(JSONObject().put("label", it.first).put("package", it.second.packageName)) }
                        }))
                }
                val (l, info) = distinct.first()
                label = l
                intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
                    .setClassName(info.packageName, info.name)
            }
        }
        val resolved = intent.`package` ?: intent.component?.packageName
            ?: pm.resolveActivity(intent, 0)?.activityInfo?.packageName
        if (blocked(resolved)) throw CmdError("app_blocked", "차단된 앱입니다: $resolved")
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
        try { ax.startActivity(intent) } catch (e: Exception) { throw CmdError("launch_failed", "실행 실패: ${e.javaClass.simpleName}") }
        // Report completion: wait until the app is actually in front (max 3 s).
        var fg: String? = null
        val until = SystemClock.uptimeMillis() + 3000
        while (SystemClock.uptimeMillis() < until) {
            fg = foreground(ax)
            if (resolved == null || fg == resolved) break
            Thread.sleep(150)
        }
        return JSONObject().put("package", resolved).put("label", label).put("foreground", fg)
            .put("in_front", resolved != null && fg == resolved)
    }

    private var appsCache: List<Pair<String, android.content.pm.ActivityInfo>>? = null
    private var appsAt = 0L

    private fun launcherApps(ax: ControlService, fresh: Boolean): List<Pair<String, android.content.pm.ActivityInfo>> {
        val now = SystemClock.uptimeMillis()
        appsCache?.let { if (!fresh && now - appsAt < 30 * 60_000) return it }
        val pm = ax.packageManager
        val list = pm.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0)
            .map { it.loadLabel(pm).toString() to it.activityInfo }
            .filter { it.second.packageName != ax.packageName }
        appsCache = list; appsAt = now
        return list
    }

    // ---------- voice ----------
    private fun waitVoice(timeoutS: Int): JSONObject {
        val v = VoiceInbox.poll(timeoutS * 1000L) ?: throw CmdError("timeout", "${timeoutS}초 동안 음성 입력이 없었습니다")
        return JSONObject().put("type", "voice").put("text", v.first).put("ts", Instant.ofEpochMilli(v.second).toString())
    }
}

/** Avoids generating BuildConfig just for the version string. */
object BuildConfigShim {
    fun versionName(ctx: android.content.Context): String =
        try { ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName ?: "?" } catch (_: Exception) { "?" }
}

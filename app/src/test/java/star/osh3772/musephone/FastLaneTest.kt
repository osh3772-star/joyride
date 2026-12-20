package star.osh3772.musephone

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class FastLaneTest {
    private fun node(text: String = "", desc: String = "", click: Boolean = false, edit: Boolean = false, top: Int = 100) =
        JSONObject().put("text", text).put("desc", desc).put("clickable", click).put("editable", edit)
            .put("bounds", JSONArray().put(100).put(top).put(300).put(top + 40))

    private fun screen(vararg nodes: JSONObject): Screen =
        Screen.parse(JSONObject().put("package", "com.x").put("elements", JSONArray().apply { nodes.forEach { put(it) } }))

    @Test fun actLines() {
        assertEquals(Act.Tap(12), Act.parse("tap 12"))
        assertEquals(Act.Tap(12), Act.parse(" tap #12 "))
        assertEquals(Act.LongPress(3), Act.parse("long 3"))
        assertEquals(Act.Type("우산 \"큰\" 거", false), Act.parse("type \"우산 \\\"큰\\\" 거\""))
        assertEquals(Act.Type("새 글", true), Act.parse("replace \"새 글\""))
        assertEquals(Act.Open("카카오톡"), Act.parse("open \"카카오톡\""))
        assertEquals(Act.TapAt(500, 930, "장바구니"), Act.parse("tap_at 500 930 \"장바구니\""))
        assertEquals(Act.Scroll("down"), Act.parse("scroll down"))
        assertEquals(Act.Enter, Act.parse("enter"))
        assertEquals(Act.Key("home"), Act.parse("home"))
        for (bad in listOf("", "tap", "tap 우산", "tap_at 1200 5 \"x\"", "scroll sideways", "wait 99999", "type 우산", "tap 1; tap 2", "lock"))
            assertNull(bad, Act.parse(bad))
    }

    @Test fun trustEndsABatchWhenTheScreenMayHaveChanged() {
        val s = screen(node("검색", click = true), node(edit = true), node("7", click = true))
        val button = s.element(1); val field = s.element(2); val key = s.element(3)
        assertTrue(key!!.isKey)
        assertEquals(Trust.AS_SEEN, Trust.AS_SEEN.after(Act.Tap(3), key))
        val typing = Trust.AS_SEEN.after(Act.Tap(2), field)
        assertTrue(typing.permits(Act.Type("a", false)) && typing.permits(Act.Enter))
        assertFalse(typing.permits(Act.Tap(1)))
        val unknown = Trust.AS_SEEN.after(Act.Tap(1), button)
        assertFalse(unknown.permits(Act.Tap(1)) || unknown.permits(Act.Type("a", false)) || unknown.permits(Act.Key("back")))
        assertTrue(unknown.permits(Act.Open("설정")))
    }

    @Test fun screenListing() {
        val s = screen(node("전송", click = true), node(), node(click = true).put("id", "send_button"), node(edit = true).put("hint", "메시지 입력"))
        assertEquals(3, s.elements.size) // the empty, inert node is dropped
        assertEquals("app: com.x\n1 button \"전송\"\n2 button @200,120 id:send_button\n3 field \"메시지 입력\"", s.text())
        assertEquals(s.signature, screen(node("전송", click = true), node(click = true).put("id", "send_button"), node(edit = true).put("hint", "메시지 입력")).signature)
        assertNotEquals(s.signature, screen(node("전송", click = true, top = 140)).signature)
        assertNull(s.element(0)); assertNull(s.element(9))
    }

    @Test fun stopWordsOnlyWhenTheyAreEverythingSaid() {
        for (yes in listOf("멈춰", "멈춰!", "그만해", "야 그만", "잠깐만요", "멈춰 멈춰", "Stop.", "취소")) assertTrue(yes, LocalVoice.isStop(yes))
        for (no in listOf("", "타이머 멈춰줘 그리고 홈으로", "주문 취소 내역 보여줘", "그만큼 추가해")) assertFalse(no, LocalVoice.isStop(no))
    }

    @Test fun judgePolicyOnlyAddsConfirmations() {
        fun why(word: String?, s: Scores?) = JudgePolicy.reason(word, s, 0.35, 0.3)
        assertNull(why(null, Scores(0.01, 0.99)))
        assertEquals("irreversible", why(null, Scores(0.9, 0.99)))
        assertEquals("off_task", why(null, Scores(0.01, 0.02)))
        assertNull(why(null, Scores(0.01, null))) // unknown request: no opinion
        assertEquals("rule", why("삭제", Scores(0.0, 1.0))) // Jev cannot wave a risky word through
        assertEquals("rule", why("삭제", null)) // Jev down: the word rule still holds
        assertNull(why(null, null))
        assertEquals("yes", JudgePolicy.answer(0.9, 0.7))
        assertEquals("unsure", JudgePolicy.answer(0.5, 0.7))
        assertEquals("no", JudgePolicy.answer(0.1, 0.7))
    }

    @Test fun redaction() {
        assertEquals("전화 [번호]로", JudgePolicy.redact("전화 010-1234-5678로"))
        assertEquals("인증번호 [번호]", JudgePolicy.redact("인증번호 482913"))
        assertEquals("[메일] 로 전송", JudgePolicy.redact("a.b+c@example.co.kr 로 전송"))
        assertEquals("3개 12,900원", JudgePolicy.redact("3개 12,900원"))
    }

    @Test fun secretFields() {
        assertEquals("인증번호", Safety.secretField("인증 번호 6자리"))
        assertEquals("cvc", Safety.secretField("CVC"))
        assertEquals("pin", Safety.secretField("edit_pin_input"))
        assertNull(Safety.secretField("배송 메시지"))
        assertNull(Safety.secretField("shipping address"))
        assertNull(Safety.secretField("  "))
    }

    @Test fun liveSetup() {
        val s = LiveProtocol.setup("이름은 비밀", null).getJSONObject("setup")
        assertEquals("models/gemini-live-1", s.getString("model"))
        assertFalse(s.getJSONObject("sessionResumption").has("handle"))
        assertTrue(s.getJSONObject("contextWindowCompression").has("slidingWindow"))
        val names = s.getJSONArray("tools").getJSONObject(0).getJSONArray("functionDeclarations")
            .let { a -> (0 until a.length()).map { a.getJSONObject(it).getString("name") } }
        assertEquals(listOf("act", "look", "check", "ask_muse"), names)
        assertEquals("h1", LiveProtocol.setup("", "h1").getJSONObject("setup").getJSONObject("sessionResumption").getString("handle"))
    }

    @Test fun shippedJudgeFileIsComplete() {
        val cfg = JSONObject(File("src/main/assets/judge.json").readText())
        assertTrue(cfg.getString("url").startsWith("https://") && cfg.getString("url").endsWith("/systemone"))
        for (q in listOf("irreversible", "requested")) {
            assertEquals("noul", cfg.getJSONObject("questions").getJSONObject(q).getString("type"))
            assertTrue(cfg.getJSONObject("thresholds").getDouble(q) in 0.05..0.95)
        }
        assertTrue(cfg.getJSONObject("check").getString("instructions").endsWith(" "))
    }
}

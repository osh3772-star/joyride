package star.osh3772.musephone

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SafetyTest {
    @Test fun coordsRoundTrip() {
        assertEquals(0f, Coords.toPx(0, 1080), 0.01f)
        assertEquals(1079f, Coords.toPx(1000, 1080), 0.01f)
        assertEquals(539.5f, Coords.toPx(500, 1080), 0.01f)
        assertEquals(1079f, Coords.toPx(5000, 1080), 0.01f) // clamped
        assertEquals(500, Coords.toNorm(1170, 2340))
        assertEquals(1000, Coords.toNorm(2340, 2340))
        assertEquals(0, Coords.toNorm(-5, 2340))
    }

    @Test fun tokenCompare() {
        val t = Tokens.generate()
        assertEquals(32, t.length)
        assertTrue(Tokens.matches(t, t))
        assertFalse(Tokens.matches(t, t.dropLast(1) + "x"))
        assertFalse(Tokens.matches(t, ""))
        assertFalse(Tokens.matches(null, null))
        assertNotEquals(t, Tokens.generate())
    }

    @Test fun tailnetRange() {
        fun ip(a: Int, b: Int) = byteArrayOf(a.toByte(), b.toByte(), 1, 2)
        assertTrue(Tailnet.isTailnet(ip(100, 64)))
        assertTrue(Tailnet.isTailnet(ip(100, 127)))
        assertFalse(Tailnet.isTailnet(ip(100, 128)))
        assertFalse(Tailnet.isTailnet(ip(100, 63)))
        assertFalse(Tailnet.isTailnet(ip(192, 168)))
        assertFalse(Tailnet.isTailnet(ByteArray(16)))
    }

    @Test fun riskyLabels() {
        assertEquals("보내기", Safety.riskyWord("메시지 보내기"))
        assertEquals("결제", Safety.riskyWord("결 제 하기"))
        assertEquals("send", Safety.riskyWord("Send"))
        assertEquals("delete", Safety.riskyWord("Delete chat"))
        assertNull(Safety.riskyWord("kakaopay 혜택")) // "pay" inside a word is not a button verb
        assertNull(Safety.riskyWord("Border"))
        assertNull(Safety.riskyWord("설정"))
        assertNull(Safety.riskyWord("배터리 절전 모드  •  충전"))
        assertNull(Safety.riskyWord("고속 충전"))
        assertEquals("충전하기", Safety.riskyWord("충전 하기"))
        assertEquals("머니충전", Safety.riskyWord("카카오페이 머니 충전"))
        assertNull(Safety.riskyWord(null))
    }

    @Test fun passwordInputTypes() {
        assertTrue(Safety.sensitiveInputType(0x81))
        assertTrue(Safety.sensitiveInputType(0x91))
        assertTrue(Safety.sensitiveInputType(0xe1))
        assertTrue(Safety.sensitiveInputType(0x12))
        assertFalse(Safety.sensitiveInputType(0x01))
        assertFalse(Safety.sensitiveInputType(0x21)) // email
    }

    @Test fun blockList() {
        assertEquals(setOf("a.b", "c.d", "e.f"), Safety.parseBlockList(" a.b, c.d\ne.f ,,"))
        assertTrue(Safety.parseBlockList("").isEmpty())
        assertEquals("카카오톡", Safety.labelKey("카카오 톡"))
    }
}

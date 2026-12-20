package star.osh3772.musephone

import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

/** Pure helpers. No Android calls so they run in local unit tests. */
object Coords {
    /** 0–1000 normalized (top-left origin) -> pixel inside [0, size). */
    fun toPx(norm: Int, size: Int): Float = norm.coerceIn(0, 1000) / 1000f * (size - 1).coerceAtLeast(0)

    /** Pixel -> 0–1000 normalized. */
    fun toNorm(px: Int, size: Int): Int =
        if (size <= 0) 0 else ((px.toLong() * 1000 + size / 2) / size).toInt().coerceIn(0, 1000)
}

object Tokens {
    private val rng = SecureRandom()

    /** 32 url-safe characters (192 bits). */
    fun generate(): String {
        val b = ByteArray(24).also(rng::nextBytes)
        return Base64.getUrlEncoder().withoutPadding().encodeToString(b)
    }

    /** Constant-time comparison. Empty never matches. */
    fun matches(expected: String?, given: String?): Boolean {
        if (expected.isNullOrEmpty() || given.isNullOrEmpty()) return false
        return MessageDigest.isEqual(expected.toByteArray(Charsets.UTF_8), given.toByteArray(Charsets.UTF_8))
    }
}

object Tailnet {
    /** Tailscale hands out IPv4 from the CGNAT block 100.64.0.0/10. */
    fun isTailnet(addr: ByteArray): Boolean =
        addr.size == 4 && (addr[0].toInt() and 0xff) == 100 && (addr[1].toInt() and 0xc0) == 64
}

object Safety {
    /** Password, visible password, web password, numeric password (from Joyride's SkydiveEditor). */
    fun sensitiveInputType(type: Int): Boolean = when (type and (0x0000000f or 0x00000ff0)) {
        0x81, 0x91, 0xe1, 0x12 -> true
        else -> false
    }

    /** Windows Muse must never drive: this app, permission grants, package installs. */
    val alwaysBlocked = setOf(
        "com.android.permissioncontroller", "com.google.android.permissioncontroller",
        "com.android.packageinstaller", "com.google.android.packageinstaller",
    )

    val systemPanels = listOf("notification_stack_scroller", "qs_panel", "quick_settings_panel", "volume_panel_expand_view_contents")

    private val secretKorean = listOf("비밀번호", "인증번호", "인증코드", "보안코드", "카드번호", "주민등록번호", "주민번호")
    private val secretEnglish = Regex("(?<![a-z])(password|passcode|otp|cvc|cvv|pin|card ?number|verification ?code)(?![a-z])", RegexOption.IGNORE_CASE)

    /** The secret a field asks for, judged by its own name, or null. Catches fields typed as plain text. */
    fun secretField(name: String?): String? {
        if (name.isNullOrBlank()) return null
        val compact = name.replace(Regex("\\s+"), "")
        secretKorean.firstOrNull { compact.contains(it) }?.let { return it }
        return secretEnglish.find(name.replace('_', ' '))?.value?.lowercase()
    }

    private val koreanRisky = listOf(
        "보내기", "전송", "송금", "이체", "결제", "구매", "주문하기", "주문", "삭제", "지우기", "로그인",
        "탈퇴", "해지", "초기화", "게시", "업로드", "제출", "구독", "환불", "출금", "답장",
    )
    /** Topping up money, not charging a battery ("절전 모드 • 충전", "고속 충전"). */
    private val topUp = Regex("충전하기|충전금액|(금액|잔액|포인트|머니|캐시|코인|페이|선불)충전")
    private val englishRisky = Regex(
        "\\b(send|delete|remove|pay|purchase|buy|order|sign in|log in|login|transfer|post|publish|submit|unsubscribe|reset|checkout|reply)\\b",
        RegexOption.IGNORE_CASE,
    )

    /** Returns the risky word found in a button label, or null. */
    fun riskyWord(label: String?): String? {
        if (label.isNullOrBlank()) return null
        val compact = label.replace(Regex("\\s+"), "")
        koreanRisky.firstOrNull { compact.contains(it) }?.let { return it }
        topUp.find(compact)?.let { return it.value }
        return englishRisky.find(label)?.value?.lowercase()
    }

    /** User-configured block list: packages separated by commas, spaces or newlines. */
    fun parseBlockList(raw: String?): Set<String> =
        raw.orEmpty().split(',', '\n', ' ', '\t').map { it.trim() }.filter { it.isNotEmpty() }.toSet()

    /** Lowercase, whitespace-free form used to match app labels. */
    fun labelKey(s: String): String = s.lowercase().replace(Regex("\\s+"), "")
}

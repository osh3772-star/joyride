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

    private val koreanRisky = listOf(
        "보내기", "전송", "송금", "이체", "결제", "구매", "주문하기", "주문", "삭제", "지우기", "로그인",
        "탈퇴", "해지", "초기화", "게시", "업로드", "제출", "구독", "환불", "충전", "출금", "답장",
    )
    private val englishRisky = Regex(
        "\\b(send|delete|remove|pay|purchase|buy|order|sign in|log in|login|transfer|post|publish|submit|unsubscribe|reset|checkout|reply)\\b",
        RegexOption.IGNORE_CASE,
    )

    /** Returns the risky word found in a button label, or null. */
    fun riskyWord(label: String?): String? {
        if (label.isNullOrBlank()) return null
        val compact = label.replace(Regex("\\s+"), "")
        koreanRisky.firstOrNull { compact.contains(it) }?.let { return it }
        return englishRisky.find(label)?.value?.lowercase()
    }

    /** User-configured block list: packages separated by commas, spaces or newlines. */
    fun parseBlockList(raw: String?): Set<String> =
        raw.orEmpty().split(',', '\n', ' ', '\t').map { it.trim() }.filter { it.isNotEmpty() }.toSet()

    /** Lowercase, whitespace-free form used to match app labels. */
    fun labelKey(s: String): String = s.lowercase().replace(Regex("\\s+"), "")
}

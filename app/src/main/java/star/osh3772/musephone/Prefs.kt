package star.osh3772.musephone

import android.content.Context
import android.content.SharedPreferences

/** Token and settings. The token lives only here and in Muse's VM config file. */
object Prefs {
    const val PORT = 8790
    private fun p(ctx: Context): SharedPreferences = ctx.getSharedPreferences("musephone", Context.MODE_PRIVATE)

    fun token(ctx: Context): String {
        val prefs = p(ctx)
        prefs.getString("token", null)?.let { return it }
        val fresh = Tokens.generate()
        prefs.edit().putString("token", fresh).apply()
        return fresh
    }

    fun rotateToken(ctx: Context): String {
        val fresh = Tokens.generate()
        p(ctx).edit().putString("token", fresh).apply()
        return fresh
    }

    fun minutes(ctx: Context): Int = p(ctx).getInt("minutes", 30).coerceIn(1, 240)
    fun setMinutes(ctx: Context, m: Int) = p(ctx).edit().putInt("minutes", m.coerceIn(1, 240)).apply()

    fun blockListRaw(ctx: Context): String = p(ctx).getString("blocked", "").orEmpty()
    fun setBlockList(ctx: Context, raw: String) = p(ctx).edit().putString("blocked", raw).apply()
    fun blockList(ctx: Context): Set<String> = Safety.parseBlockList(blockListRaw(ctx))

    /** TypeSafe Jev key, encrypted by the Keystore. Typed by the user here; no command can read or set it. */
    @Volatile private var jev: String? = null
    fun jevKey(ctx: Context): String? =
        jev ?: p(ctx).getString("jev", null)?.let(Secrets::open)?.also { jev = it }
    fun setJevKey(ctx: Context, key: String?) {
        jev = key
        p(ctx).edit().apply { if (key == null) remove("jev") else putString("jev", Secrets.seal(key)) }.apply()
    }

    /** Send the visible labels along with the button's own, so "확인" can be judged in context. */
    fun judgeContext(ctx: Context): Boolean = p(ctx).getBoolean("judge_context", true)
    fun setJudgeContext(ctx: Context, on: Boolean) = p(ctx).edit().putBoolean("judge_context", on).apply()

    /** The user has read where screen and voice go in the fast lane. */
    fun fastConsent(ctx: Context): Boolean = p(ctx).getBoolean("fast_consent", false)
    fun setFastConsent(ctx: Context) = p(ctx).edit().putBoolean("fast_consent", true).apply()

    /** Test-only loopback bind (adb forward). Off by default, reset when a session ends. */
    fun loopback(ctx: Context): Boolean = p(ctx).getBoolean("loopback", false)
    fun setLoopback(ctx: Context, on: Boolean) = p(ctx).edit().putBoolean("loopback", on).apply()
}

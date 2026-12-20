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

    /** Test-only loopback bind (adb forward). Off by default, reset when a session ends. */
    fun loopback(ctx: Context): Boolean = p(ctx).getBoolean("loopback", false)
    fun setLoopback(ctx: Context, on: Boolean) = p(ctx).edit().putBoolean("loopback", on).apply()
}

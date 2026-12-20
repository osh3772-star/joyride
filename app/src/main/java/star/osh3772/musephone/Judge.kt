package star.osh3772.musephone

import android.content.Context
import android.os.SystemClock
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/** Jev's probabilities for one step. [requested] is null when the user's words are unknown. */
data class Scores(val irreversible: Double, val requested: Double?)

/** Pure part of the gate; no Android calls so it runs in local unit tests. */
object JudgePolicy {
    private val email = Regex("[\\w.+-]+@[\\w-]+\\.[\\w.-]+")
    private val number = Regex("\\d(?:[ .\\-]?\\d){3,}")

    /** Phone numbers, codes, accounts and mail addresses never leave the phone for a judgment. */
    fun redact(s: String): String = s.replace(email, "[메일]").replace(number, "[번호]")

    /**
     * Why this step needs the user's yes, or null to go ahead. Jev can only add a confirmation;
     * it never removes one the word rule asks for. Without Jev ([s] null) the word rule decides.
     */
    fun reason(ruleWord: String?, s: Scores?, irreversibleAt: Double, requestedAt: Double): String? = when {
        ruleWord != null -> "rule"
        s == null -> null
        s.irreversible >= irreversibleAt -> "irreversible"
        s.requested != null && s.requested < requestedAt -> "off_task"
        else -> null
    }

    fun answer(p: Double, yesAt: Double): String = when {
        p >= yesAt -> "yes"
        p <= 1 - yesAt -> "no"
        else -> "unsure"
    }
}

/**
 * TypeSafe Jev as the second opinion before every tap: fast typed yes/no probabilities, no prose.
 * Questions, model and thresholds live in assets/judge.json, which muse/test/judge-eval.mjs
 * measures against the real API. Runs on the command thread, so both lanes pass through it.
 */
class Judge(private val ctx: Context) {
    private val cfg: JSONObject by lazy {
        JSONObject(ctx.assets.open("judge.json").bufferedReader().use { it.readText() })
    }
    /** off | ready | error:<why>. Shown in status so a silent fallback is visible. */
    @Volatile var state: String = "off"
        private set
    @Volatile private var retryAt = 0L

    fun enabled(): Boolean = Prefs.jevKey(ctx) != null
    fun threshold(name: String): Double = cfg.getJSONObject("thresholds").getDouble(name)

    /** Opens the TLS connection early so the first tap does not pay for it, and checks the key. */
    fun warmUp() {
        if (!enabled()) { state = "off"; return }
        retryAt = 0L
        Thread {
            state = try {
                http("GET", cfg.getString("url").replace("/systemone", "/models"), null, 5000)
                "ready"
            } catch (e: Exception) { "error:" + why(e) }
        }.start()
    }

    /** Null means Jev could not answer; the caller then falls back to the word rule alone. */
    fun risk(facts: JSONObject): Scores? {
        if (!enabled()) { state = "off"; return null }
        if (SystemClock.uptimeMillis() < retryAt) return null
        val questions = JSONObject(cfg.getJSONObject("questions").toString())
        val hasRequest = facts.optString("user_request").isNotBlank()
        if (!hasRequest) questions.remove("requested")
        return try {
            val answers = ask(facts, questions, 1500)
            val s = Scores(
                answers.getJSONObject("irreversible").getDouble("noul"),
                if (hasRequest) answers.getJSONObject("requested").getDouble("noul") else null,
            )
            state = "ready"
            s
        } catch (e: Exception) {
            // Do not make every tap wait for a service that is down.
            retryAt = SystemClock.uptimeMillis() + 20_000
            state = "error:" + why(e)
            null
        }
    }

    /** Probability that [condition] is true of the visible text. */
    fun check(app: String, screen: String, condition: String): Double {
        if (!enabled()) throw CmdError("judge_off", "Jev 키가 없습니다. 폰 앱 설정에서 넣어 주세요")
        val q = JSONObject(cfg.getJSONObject("check").toString())
        q.put("instructions", q.getString("instructions") + condition)
        return try {
            ask(JSONObject().put("app", app).put("screen", screen), JSONObject().put("check", q), 4000)
                .getJSONObject("check").getDouble("noul").also { state = "ready" }
        } catch (e: Exception) {
            state = "error:" + why(e)
            throw CmdError("judge_failed", "Jev가 답하지 못했습니다(${why(e)}). 화면을 직접 확인하세요")
        }
    }

    private fun ask(facts: JSONObject, questions: JSONObject, readMs: Int): JSONObject =
        http("POST", cfg.getString("url"), JSONObject().put("model", cfg.getString("model"))
            .put("state", facts).put("questions", questions), readMs).getJSONObject("answers")

    /** Failure type only; never the request, the key or the response body. */
    private fun why(e: Exception): String = if (e is HttpError) "http_${e.code}" else e.javaClass.simpleName

    private class HttpError(val code: Int) : IOException("HTTP $code")

    private fun http(method: String, url: String, body: JSONObject?, readMs: Int): JSONObject {
        val key = Prefs.jevKey(ctx) ?: throw IOException("no key")
        val c = URL(url).openConnection() as HttpURLConnection
        c.requestMethod = method
        c.connectTimeout = 1500
        c.readTimeout = readMs
        c.setRequestProperty("Authorization", "Bearer $key")
        if (body != null) {
            c.doOutput = true
            c.setRequestProperty("Content-Type", "application/json")
            c.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
        }
        val code = c.responseCode
        // Read to the end either way so the connection goes back to the keep-alive pool.
        val text = (if (code in 200..299) c.inputStream else c.errorStream)
            ?.bufferedReader()?.use { it.readText() }.orEmpty()
        if (code !in 200..299) throw HttpError(code)
        return JSONObject(text)
    }
}

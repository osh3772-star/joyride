package star.osh3772.musephone

import org.json.JSONArray
import org.json.JSONObject

/** One element of a look at the screen. Bounds are 0–1000 normalized. */
data class Element(
    val label: String, val id: String, val kind: String,
    val left: Int, val top: Int, val right: Int, val bottom: Int,
    val clickable: Boolean, val editable: Boolean,
) {
    val x get() = (left + right) / 2
    val y get() = (top + bottom) / 2

    /** Keypad keys leave the layout alone, so a whole calculation can run from one look. */
    val isKey get() = clickable && label.length in 1..2 && label.all { it.isDigit() || it in "+-−×÷=.,*#%" }

    fun sameControl(o: Element) = label == o.label && id == o.id && kind == o.kind
}

/** A numbered look at the screen: what the model reads as text and points at by number. */
class Screen(val app: String, val elements: List<Element>) {
    /** Equal signatures mean nothing the model could act on has changed. */
    val signature: Int = 31 * app.hashCode() + elements.hashCode()

    fun element(n: Int): Element? = elements.getOrNull(n - 1)

    fun text(): String = buildString {
        append("app: ").append(app)
        elements.forEachIndexed { i, e ->
            append('\n').append(i + 1).append(' ').append(e.kind)
            if (e.label.isNotEmpty()) {
                append(" \"").append(e.label.replace('\n', ' ').replace('"', '\'')).append('"')
            } else {
                // A nameless control is only recognizable by its place in the picture.
                append(" @").append(e.x).append(',').append(e.y)
                if (e.id.isNotEmpty()) append(" id:").append(e.id)
            }
        }
        if (elements.isEmpty()) append("\n(no elements; use the video and tap_at)")
    }

    companion object {
        const val MAX = 120

        /** From the ui_tree result. Password contents are already absent there. */
        fun parse(data: JSONObject): Screen {
            val raw = data.optJSONArray("elements") ?: JSONArray()
            val out = ArrayList<Element>()
            for (i in 0 until raw.length()) {
                if (out.size >= MAX) break
                val e = raw.getJSONObject(i)
                val b = e.getJSONArray("bounds")
                val editable = e.optBoolean("editable")
                val clickable = e.optBoolean("clickable")
                val label = listOf(e.optString("text"), e.optString("desc"), if (editable) e.optString("hint") else "")
                    .firstOrNull { it.isNotBlank() }.orEmpty().trim().take(80)
                if (label.isEmpty() && !clickable && !editable) continue
                val kind = when {
                    e.optBoolean("password") -> "password"
                    editable -> "field"
                    e.has("checked") -> if (e.optBoolean("checked")) "switch(on)" else "switch(off)"
                    clickable -> "button"
                    else -> "text"
                }
                out += Element(label, e.optString("id"), kind, b.getInt(0), b.getInt(1), b.getInt(2), b.getInt(3), clickable, editable)
            }
            return Screen(data.optString("package"), out)
        }
    }
}

/** One line the fast-lane model writes. Plain lines run in order without a round trip each. */
sealed interface Act {
    data class Tap(val n: Int) : Act
    data class LongPress(val n: Int) : Act
    data class TapAt(val x: Int, val y: Int, val what: String) : Act
    data class Type(val text: String, val replace: Boolean) : Act
    data object Enter : Act
    data class Scroll(val dir: String) : Act
    data class Key(val name: String) : Act
    data class Open(val app: String) : Act
    data class Wait(val ms: Long) : Act

    companion object {
        private val number = Regex("(tap|long) #?(\\d{1,3})")
        private val point = Regex("tap_at (\\d{1,4})[ ,]+(\\d{1,4}) \"(.+)\"")
        private val quoted = Regex("(type|replace|open) \"(.+)\"", RegexOption.DOT_MATCHES_ALL)
        private val keys = setOf("back", "home", "recents", "notifications", "delete")
        private val directions = setOf("up", "down", "left", "right")

        /** Null for anything that is not exactly one known line. */
        fun parse(raw: String): Act? {
            val s = raw.trim()
            number.matchEntire(s)?.let {
                val n = it.groupValues[2].toInt()
                return if (it.groupValues[1] == "tap") Tap(n) else LongPress(n)
            }
            point.matchEntire(s)?.let {
                val x = it.groupValues[1].toInt()
                val y = it.groupValues[2].toInt()
                return if (x <= 1000 && y <= 1000) TapAt(x, y, it.groupValues[3]) else null
            }
            quoted.matchEntire(s)?.let {
                val text = it.groupValues[2].replace("\\\"", "\"").replace("\\n", "\n")
                return when (it.groupValues[1]) {
                    "type" -> Type(text, false)
                    "replace" -> Type(text, true)
                    else -> Open(text)
                }
            }
            if (s == "enter") return Enter
            if (s in keys) return Key(s)
            if (s.startsWith("scroll ")) {
                val dir = s.removePrefix("scroll ")
                return if (dir in directions) Scroll(dir) else null
            }
            if (s.startsWith("wait ")) {
                val ms = s.removePrefix("wait ").toLongOrNull()
                return if (ms != null && ms in 1L..5000L) Wait(ms) else null
            }
            return null
        }
    }
}

/**
 * How much of the look a batch was written from still holds (after Stardive's ScreenTrust). A wrong
 * tap on a changed screen is worse than one more look, so anything doubtful ends the batch.
 */
enum class Trust {
    AS_SEEN, FOCUS_ONLY, UNKNOWN;

    fun permits(a: Act): Boolean = when {
        this == AS_SEEN -> true
        a is Act.Open || a == Act.Key("home") -> true // need nothing from the current layout
        this == FOCUS_ONLY -> a is Act.Type || a == Act.Enter
        else -> false
    }

    fun after(a: Act, target: Element?): Trust = when (a) {
        is Act.Wait -> this
        is Act.Type -> FOCUS_ONLY
        is Act.Tap -> when {
            target == null -> UNKNOWN
            target.isKey -> this
            target.editable -> FOCUS_ONLY
            else -> UNKNOWN
        }
        else -> UNKNOWN
    }
}

/** Utterances handled on the phone at once, without any model. Only when they are all that was said. */
object LocalVoice {
    private val stop = Regex("(멈춰(줘|봐)?|그만(해(줘)?)?|정지|중지(해(줘)?)?|취소(해(줘)?)?|스톱|스탑|stop|잠깐(만)?)+")

    fun isStop(heard: String): Boolean =
        stop.matches(heard.lowercase().filter { it.isLetterOrDigit() }.removePrefix("야").removeSuffix("요"))
}

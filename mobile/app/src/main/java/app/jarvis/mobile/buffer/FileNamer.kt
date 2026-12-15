package app.jarvis.mobile.buffer

import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import kotlin.math.roundToLong

/**
 * Clip file names from a template such as `{game}_{date}_{time}`, with the same tokens and rules as the
 * desktop app: `{game}` app name, `{date}` 2026-12-15, `{time}` 21-04-05, `{datetime}`
 * 2026-12-15_21-04-05, `{length}` 30s, `{trigger}` notification/voice/..., `{profile}`, `{counter}`.
 * `{{` and `}}` are literal braces. Names stay safe on Windows too, since clips often end up there.
 */
object FileNamer {

    const val DEFAULT_TEMPLATE = "{game}_{date}_{time}"
    const val MAX_STEM_LENGTH = 150
    val TOKENS: Set<String> = setOf("game", "date", "time", "datetime", "length", "trigger", "profile", "counter")

    data class Context(
        val game: String,
        val time: LocalDateTime,
        val lengthSeconds: Double,
        val trigger: String,
        val profile: String = "Default",
        val counter: Int = 1,
    ) {
        fun values(): Map<String, String> = mapOf(
            "game" to game,
            "date" to time.format(DATE),
            "time" to time.format(TIME),
            "datetime" to time.format(DATE_TIME),
            "length" to "${lengthSeconds.roundToLong()}s",
            "trigger" to trigger,
            "profile" to profile,
            "counter" to counter.toString(),
        )
    }

    /** Returns null if [template] is valid, otherwise a message naming the problem. */
    fun validate(template: String): String? = try {
        parse(template)
        null
    } catch (e: IllegalArgumentException) {
        e.message
    }

    /** Renders [template] into a safe file name stem (no extension). */
    fun render(template: String, context: Context): String {
        val values = context.values().mapValues { sanitize(it.value) }
        val text = parse(template).joinToString("") { part ->
            when (part) {
                is Part.Literal -> part.text
                is Part.Token -> values.getValue(part.name)
            }
        }
        return sanitize(text).ifEmpty { "clip" }
    }

    /** Makes [text] safe as a single file name component on Android and Windows. */
    fun sanitize(text: String): String {
        var cleaned = ILLEGAL.replace(text, "_")
        cleaned = WHITESPACE.replace(cleaned, " ").trim().trimEnd('.', ' ')
        if (cleaned.substringBefore('.').uppercase() in RESERVED) cleaned = "_$cleaned"
        return cleaned.take(MAX_STEM_LENGTH).trimEnd('.', ' ')
    }

    private sealed interface Part {
        data class Literal(val text: String) : Part
        data class Token(val name: String) : Part
    }

    private fun parse(template: String): List<Part> {
        require(template.isNotBlank()) { "The file name template is empty." }
        val parts = mutableListOf<Part>()
        val literal = StringBuilder()
        var i = 0
        while (i < template.length) {
            val c = template[i]
            when {
                c == '{' && template.getOrNull(i + 1) == '{' -> {
                    literal.append('{'); i += 2
                }
                c == '}' && template.getOrNull(i + 1) == '}' -> {
                    literal.append('}'); i += 2
                }
                c == '}' -> throw IllegalArgumentException("Single '}' in the file name template; write '}}' for a brace.")
                c == '{' -> {
                    val close = template.indexOf('}', i + 1)
                    require(close >= 0) { "Unclosed '{' in the file name template." }
                    val field = template.substring(i + 1, close)
                    require(':' !in field && '!' !in field) { "Formatting options are not supported in token {$field}." }
                    require(field in TOKENS) {
                        "Unknown token {$field} in the file name template. Allowed: " +
                            TOKENS.sorted().joinToString(", ") { "{$it}" }
                    }
                    if (literal.isNotEmpty()) {
                        parts += Part.Literal(literal.toString()); literal.clear()
                    }
                    parts += Part.Token(field)
                    i = close + 1
                }
                else -> {
                    literal.append(c); i++
                }
            }
        }
        if (literal.isNotEmpty()) parts += Part.Literal(literal.toString())
        return parts
    }

    private val DATE = DateTimeFormatter.ofPattern("yyyy-MM-dd")
    private val TIME = DateTimeFormatter.ofPattern("HH-mm-ss")
    private val DATE_TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd_HH-mm-ss")
    private val ILLEGAL = Regex("[<>:\"/\\\\|?*\\x00-\\x1f]")
    private val WHITESPACE = Regex("\\s+")
    private val RESERVED: Set<String> =
        setOf("CON", "PRN", "AUX", "NUL") + (1..9).map { "COM$it" } + (1..9).map { "LPT$it" }
}

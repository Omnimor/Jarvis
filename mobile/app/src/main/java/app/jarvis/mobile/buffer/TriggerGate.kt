package app.jarvis.mobile.buffer

/**
 * Rejects clip triggers that arrive within the cooldown of the last accepted one. This de-duplicates,
 * for example, a notification tap and a spoken phrase for the same moment.
 */
class TriggerGate(cooldownMs: Long, private val clockMs: () -> Long = { System.nanoTime() / 1_000_000 }) {

    data class Decision(val accepted: Boolean, val remainingMs: Long = 0)

    init {
        require(cooldownMs >= 0) { "cooldown must be >= 0" }
    }

    @Volatile
    var cooldownMs: Long = cooldownMs
        set(value) {
            require(value >= 0) { "cooldown must be >= 0" }
            field = value
        }

    private var lastAcceptedMs: Long? = null

    @Synchronized
    fun tryAccept(): Decision {
        val now = clockMs()
        val last = lastAcceptedMs
        if (last != null) {
            val elapsed = now - last
            if (elapsed < cooldownMs) return Decision(false, cooldownMs - elapsed)
        }
        lastAcceptedMs = now
        return Decision(true)
    }

    @Synchronized
    fun reset() {
        lastAcceptedMs = null
    }
}

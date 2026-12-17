package top.jast.miracastreceiver.mtp

/** One permission request per attachment, with bounded retries for a locked or busy device.
 * Connection names are ephemeral and never persisted. All times use elapsed realtime. */
internal class UsbAutoScan {
    enum class Action { WAIT, ASK, OPEN }

    private class State(val seen: Long) {
        var asked = false
        var failures = 0
        var retryAt = 0L
    }

    private val states = mutableMapOf<String, State>()

    fun retain(attached: Set<String>) {
        states.keys.retainAll(attached)
    }

    fun decide(
        key: String, granted: Boolean, now: Long, automatic: Boolean, manual: Boolean
    ): Action {
        if (!automatic && !manual) return Action.WAIT
        val state = states.getOrPut(key) { State(now) }
        if (!manual && state.retryAt > now) return Action.WAIT
        if (granted) return Action.OPEN
        // Let the Android USB chooser deliver an existing default grant first.
        if (!manual && (state.asked || now - state.seen < 4000L)) return Action.WAIT
        state.asked = true
        return Action.ASK
    }

    fun failed(key: String, now: Long) {
        val state = states[key] ?: return
        state.failures++
        state.retryAt = now + when (state.failures) {
            1 -> 3_000L
            2 -> 10_000L
            else -> 30_000L
        }
    }

    fun clear() = states.clear()
}

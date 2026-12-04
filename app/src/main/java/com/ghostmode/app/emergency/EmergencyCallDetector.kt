package com.ghostmode.app.emergency

/** Call state as reported by the `PHONE_STATE` broadcast. */
enum class PhoneCallState { IDLE, RINGING, OFFHOOK }

enum class EmergencyEvent {
    /** An emergency call is being placed. */
    DIALLED,

    /** A call has ended. */
    CALL_ENDED
}

/**
 * Works out from the phone's broadcasts when an emergency call starts and when a call ends.
 *
 * Android sends no `NEW_OUTGOING_CALL` broadcast for emergency numbers, so an emergency call shows
 * up as a call that goes off hook from idle without ringing and without a preceding outgoing
 * broadcast for an ordinary number. A number that does arrive in the broadcast is checked directly.
 */
class EmergencyCallDetector(
    private val ordinaryCallWindowMs: Long = ORDINARY_CALL_WINDOW_MS
) {
    private var lastState: PhoneCallState? = null
    private var lastOrdinaryDialAtMs: Long = NEVER

    fun onOutgoingBroadcast(number: String?, nowMs: Long, isEmergencyNumber: (String) -> Boolean): EmergencyEvent? {
        val dialled = number?.trim().orEmpty()
        if (dialled.isEmpty()) return null
        if (isEmergencyNumber(dialled)) return EmergencyEvent.DIALLED
        lastOrdinaryDialAtMs = nowMs
        return null
    }

    fun onPhoneState(state: PhoneCallState, nowMs: Long): EmergencyEvent? {
        val previous = lastState
        if (state == previous) return null
        lastState = state
        return when (state) {
            PhoneCallState.OFFHOOK ->
                // Unknown previous state counts as idle: a missed emergency is worse than a false alarm.
                if (previous == PhoneCallState.RINGING || previous == PhoneCallState.OFFHOOK) null
                else if (lastOrdinaryDialAtMs != NEVER && nowMs - lastOrdinaryDialAtMs <= ordinaryCallWindowMs) null
                else EmergencyEvent.DIALLED
            PhoneCallState.IDLE ->
                if (previous == PhoneCallState.OFFHOOK || previous == PhoneCallState.RINGING) EmergencyEvent.CALL_ENDED else null
            PhoneCallState.RINGING -> null
        }
    }

    companion object {
        const val ORDINARY_CALL_WINDOW_MS = 10_000L
        private const val NEVER = Long.MIN_VALUE

        /** Used when the system can't say: the numbers that reach the emergency services in most countries. */
        val FALLBACK_NUMBERS = setOf("112", "999", "911", "000")
    }
}

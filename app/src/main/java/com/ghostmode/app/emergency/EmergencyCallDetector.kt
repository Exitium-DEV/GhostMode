package com.ghostmode.app.emergency

/** Call state as reported by the `PHONE_STATE` broadcast. */
enum class PhoneCallState { IDLE, RINGING, OFFHOOK }

/**
 * Tells when an emergency call is placed and when a call ends.
 *
 * An emergency call is recognised only by its number: Telecom broadcasts `NEW_OUTGOING_CALL` for
 * emergency numbers too ("for informative purposes", after the call has been placed), and the
 * number is checked with the same test Telecom itself uses (`TelephonyManager.isEmergencyNumber`).
 * Nothing is guessed from call states, so an ordinary call, an answered call or a call made through
 * another app can never switch the mode off.
 */
class EmergencyCallDetector {
    private var lastState: PhoneCallState? = null

    /** `true` when [number] is an emergency number according to [isEmergencyNumber]. */
    fun isEmergencyDial(number: String?, isEmergencyNumber: (String) -> Boolean): Boolean {
        val dialled = number?.let(::stripSeparators).orEmpty()
        return dialled.isNotEmpty() && isEmergencyNumber(dialled)
    }

    /** `true` when this state change is the end of a call (ringing or in call, back to idle). */
    fun callEnded(state: PhoneCallState): Boolean {
        val previous = lastState
        if (state == previous) return false
        lastState = state
        return state == PhoneCallState.IDLE &&
            (previous == PhoneCallState.OFFHOOK || previous == PhoneCallState.RINGING)
    }

    companion object {
        /** Used only when the system can't answer: numbers that are emergency numbers in many countries. */
        val FALLBACK_NUMBERS = setOf("112", "999", "911")

        /** Spaces, dashes, dots and brackets, as `PhoneNumberUtils.stripSeparators` removes them. */
        fun stripSeparators(number: String): String = number.filterNot { it in " -.()" }.trim()
    }
}

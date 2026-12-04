package com.ghostmode.app.emergency

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EmergencyCallDetectorTest {

    private val isEmergency: (String) -> Boolean = { it == "112" || it == "999" }
    private val detector = EmergencyCallDetector()

    @Test
    fun emergencyNumberIsDetected() {
        assertTrue(detector.isEmergencyDial("999", isEmergency))
        assertTrue(detector.isEmergencyDial("112", isEmergency))
    }

    @Test
    fun formattingAroundTheNumberDoesNotHideIt() {
        assertTrue(detector.isEmergencyDial(" 9 9-9 ", isEmergency))
    }

    @Test
    fun ordinaryAndLookAlikeNumbersAreNeverEmergencies() {
        listOf("+441234567890", "9990", "0999", "+44999", "1129", "", "  ", null).forEach {
            assertFalse("$it", detector.isEmergencyDial(it, isEmergency))
        }
    }

    @Test
    fun callStatesAloneNeverSignalAnEmergency() {
        // No outgoing number means no emergency, whatever the phone state does.
        assertFalse(detector.callEnded(PhoneCallState.OFFHOOK))
        assertFalse(detector.isEmergencyDial(null, isEmergency))
    }

    @Test
    fun endOfCallIsReportedOnceAfterRingingOrInCall() {
        assertFalse(detector.callEnded(PhoneCallState.IDLE))
        assertFalse(detector.callEnded(PhoneCallState.OFFHOOK))
        assertFalse(detector.callEnded(PhoneCallState.OFFHOOK))
        assertTrue(detector.callEnded(PhoneCallState.IDLE))
        assertFalse(detector.callEnded(PhoneCallState.IDLE))
        assertFalse(detector.callEnded(PhoneCallState.RINGING))
        assertTrue(detector.callEnded(PhoneCallState.IDLE))
    }
}

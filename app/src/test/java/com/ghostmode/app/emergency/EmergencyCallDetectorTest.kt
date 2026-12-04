package com.ghostmode.app.emergency

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class EmergencyCallDetectorTest {

    private val isEmergency: (String) -> Boolean = { it == "112" || it == "999" }

    @Test
    fun emergencyNumberInTheBroadcastIsDetected() {
        val detector = EmergencyCallDetector()
        assertEquals(EmergencyEvent.DIALLED, detector.onOutgoingBroadcast("112", 0, isEmergency))
    }

    @Test
    fun ordinaryCallIsNotTakenForEmergency() {
        val detector = EmergencyCallDetector()
        assertNull(detector.onOutgoingBroadcast("+441234567890", 1_000, isEmergency))
        assertNull(detector.onPhoneState(PhoneCallState.OFFHOOK, 1_500))
    }

    @Test
    fun callWithoutOutgoingBroadcastIsTakenForEmergency() {
        val detector = EmergencyCallDetector()
        assertNull(detector.onPhoneState(PhoneCallState.IDLE, 0))
        assertEquals(EmergencyEvent.DIALLED, detector.onPhoneState(PhoneCallState.OFFHOOK, 5_000))
    }

    @Test
    fun answeredIncomingCallIsNotAnEmergency() {
        val detector = EmergencyCallDetector()
        detector.onPhoneState(PhoneCallState.RINGING, 0)
        assertNull(detector.onPhoneState(PhoneCallState.OFFHOOK, 3_000))
        assertEquals(EmergencyEvent.CALL_ENDED, detector.onPhoneState(PhoneCallState.IDLE, 60_000))
    }

    @Test
    fun staleOrdinaryBroadcastDoesNotHideALaterEmergencyCall() {
        val detector = EmergencyCallDetector()
        detector.onOutgoingBroadcast("0123", 0, isEmergency)
        assertEquals(EmergencyEvent.DIALLED, detector.onPhoneState(PhoneCallState.OFFHOOK, 60_000))
    }

    @Test
    fun callEndsReportedOnceAndRepeatedStatesAreIgnored() {
        val detector = EmergencyCallDetector()
        detector.onPhoneState(PhoneCallState.OFFHOOK, 0)
        assertNull(detector.onPhoneState(PhoneCallState.OFFHOOK, 1))
        assertEquals(EmergencyEvent.CALL_ENDED, detector.onPhoneState(PhoneCallState.IDLE, 2))
        assertNull(detector.onPhoneState(PhoneCallState.IDLE, 3))
    }

    @Test
    fun blankNumberIsIgnored() {
        assertNull(EmergencyCallDetector().onOutgoingBroadcast(" ", 0, isEmergency))
        assertNull(EmergencyCallDetector().onOutgoingBroadcast(null, 0, isEmergency))
    }
}

package com.ghostmode.app.emergency

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.telephony.PhoneNumberUtils
import android.telephony.TelephonyManager
import android.util.Log
import com.ghostmode.app.appGraph

/**
 * Switches Ghost Mode off the moment an emergency number is dialled and brings it back a while
 * after the call, so the emergency services can call back. Also receives the alarm that ends the
 * pause. Telecom places an emergency call first and only then sends `NEW_OUTGOING_CALL`, so this is
 * the earliest moment an ordinary app is told; the receiver has top priority to run first.
 */
class EmergencyCallReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val graph = context.appGraph
        val appContext = context.applicationContext
        val action = intent.action
        val detector = graph.emergencyDetector
        val task: (suspend com.ghostmode.app.system.GhostActions.() -> Unit)? = when (action) {
            ACTION_RESUME -> { { resumeAfterEmergency() } }
            Intent.ACTION_NEW_OUTGOING_CALL ->
                if (graph.state.emergencyEnabled.value &&
                    detector.isEmergencyDial(intent.getStringExtra(Intent.EXTRA_PHONE_NUMBER)) { isEmergencyNumber(appContext, it) }
                ) { { pauseForEmergency() } } else null
            TelephonyManager.ACTION_PHONE_STATE_CHANGED -> {
                val state = when (intent.getStringExtra(TelephonyManager.EXTRA_STATE)) {
                    TelephonyManager.EXTRA_STATE_RINGING -> PhoneCallState.RINGING
                    TelephonyManager.EXTRA_STATE_OFFHOOK -> PhoneCallState.OFFHOOK
                    else -> PhoneCallState.IDLE
                }
                if (detector.callEnded(state) && graph.state.emergencyPaused) { { emergencyCallEnded() } } else null
            }
            else -> null
        }
        if (task == null) return

        val pendingResult = goAsync()
        graph.actions.launch {
            try {
                task()
            } catch (error: Exception) {
                Log.e(TAG, "Handling $action failed", error)
            } finally {
                pendingResult.finish()
            }
        }
    }

    companion object {
        private const val TAG = "GhostEmergency"
        const val ACTION_RESUME = "com.ghostmode.app.emergency.RESUME"

        fun isEmergencyNumber(context: Context, number: String): Boolean {
            val telephony = context.getSystemService(TelephonyManager::class.java)
            // The very test Telecom applies to the number it is about to dial (needs no permission).
            val system = try {
                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
                    telephony?.isEmergencyNumber(number)
                } else {
                    @Suppress("DEPRECATION")
                    PhoneNumberUtils.isEmergencyNumber(number)
                }
            } catch (_: RuntimeException) {
                null
            }
            return system ?: (number in EmergencyCallDetector.FALLBACK_NUMBERS)
        }
    }
}

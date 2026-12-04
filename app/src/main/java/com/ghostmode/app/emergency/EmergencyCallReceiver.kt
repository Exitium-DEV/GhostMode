package com.ghostmode.app.emergency

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.telephony.PhoneNumberUtils
import android.telephony.TelephonyManager
import android.util.Log
import com.ghostmode.app.appGraph

/**
 * Switches Ghost Mode off while an emergency call is made and brings it back a while after the
 * call, so the emergency services can call back. Also receives the alarm that ends the pause.
 */
class EmergencyCallReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val graph = context.appGraph
        val appContext = context.applicationContext
        val now = System.currentTimeMillis()
        val action = intent.action
        val event: EmergencyEvent? = when (action) {
            ACTION_RESUME -> null
            Intent.ACTION_NEW_OUTGOING_CALL ->
                graph.emergencyDetector.onOutgoingBroadcast(
                    number = intent.getStringExtra(Intent.EXTRA_PHONE_NUMBER),
                    nowMs = now,
                    isEmergencyNumber = { number -> isEmergencyNumber(appContext, number) }
                )
            TelephonyManager.ACTION_PHONE_STATE_CHANGED ->
                graph.emergencyDetector.onPhoneState(
                    state = when (intent.getStringExtra(TelephonyManager.EXTRA_STATE)) {
                        TelephonyManager.EXTRA_STATE_RINGING -> PhoneCallState.RINGING
                        TelephonyManager.EXTRA_STATE_OFFHOOK -> PhoneCallState.OFFHOOK
                        else -> PhoneCallState.IDLE
                    },
                    nowMs = now
                )
            else -> return
        }
        if (action != ACTION_RESUME && event == null) return
        if (action != ACTION_RESUME && !graph.state.emergencyEnabled.value) return

        val pendingResult = goAsync()
        graph.actions.launch {
            try {
                when {
                    action == ACTION_RESUME -> resumeAfterEmergency()
                    event == EmergencyEvent.DIALLED -> pauseForEmergency()
                    event == EmergencyEvent.CALL_ENDED -> emergencyCallEnded()
                }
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
            return system ?: (PhoneNumberUtils.normalizeNumber(number) in EmergencyCallDetector.FALLBACK_NUMBERS)
        }
    }
}

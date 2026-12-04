package com.ghostmode.app.emergency

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Process
import android.os.SystemClock
import android.telephony.PhoneNumberUtils
import android.telephony.TelephonyManager
import android.util.Log
import com.ghostmode.app.appGraph
import com.ghostmode.app.data.CommandLogEntry
import com.ghostmode.app.domain.GhostModeController
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Switches Ghost Mode off the moment an emergency number is dialled and brings it back a while
 * after the call, so the emergency services can call back. Also receives the alarm that ends the
 * pause. Telecom places an emergency call first and only then sends `NEW_OUTGOING_CALL`, so this is
 * the earliest moment an ordinary app is told; the receiver has top priority to run first.
 */
class EmergencyCallReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val receivedAtMs = System.currentTimeMillis()
        val receivedAtElapsed = SystemClock.elapsedRealtime()
        val graph = context.appGraph
        val appContext = context.applicationContext
        val action = intent.action
        val detector = graph.emergencyDetector
        val task: (suspend com.ghostmode.app.system.GhostActions.() -> Unit)? = when (action) {
            ACTION_RESUME -> { { resumeAfterEmergency() } }
            Intent.ACTION_NEW_OUTGOING_CALL ->
                if (graph.state.emergencyEnabled.value &&
                    detector.isEmergencyDial(intent.getStringExtra(Intent.EXTRA_PHONE_NUMBER)) { isEmergencyNumber(appContext, it) }
                ) {
                    val appStart = appStartNote(receivedAtElapsed)
                    val pause: suspend com.ghostmode.app.system.GhostActions.() -> Unit = { pauseForEmergency(receivedAtMs, appStart) }
                    pause
                } else null
            TelephonyManager.ACTION_PHONE_STATE_CHANGED -> {
                val state = when (intent.getStringExtra(TelephonyManager.EXTRA_STATE)) {
                    TelephonyManager.EXTRA_STATE_RINGING -> PhoneCallState.RINGING
                    TelephonyManager.EXTRA_STATE_OFFHOOK -> PhoneCallState.OFFHOOK
                    else -> PhoneCallState.IDLE
                }
                val ended = detector.callEnded(state) && graph.state.emergencyPaused
                val afterCall = state == PhoneCallState.IDLE && graph.state.emergencyAfterCallCommands().isNotEmpty()
                val afterEnd: suspend com.ghostmode.app.system.GhostActions.() -> Unit = {
                    if (ended) emergencyCallEnded()
                    if (afterCall) runEmergencyAfterCallCommands()
                }
                if (ended || afterCall) afterEnd else null
            }
            else -> null
        }
        if (task == null) return

        // NEW_OUTGOING_CALL is a foreground broadcast: Android gives the receiver 10 s, then may kill the
        // process. The switch-off may go on longer (it keeps trying while the call lasts), so the broadcast
        // is released after a few seconds and the work carries on in the app's own scope.
        val pendingResult = goAsync()
        val released = AtomicBoolean(false)
        val work = graph.actions.launch {
            try {
                task()
            } catch (error: Exception) {
                Log.e(TAG, "Handling $action failed", error)
            } finally {
                if (released.compareAndSet(false, true)) {
                    pendingResult.finish()
                } else {
                    graph.state.appendLog(
                        CommandLogEntry(
                            System.currentTimeMillis(), "emergency call", "Finished ${System.currentTimeMillis() - receivedAtMs} ms " +
                                "after the broadcast, which had been released after $RELEASE_AFTER_MS ms.", "", GhostModeController.EXIT_NOTE
                        )
                    )
                }
            }
        }
        graph.scope.launch {
            delay(RELEASE_AFTER_MS)
            if (work.isActive && released.compareAndSet(false, true)) pendingResult.finish()
        }
    }

    companion object {
        private const val TAG = "GhostEmergency"
        const val ACTION_RESUME = "com.ghostmode.app.emergency.RESUME"

        /**
         * Whether Android had to start the app for this broadcast, and how long before it that was, so
         * the log shows what a cold start costs on this phone.
         */
        private fun appStartNote(receivedAtElapsed: Long): String {
            val sinceStart = receivedAtElapsed - Process.getStartElapsedRealtime()
            return if (sinceStart < COLD_START_THRESHOLD_MS) {
                "The app was started for this call, $sinceStart ms before the call was reported to it"
            } else {
                "The app was already running"
            }
        }

        private const val COLD_START_THRESHOLD_MS = 10_000L
        /** Well inside the 10 s Android allows a foreground broadcast receiver. */
        private const val RELEASE_AFTER_MS = 8_000L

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

package com.ghostmode.app.system

import android.content.Context
import com.ghostmode.app.data.CommandLogEntry
import com.ghostmode.app.data.GhostStateRepository
import com.ghostmode.app.data.RestartHint
import com.ghostmode.app.domain.EmergencyRestoreResult
import com.ghostmode.app.domain.FailureReason
import com.ghostmode.app.domain.GhostModeController
import com.ghostmode.app.domain.TurnOutcome
import com.ghostmode.app.emergency.EmergencyResumeManager
import android.telephony.TelephonyManager
import com.ghostmode.app.scheduling.TimerManager
import com.ghostmode.app.service.StatusNotificationManager
import com.ghostmode.app.tile.GhostTileService
import com.ghostmode.app.widget.GhostWidgetProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * Entry point for every user- or system-triggered mode change (app, tile, widget, shortcuts,
 * schedule, timer, notification). Keeps alarms and system surfaces consistent with the result.
 */
class GhostActions(
    private val context: Context,
    val controller: GhostModeController,
    private val state: GhostStateRepository,
    private val scope: CoroutineScope
) {

    suspend fun turnOn(timerMinutes: Int? = null, automatic: Boolean = false): TurnOutcome =
        turnOnUntil(timerMinutes?.let { System.currentTimeMillis() + it * MILLIS_PER_MINUTE }, automatic)

    /**
     * Turns the mode on and, if [offAtMs] is set, arms the auto turn-off timer for that moment.
     *
     * After an emergency call the mode stays off for the call-back window: an [automatic] turn-on
     * (schedule, automation) waits for the end of the pause, which turns the mode on anyway, and no
     * turn-on at all happens while a call is still going on, since re-applying the preset could cut it.
     */
    suspend fun turnOnUntil(offAtMs: Long?, automatic: Boolean = false): TurnOutcome {
        if (state.emergencyPaused && (automatic || isCallActive())) {
            state.appendLog(
                CommandLogEntry(System.currentTimeMillis(), NOTE_EMERGENCY_COMMAND, NOTE_TURN_ON_HELD_BACK, "", GhostModeController.EXIT_NOTE)
            )
            return TurnOutcome.Failure(FailureReason.BUSY)
        }
        endEmergencyPause()
        // The ON sequence supersedes whatever the last emergency switch-off left for after the call.
        state.setEmergencyAfterCallCommands(emptyList())
        val outcome = if (state.isOn.value) controller.reapply() else controller.turnOn()
        if (offAtMs != null && state.isOn.value) armTimerAt(offAtMs)
        refreshSurfaces()
        return outcome
    }

    suspend fun turnOff(): TurnOutcome {
        endEmergencyPause()
        val outcome = controller.turnOff()
        if (!state.isOn.value) TimerManager.cancel(context)
        refreshSurfaces()
        return outcome
    }

    suspend fun toggle(): TurnOutcome = if (state.isOn.value) turnOff() else turnOn()

    suspend fun reapply(): TurnOutcome {
        val outcome = controller.reapply()
        refreshSurfaces()
        return outcome
    }

    /** Fire-and-forget variant for callers without their own coroutine scope. */
    fun launch(block: suspend GhostActions.() -> Unit): Job = scope.launch { block() }

    fun armTimerAt(fireAtMs: Long) {
        state.setTimerFireAtMs(fireAtMs)
        TimerManager.schedule(context, fireAtMs)
    }

    fun cancelTimer() {
        TimerManager.cancel(context)
        state.clearTimer()
    }

    // --- Emergency calls ---------------------------------------------------------------------

    /**
     * An emergency call is being placed: turn the mode off so the call connects. The mode comes
     * back [emergencyResumeMinutes][GhostStateRepository.emergencyResumeMinutes] after the call
     * ends; until the end is seen, a generous fallback covers a missed broadcast.
     *
     * Telecom has already started the call when it tells apps, so every millisecond counts and nothing
     * may make things worse for the call:
     * - a turn-on that is running right now is stopped before its next command
     *   ([GhostModeController.beginEmergencyStop]);
     * - the restore is the emergency variant ([GhostModeController.turnOffForEmergency]): network types
     *   first, one shell invocation, nothing that cycles the radio until the call is over;
     * - a busy or not yet ready shell is asked again every fraction of a second, and for as long as the
     *   call goes on (Android keeps retrying an emergency call for a while, so a late restore can still
     *   help), not only for the first [EMERGENCY_OFF_PATIENCE_MS].
     *
     * [reportedAtMs] is when the broadcast arrived; [appStartNote] says whether the app had to be started
     * for it, for the log.
     */
    suspend fun pauseForEmergency(reportedAtMs: Long = System.currentTimeMillis(), appStartNote: String? = null): TurnOutcome? {
        controller.beginEmergencyStop()
        try {
            if (state.emergencyPaused && !state.isOn.value) return null
            if (!state.isOn.value && !controller.isBusy.value) return null
            val timerAt = state.timerFireAtMs.value
            var result: EmergencyRestoreResult? = controller.turnOffForEmergency(reportedAtMs)
            while (result != null && result.isRetryable() && keepTrying(reportedAtMs)) {
                kotlinx.coroutines.delay(EMERGENCY_OFF_RETRY_MS)
                // Someone else's switch-off finished meanwhile: nothing left to do, and nothing to take back.
                if (!state.isOn.value && !controller.isBusy.value) {
                    result = null
                    break
                }
                result = controller.turnOffForEmergency(reportedAtMs)
            }
            val elapsed = System.currentTimeMillis() - reportedAtMs
            state.appendLog(
                CommandLogEntry(
                    timestampMs = System.currentTimeMillis(),
                    command = "emergency call dialled",
                    stdout = buildString {
                        append("Ghost Mode ${if (state.isOn.value) "still on" else "off"} $elapsed ms after the call was reported")
                        if (result == null) append(" (switched off by something else or already off)")
                        if (appStartNote != null) append(". $appStartNote")
                    },
                    stderr = "",
                    exitCode = if (state.isOn.value) 1 else 0
                )
            )
            // Only our own switch-off is taken back; if someone else turned the mode off meanwhile, leave it.
            if (result != null && !state.isOn.value && result.outcome !is TurnOutcome.Failure) {
                TimerManager.cancel(context)
                val resumeAt = reportedAtMs + EMERGENCY_CALL_GRACE_MS + state.emergencyResumeMinutes.value * MILLIS_PER_MINUTE
                state.setEmergencyPause(resumeAt, restoreTimerAtMs = timerAt)
                state.setEmergencyAfterCallCommands(result.afterCall)
                EmergencyResumeManager.schedule(context, resumeAt)
            }
            refreshSurfaces()
            return result?.outcome
        } finally {
            controller.endEmergencyStop()
        }
    }

    private fun EmergencyRestoreResult.isRetryable(): Boolean {
        val failure = outcome as? TurnOutcome.Failure ?: return false
        return failure.reason == FailureReason.BUSY || failure.reason == FailureReason.NOT_READY
    }

    private fun keepTrying(sinceMs: Long): Boolean {
        val elapsed = System.currentTimeMillis() - sinceMs
        return elapsed < EMERGENCY_OFF_PATIENCE_MS || (elapsed < EMERGENCY_OFF_MAX_PATIENCE_MS && isCallActive())
    }

    /**
     * Runs the restore commands an emergency switch-off left until no call is going on (airplane mode
     * toggles of the Android 9–11 preset). Dropped if the mode has been turned on again meanwhile.
     */
    suspend fun runEmergencyAfterCallCommands() {
        val commands = state.emergencyAfterCallCommands()
        if (commands.isEmpty() || isCallActive()) return
        if (state.isOn.value) {
            state.setEmergencyAfterCallCommands(emptyList())
            return
        }
        val outcome = controller.runAfterCall(commands)
        val retryLater = outcome is TurnOutcome.Failure && outcome.reason != FailureReason.ALL_COMMANDS_FAILED
        if (!retryLater) state.setEmergencyAfterCallCommands(emptyList())
    }

    /**
     * Runs the emergency switch-off without any call, so its timing can be measured on the phone, then
     * turns the mode back on. For those few seconds calls can reach the phone.
     */
    suspend fun rehearseEmergency(): TurnOutcome? {
        if (!state.isOn.value || state.emergencyPaused || isCallActive()) return null
        val startedAt = System.currentTimeMillis()
        val timerAt = state.timerFireAtMs.value
        val result = controller.turnOffForEmergency(startedAt) ?: return null
        val offAfter = System.currentTimeMillis() - startedAt
        if (state.isOn.value) {
            refreshSurfaces()
            return result.outcome
        }
        if (result.afterCall.isNotEmpty()) controller.runAfterCall(result.afterCall)
        val outcome = controller.turnOn()
        if (state.isOn.value && timerAt > System.currentTimeMillis()) armTimerAt(timerAt)
        state.appendLog(
            CommandLogEntry(
                timestampMs = System.currentTimeMillis(),
                command = NOTE_EMERGENCY_COMMAND,
                stdout = "Rehearsal, no call was made: Ghost Mode was off $offAfter ms after the start and is " +
                    "${if (state.isOn.value) "back on" else "STILL OFF"} after ${System.currentTimeMillis() - startedAt} ms." +
                    if (controller.restartHint() != RestartHint.NONE) {
                        " It was turned on again the usual way and asks for a restart (${controller.restartHint()}): until then calls may still come through."
                    } else {
                        ""
                    },
                stderr = "",
                exitCode = if (state.isOn.value) GhostModeController.EXIT_NOTE else 1
            )
        )
        refreshSurfaces()
        return outcome
    }

    /** A call ended while the emergency pause runs: the countdown restarts from now. */
    fun emergencyCallEnded() {
        if (!state.emergencyPaused) return
        val resumeAt = System.currentTimeMillis() + state.emergencyResumeMinutes.value * MILLIS_PER_MINUTE
        state.setEmergencyPause(resumeAt)
        EmergencyResumeManager.schedule(context, resumeAt)
    }

    /** The pause is over: bring the mode back unless a call is still going on. */
    suspend fun resumeAfterEmergency(): TurnOutcome? {
        if (!state.emergencyPaused) return null
        if (state.isOn.value) {
            endEmergencyPause()
            return null
        }
        if (isCallActive()) {
            rearmEmergencyAt(System.currentTimeMillis() + EMERGENCY_RETRY_MS)
            return null
        }
        // The ON sequence supersedes whatever was left for after the call.
        state.setEmergencyAfterCallCommands(emptyList())
        val outcome = controller.turnOn()
        if (!state.isOn.value) {
            // Backend not reachable yet (e.g. Shizuku stopped): stay paused and try again shortly.
            rearmEmergencyAt(System.currentTimeMillis() + EMERGENCY_RETRY_MS)
            return outcome
        }
        val timerAt = state.emergencyRestoreTimerAtMs()
        endEmergencyPause()
        if (timerAt > System.currentTimeMillis()) armTimerAt(timerAt)
        refreshSurfaces()
        return outcome
    }

    /** After a reboot or time change the alarm is gone: set it again, or resume if it is overdue. */
    suspend fun restoreEmergencyPause() {
        runEmergencyAfterCallCommands()
        if (!state.emergencyPaused) return
        val resumeAt = state.emergencyResumeAtMs.value
        if (resumeAt <= System.currentTimeMillis()) resumeAfterEmergency() else EmergencyResumeManager.schedule(context, resumeAt)
    }

    fun endEmergencyPause() {
        if (!state.emergencyPaused) return
        EmergencyResumeManager.cancel(context)
        state.clearEmergencyPause()
    }

    private fun rearmEmergencyAt(atMs: Long) {
        state.setEmergencyPause(atMs)
        EmergencyResumeManager.schedule(context, atMs)
    }

    private fun isCallActive(): Boolean = try {
        context.getSystemService(TelephonyManager::class.java)?.callState?.let { it != TelephonyManager.CALL_STATE_IDLE } ?: false
    } catch (_: SecurityException) {
        false
    }

    fun refreshSurfaces() {
        val isOn = state.isOn.value
        GhostWidgetProvider.refreshAll(context, isOn)
        GhostTileService.requestTileUpdate(context)
        StatusNotificationManager.update(
            context = context,
            isOn = isOn,
            showStatus = state.notificationEnabled.value,
            sinceMs = state.isOnTimestampMs.value,
            needsReapply = controller.needsReapply(),
            needsRestart = controller.restartHint() == RestartHint.NEEDED
        )
    }

    private companion object {
        const val MILLIS_PER_MINUTE = 60_000L
        const val EMERGENCY_CALL_GRACE_MS = 30 * MILLIS_PER_MINUTE
        const val EMERGENCY_RETRY_MS = 60_000L
        const val EMERGENCY_OFF_RETRY_MS = 200L
        const val EMERGENCY_OFF_PATIENCE_MS = 30_000L
        /** While the call goes on, keep trying this long: Android's own emergency redial runs up to 2 min. */
        const val EMERGENCY_OFF_MAX_PATIENCE_MS = 3 * 60_000L
        const val NOTE_EMERGENCY_COMMAND = "emergency call"
        const val NOTE_TURN_ON_HELD_BACK =
            "Not turned on: the pause after an emergency call is running, so the emergency services can call back. " +
                "It ends on its own, or turn Ghost Mode on yourself once no call is going on."
    }
}

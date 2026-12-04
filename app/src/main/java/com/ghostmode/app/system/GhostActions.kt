package com.ghostmode.app.system

import android.content.Context
import com.ghostmode.app.data.CommandLogEntry
import com.ghostmode.app.data.GhostStateRepository
import com.ghostmode.app.data.RestartHint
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

    suspend fun turnOn(timerMinutes: Int? = null): TurnOutcome =
        turnOnUntil(timerMinutes?.let { System.currentTimeMillis() + it * MILLIS_PER_MINUTE })

    /** Turns the mode on and, if [offAtMs] is set, arms the auto turn-off timer for that moment. */
    suspend fun turnOnUntil(offAtMs: Long?): TurnOutcome {
        endEmergencyPause()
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
     */
    suspend fun pauseForEmergency(): TurnOutcome? {
        if (!state.isOn.value || state.emergencyPaused) return null
        val now = System.currentTimeMillis()
        val timerAt = state.timerFireAtMs.value
        // A switch that is already running (the user's, a schedule's) must not make the call wait
        // long: ask again every fraction of a second until the mode is really off.
        var outcome = controller.turnOff()
        val giveUpAt = now + EMERGENCY_OFF_PATIENCE_MS
        while (state.isOn.value && outcome is TurnOutcome.Failure && System.currentTimeMillis() < giveUpAt) {
            kotlinx.coroutines.delay(EMERGENCY_OFF_RETRY_MS)
            outcome = controller.turnOff()
        }
        // Only our own switch-off is taken back; if someone else turned the mode off meanwhile, leave it.
        state.appendLog(
            CommandLogEntry(
                timestampMs = System.currentTimeMillis(),
                command = "emergency call dialled",
                stdout = "Ghost Mode ${if (state.isOn.value) "still on" else "off"} ${System.currentTimeMillis() - now} ms after the call was reported",
                stderr = "",
                exitCode = if (state.isOn.value) 1 else 0
            )
        )
        if (!state.isOn.value && outcome !is TurnOutcome.Failure) {
            TimerManager.cancel(context)
            val resumeAt = now + EMERGENCY_CALL_GRACE_MS + state.emergencyResumeMinutes.value * MILLIS_PER_MINUTE
            state.setEmergencyPause(resumeAt, restoreTimerAtMs = timerAt)
            EmergencyResumeManager.schedule(context, resumeAt)
        }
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
    }
}

package com.ghostmode.app.emergency

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import com.ghostmode.app.scheduling.ScheduleManager

/** Alarm that brings Ghost Mode back after an emergency call. */
object EmergencyResumeManager {

    fun schedule(context: Context, fireAtMs: Long) {
        val alarmManager = context.getSystemService(AlarmManager::class.java) ?: return
        ScheduleManager.setAlarm(alarmManager, fireAtMs, pendingIntent(context))
    }

    fun cancel(context: Context) {
        context.getSystemService(AlarmManager::class.java)?.cancel(pendingIntent(context))
    }

    private fun pendingIntent(context: Context): PendingIntent =
        PendingIntent.getBroadcast(
            context,
            REQUEST_CODE,
            Intent(context, EmergencyCallReceiver::class.java).setAction(EmergencyCallReceiver.ACTION_RESUME),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

    private const val REQUEST_CODE = 43
}

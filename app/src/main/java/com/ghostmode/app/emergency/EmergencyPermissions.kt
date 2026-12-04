package com.ghostmode.app.emergency

import android.Manifest

/** Runtime permissions that let the app see an emergency call being placed and ended. */
val EMERGENCY_PERMISSIONS = arrayOf(Manifest.permission.READ_PHONE_STATE, Manifest.permission.PROCESS_OUTGOING_CALLS)

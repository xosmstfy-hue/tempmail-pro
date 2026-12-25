package com.bhnsoftech.tempmailpro

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.PowerManager
import android.provider.Settings

/** Asks for the one exemption that keeps a 24-hour poll from being frozen by Doze. */
object BatteryOptimization {
    fun isExempt(context: Context): Boolean =
        context.getSystemService(PowerManager::class.java)?.isIgnoringBatteryOptimizations(context.packageName) ?: true

    fun request(activity: Activity) {
        if (isExempt(activity)) return
        val intent =
            Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:${activity.packageName}"))
        runCatching { activity.startActivity(intent) }
    }
}

package com.hsissa.zentra.service

import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.service.quicksettings.TileService
import android.util.Log
import com.hsissa.zentra.ZentraApplication
import com.hsissa.zentra.core.SettingsManager
import com.hsissa.zentra.widget.ZentraWidgetProvider

/**
 * Restores periodic background checks, widget state, Quick Settings tile, and
 * (on API < 35 where allowed) the opt-in UsageMonitorService after device reboot or app update.
 */
class BootCompletedReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        if (action != Intent.ACTION_BOOT_COMPLETED && action != Intent.ACTION_MY_PACKAGE_REPLACED) {
            return
        }

        ZentraApplication.scheduleMindfulnessCheck(context)
        ZentraWidgetProvider.notifyWidgetDataChanged(context)
        TileService.requestListeningState(context, ComponentName(context, FocusTileService::class.java))

        val settings = SettingsManager.getInstance(context)
        if (settings.isBackgroundMonitorEnabled() && UsageStatsHelper.hasUsagePermission(context)) {
            // Android 15 (API 35+) restricts starting specialUse FGS directly from BOOT_COMPLETED;
            // on API 35+ it resumes on next app open while WorkManager continues 15m checks.
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.VANILLA_ICE_CREAM) {
                try {
                    UsageMonitorService.start(context)
                } catch (e: Exception) {
                    Log.w(TAG, "Unable to restart UsageMonitorService on boot", e)
                }
            }
        }
    }

    companion object {
        private const val TAG = "BootCompletedReceiver"
    }
}

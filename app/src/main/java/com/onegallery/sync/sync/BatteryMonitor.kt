package com.onegallery.sync.sync

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager

data class BatterySnapshot(
    val percent: Int,
    val charging: Boolean,
)

class BatteryMonitor(context: Context) {
    private val appContext = context.applicationContext

    fun snapshot(): BatterySnapshot {
        val intent = appContext.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        return batterySnapshotFromExtras(
            level = intent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1,
            scale = intent?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1,
            status = intent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1,
            plugged = intent?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0,
        )
    }

    fun blocksSync(prefs: SyncPreferences): Boolean {
        if (!prefs.pauseSyncOnLowBattery) return false
        val snap = snapshot()
        return syncBlockedByBattery(
            percent = snap.percent,
            charging = snap.charging,
            minPercent = prefs.pauseSyncBatteryPercent,
        )
    }
}

internal fun batterySnapshotFromExtras(
    level: Int,
    scale: Int,
    status: Int,
    plugged: Int,
): BatterySnapshot {
    val percent = if (level >= 0 && scale > 0) {
        ((level * 100f) / scale).toInt().coerceIn(0, 100)
    } else {
        -1
    }
    val charging = plugged != 0 ||
        status == BatteryManager.BATTERY_STATUS_CHARGING ||
        status == BatteryManager.BATTERY_STATUS_FULL
    return BatterySnapshot(percent = percent, charging = charging)
}

/** Sem leitura de bateria, o sync segue. Carregando, o limite de bateria não segura o sync. */
internal fun syncBlockedByBattery(
    percent: Int,
    charging: Boolean,
    enabled: Boolean = true,
    minPercent: Int = SyncPolicy.SYNC_MIN_BATTERY_PERCENT,
): Boolean {
    if (!enabled) return false
    if (charging) return false
    if (percent < 0) return false
    return percent <= minPercent
}

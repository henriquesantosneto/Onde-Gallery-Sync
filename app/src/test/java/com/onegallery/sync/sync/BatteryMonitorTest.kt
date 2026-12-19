package com.onegallery.sync.sync

import android.os.BatteryManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BatteryMonitorTest {
    @Test
    fun thirtyPercentOrLessStopsSyncWhenNotCharging() {
        assertTrue(syncBlockedByBattery(percent = 30, charging = false))
        assertTrue(syncBlockedByBattery(percent = 12, charging = false))
        assertFalse(syncBlockedByBattery(percent = 31, charging = false))
    }

    @Test
    fun chargingAllowsSyncEvenWithLowBattery() {
        assertFalse(syncBlockedByBattery(percent = 20, charging = true))
    }

    @Test
    fun turnedOffRuleDoesNotStopSync() {
        assertFalse(syncBlockedByBattery(percent = 10, charging = false, enabled = false))
    }

    @Test
    fun customPercentUsesTheChosenLimit() {
        assertTrue(syncBlockedByBattery(percent = 40, charging = false, minPercent = 40))
        assertFalse(syncBlockedByBattery(percent = 41, charging = false, minPercent = 40))
    }

    @Test
    fun unknownLevelDoesNotStopSync() {
        assertFalse(syncBlockedByBattery(percent = -1, charging = false))
    }

    @Test
    fun percentComesFromLevelAndScale() {
        val snap = batterySnapshotFromExtras(
            level = 15,
            scale = 50,
            status = BatteryManager.BATTERY_STATUS_DISCHARGING,
            plugged = 0,
        )
        assertEquals(30, snap.percent)
        assertFalse(snap.charging)
    }
}

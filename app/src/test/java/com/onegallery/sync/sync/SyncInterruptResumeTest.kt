package com.onegallery.sync.sync

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SyncInterruptResumeTest {
    @Test
    fun manualSyncIgnoresWifiOnly() {
        assertFalse(automaticCloudPausedByWifi(wifiBlocked = true, userInitiatedSync = true))
        assertTrue(automaticCloudPausedByWifi(wifiBlocked = true, userInitiatedSync = false))
        assertFalse(automaticCloudPausedByWifi(wifiBlocked = false, userInitiatedSync = false))
    }

    @Test
    fun manualSyncIgnoresBatteryPause() {
        assertFalse(automaticCloudPausedByBattery(batteryBlocked = true, userInitiatedSync = true))
        assertTrue(automaticCloudPausedByBattery(batteryBlocked = true, userInitiatedSync = false))
        assertFalse(automaticCloudPausedByBattery(batteryBlocked = false, userInitiatedSync = false))
    }

    @Test
    fun batteryPauseDoesNotRestartThumbnails() {
        assertFalse(
            shouldResumeWorkAfterSyncInterrupt(
                cancelReason = SyncCancelReason.BATTERY_POLICY,
                batteryBlocked = true,
                wifiBlocked = false,
            ),
        )
    }

    @Test
    fun wifiPauseDoesNotRestartThumbnails() {
        assertFalse(
            shouldResumeWorkAfterSyncInterrupt(
                cancelReason = SyncCancelReason.WIFI_POLICY,
                batteryBlocked = false,
                wifiBlocked = true,
            ),
        )
    }

    @Test
    fun ordinaryInterruptCanFinishThumbnails() {
        assertTrue(
            shouldResumeWorkAfterSyncInterrupt(
                cancelReason = SyncCancelReason.NONE,
                batteryBlocked = false,
                wifiBlocked = false,
            ),
        )
    }
}

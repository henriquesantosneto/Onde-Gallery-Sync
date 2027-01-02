package com.onegallery.sync.sync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SyncUiBusyStateTest {
    @Test
    fun idleScreenIsNotBusy() {
        assertFalse(SyncUiState().isSyncBusy)
    }

    @Test
    fun userClickWaitingForThumbnailsKeepsTheButtonBusy() {
        val state = SyncUiState(syncStartPending = true)
        assertTrue(state.isSyncBusy)
    }

    @Test
    fun finishedSyncWithIdlePhaseIsNotBusy() {
        val state = SyncUiState(
            isRunning = false,
            progressPhase = SyncProgressPhase.IDLE,
            lastMessage = "Sync: 2 enviados.",
        )
        assertFalse(state.isSyncBusy)
    }

    @Test
    fun galleryUsePauseShowsPausedAndKeepsThePreviousStatus() {
        val running = SyncUiState(
            isRunning = true,
            progressPhase = SyncProgressPhase.RECONCILING_LOCAL,
            activityHeadline = "Enviando para OneDrive…",
            activityDetail = "12/40",
            syncProgressPercent = 42,
        )
        assertEquals("Enviando para OneDrive…", running.settingsSyncStatusHeadline())
        val paused = running.copy(galleryUsePaused = true)
        assertEquals("Pausado", paused.settingsSyncStatusHeadline())
        assertEquals("Pausado", paused.currentSyncOperationName())
        assertEquals("Enviando para OneDrive…", paused.activityHeadline)
        assertEquals(42, paused.syncProgressPercent)
        assertEquals("Enviando para OneDrive…", paused.copy(galleryUsePaused = false).settingsSyncStatusHeadline())
    }
}

package com.onegallery.sync.sync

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
}

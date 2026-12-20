package com.onegallery.sync.sync

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UiSyncHandoffGateTest {

    @Test
    fun freshProcess_workerMayRestartSync() {
        val gate = UiSyncHandoffGate()
        assertFalse(gate.shouldWaitOrSkipRestart())
    }

    @Test
    fun screenSync_workerWaitsAndDoesNotStartAnother() {
        val gate = UiSyncHandoffGate()
        gate.begin()
        assertTrue(gate.shouldWaitOrSkipRestart())
        assertTrue(gate.isActive())
        gate.end()
        assertTrue(gate.shouldWaitOrSkipRestart())
        assertFalse(gate.isActive())
    }

    @Test
    fun nextScreenSync_clearsThePreviousFinish() {
        val gate = UiSyncHandoffGate()
        gate.begin()
        gate.end()
        gate.begin()
        assertTrue(gate.isActive())
        assertTrue(gate.shouldWaitOrSkipRestart())
    }
}

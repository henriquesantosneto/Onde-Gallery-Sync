package com.onegallery.sync.sync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SyncOverallProgressTest {

    @Test
    fun idleHasNoPercent() {
        assertNull(syncOverallPercent(SyncProgressPhase.IDLE))
    }

    @Test
    fun phasesAdvanceAndStayBelowOneHundred() {
        val preparing = syncOverallPercent(SyncProgressPhase.PREPARING)!!
        val indexing = syncOverallPercent(SyncProgressPhase.INDEXING_LOCAL, done = 50, total = 100)!!
        val listing = syncOverallPercent(SyncProgressPhase.LISTING_REMOTE)!!
        val cloud = syncOverallPercent(SyncProgressPhase.REGISTERING_CLOUD_ONLY, done = 10, total = 10)!!
        val finishing = syncOverallPercent(SyncProgressPhase.FINISHING)!!
        assertTrue(preparing < indexing)
        assertTrue(indexing < listing)
        assertTrue(listing < cloud)
        assertTrue(cloud <= finishing)
        assertTrue(finishing < 100)
    }

    @Test
    fun statusTextKeepsOperationAndPercent() {
        assertEquals(
            "Enviando para Dropbox… 42%",
            syncProgressStatusText("Enviando para Dropbox…", 42),
        )
        assertEquals("Sincronizando…", syncProgressStatusText("  ", null))
    }

    @Test
    fun compareThenUploadStayInOrder() {
        val compared = reconcileComparePercent(done = 100, total = 100)
        val uploadStart = reconcileUploadPercent(done = 0, total = 10)
        val uploaded = reconcileUploadPercent(done = 10, total = 10)
        assertEquals(68, compared)
        assertEquals(68, uploadStart)
        assertEquals(86, uploaded)
    }
}

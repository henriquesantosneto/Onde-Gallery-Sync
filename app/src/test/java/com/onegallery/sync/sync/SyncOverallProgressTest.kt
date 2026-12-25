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
    fun preparingHasNoPercent() {
        assertNull(syncOverallPercent(SyncProgressPhase.PREPARING))
    }

    @Test
    fun phasesAdvanceAndStayBelowOneHundred() {
        val indexing = syncOverallPercent(SyncProgressPhase.INDEXING_LOCAL, done = 50, total = 100)!!
        val listing = syncOverallPercent(SyncProgressPhase.LISTING_REMOTE)!!
        val cloud = syncOverallPercent(SyncProgressPhase.REGISTERING_CLOUD_ONLY, done = 10, total = 10)!!
        val finishing = syncOverallPercent(SyncProgressPhase.FINISHING)!!
        assertTrue(indexing < listing)
        assertTrue(listing < cloud)
        assertTrue(cloud <= finishing)
        assertTrue(finishing < 100)
    }

    @Test
    fun groupedPreviewUsesTheProcessSpan() {
        val start = syncOverallPercent(SyncProgressPhase.PREFETCH_THUMBNAILS, done = 0, total = 100)!!
        val half = syncOverallPercent(SyncProgressPhase.PREFETCH_THUMBNAILS, done = 50, total = 100)!!
        val capture = syncOverallPercent(SyncProgressPhase.BACKFILL_CAPTURE_DATE, done = 0, total = 100)!!
        assertEquals(76, start)
        assertEquals(84, half)
        assertEquals(92, capture)
        assertTrue(half < capture)
    }

    @Test
    fun previewDownloadHasItsOwnPercent() {
        assertEquals(0, operationProgressPercent(SyncProgressPhase.PREFETCH_THUMBNAILS, 0, 40))
        assertEquals(50, operationProgressPercent(SyncProgressPhase.PREFETCH_THUMBNAILS, 20, 40))
        assertEquals(99, operationProgressPercent(SyncProgressPhase.PREFETCH_THUMBNAILS, 40, 40))
        assertEquals(15, operationProgressPercent(SyncProgressPhase.PREFETCH_THUMBNAILS, 1200, 8000))
        assertNull(operationProgressPercent(SyncProgressPhase.PREFETCH_THUMBNAILS, null, null))
        assertNull(operationProgressPercent(SyncProgressPhase.RECONCILING_LOCAL, 1, 2))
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
        assertEquals(44, compared)
        assertEquals(44, uploadStart)
        assertEquals(58, uploaded)
    }
}

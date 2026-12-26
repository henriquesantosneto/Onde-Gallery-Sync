package com.onegallery.sync.sync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SyncLongTaskWaitStatusTest {
    @Test
    fun thumbnailWaitKeepsStepAndCount() {
        val status = syncLongTaskWaitStatus(
            localIndexRunning = false,
            indexedCount = 40,
            thumbnailWork = true,
            missingThumbnails = 680,
            thumbnailDone = 120,
            thumbnailTotal = 800,
            indexingCaptureDate = false,
            currentHeadline = "",
            currentDetail = "",
            currentPhase = SyncProgressPhase.IDLE,
        )
        assertEquals(SyncProgressPhase.PREFETCH_THUMBNAILS, status.phase)
        assertEquals("Completando miniaturas no cache…", status.headline)
        assertEquals(
            ThumbnailPrefetchRunner.thumbnailProgressDetail(120, 800),
            status.detail,
        )
        assertTrue(status.detail.contains("em paralelo"))
        assertEquals(120, status.done)
        assertEquals(800, status.total)
        assertFalse(status.headline.startsWith("Aguardando as miniaturas"))
    }

    @Test
    fun emptyIndexWaitShowsLocalIndexStep() {
        val status = syncLongTaskWaitStatus(
            localIndexRunning = true,
            indexedCount = 0,
            thumbnailWork = false,
            missingThumbnails = 0,
            thumbnailDone = 0,
            thumbnailTotal = 0,
            indexingCaptureDate = false,
            currentHeadline = "Aguardando as miniaturas…",
            currentDetail = "",
            currentPhase = SyncProgressPhase.PREPARING,
        )
        assertEquals(SyncProgressPhase.INDEXING_LOCAL, status.phase)
        assertEquals("Indexando arquivos do aparelho…", status.headline)
        assertEquals("Lendo fotos e vídeos do aparelho.", status.detail)
    }

    @Test
    fun liveThumbnailHeadlineIsKept() {
        val status = syncLongTaskWaitStatus(
            localIndexRunning = false,
            indexedCount = 12,
            thumbnailWork = true,
            missingThumbnails = 3,
            thumbnailDone = 9,
            thumbnailTotal = 12,
            indexingCaptureDate = false,
            currentHeadline = "Miniaturas do Dropbox…",
            currentDetail = "9/12 · faltam 3",
            currentPhase = SyncProgressPhase.PREFETCH_THUMBNAILS,
        )
        assertEquals("Miniaturas do Dropbox…", status.headline)
        assertEquals(ThumbnailPrefetchRunner.thumbnailProgressDetail(9, 12), status.detail)
        assertTrue(status.detail.contains("em paralelo"))
    }
}

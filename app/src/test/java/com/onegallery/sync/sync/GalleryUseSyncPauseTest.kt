package com.onegallery.sync.sync

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GalleryUseSyncPauseTest {

    @Test
    fun smallIndexChangeContinues() {
        assertFalse(GalleryUseSyncPause.shouldRestart(indexRowDelta = 8, newInconsistencyErrors = 0))
        assertFalse(GalleryUseSyncPause.shouldRestart(indexRowDelta = 0, newInconsistencyErrors = 2))
    }

    @Test
    fun largeIndexChangeOrErrorsRestart() {
        assertTrue(GalleryUseSyncPause.shouldRestart(indexRowDelta = 9, newInconsistencyErrors = 0))
        assertTrue(GalleryUseSyncPause.shouldRestart(indexRowDelta = 0, newInconsistencyErrors = 3))
    }
}

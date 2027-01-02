package com.onegallery.sync.sync

import com.onegallery.sync.ui.gallery.galleryUseHoldsNextSyncFile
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
    fun secondaryWorkWaitsWhileGalleryLoadsOrUserInteracts() {
        assertTrue(
            galleryUseHoldsNextSyncFile(
                galleryInUse = true,
                contentStillLoading = true,
                scrolling = false,
                photoOpen = false,
                touching = false,
            ),
        )
        assertTrue(
            galleryUseHoldsNextSyncFile(
                galleryInUse = true,
                contentStillLoading = false,
                scrolling = false,
                photoOpen = false,
                touching = true,
            ),
        )
        assertTrue(
            galleryUseHoldsNextSyncFile(
                galleryInUse = false,
                contentStillLoading = false,
                scrolling = true,
                photoOpen = false,
                touching = false,
            ),
        )
        assertTrue(
            galleryUseHoldsNextSyncFile(
                galleryInUse = false,
                contentStillLoading = false,
                scrolling = false,
                photoOpen = true,
                touching = false,
            ),
        )
        assertFalse(
            galleryUseHoldsNextSyncFile(
                galleryInUse = true,
                contentStillLoading = false,
                scrolling = false,
                photoOpen = false,
                touching = false,
            ),
        )
        assertFalse(
            galleryUseHoldsNextSyncFile(
                galleryInUse = false,
                contentStillLoading = true,
                scrolling = false,
                photoOpen = false,
                touching = false,
            ),
        )
    }

    @Test
    fun largeIndexChangeOrErrorsRestart() {
        assertTrue(GalleryUseSyncPause.shouldRestart(indexRowDelta = 9, newInconsistencyErrors = 0))
        assertTrue(GalleryUseSyncPause.shouldRestart(indexRowDelta = 0, newInconsistencyErrors = 3))
    }
}

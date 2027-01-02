package com.onegallery.sync.sync

import com.onegallery.sync.ui.gallery.GalleryGridScrollGate
import com.onegallery.sync.ui.gallery.galleryUseHoldsNextSyncFile
import org.junit.Assert.assertEquals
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
    fun syncScreenDoesNotHoldForGalleryUse() {
        GalleryGridScrollGate.galleryInUse = true
        GalleryGridScrollGate.photosSurfaceInUse = true
        GalleryGridScrollGate.photosContentPending = true
        GalleryGridScrollGate.isUserScrollingGrid = true
        GalleryGridScrollGate.inlineVideoPreviewEnabled = false
        ThumbnailPace.syncQueueScreenVisible = true
        try {
            assertFalse(GalleryGridScrollGate.galleryUseHoldsSync())
            ThumbnailPace.syncQueueScreenVisible = false
            assertTrue(GalleryGridScrollGate.galleryUseHoldsSync())
        } finally {
            GalleryGridScrollGate.galleryInUse = false
            GalleryGridScrollGate.photosSurfaceInUse = false
            GalleryGridScrollGate.photosContentPending = false
            GalleryGridScrollGate.isUserScrollingGrid = false
            GalleryGridScrollGate.inlineVideoPreviewEnabled = true
            GalleryGridScrollGate.lastGalleryTouchElapsed = 0L
            ThumbnailPace.syncQueueScreenVisible = false
        }
    }

    @Test
    fun firstSyncDoesNotHoldForGalleryUse() {
        GalleryGridScrollGate.galleryInUse = true
        GalleryGridScrollGate.isUserScrollingGrid = true
        GalleryGridScrollGate.firstSyncPending = true
        ThumbnailPace.syncQueueScreenVisible = false
        GalleryGridScrollGate.noteGalleryTouch()
        try {
            assertFalse(GalleryGridScrollGate.galleryUseHoldsSync())
            GalleryGridScrollGate.firstSyncPending = false
            assertTrue(GalleryGridScrollGate.galleryUseHoldsSync())
        } finally {
            GalleryGridScrollGate.galleryInUse = false
            GalleryGridScrollGate.isUserScrollingGrid = false
            GalleryGridScrollGate.firstSyncPending = false
            GalleryGridScrollGate.lastGalleryTouchElapsed = 0L
            ThumbnailPace.syncQueueScreenVisible = false
        }
    }

    @Test
    fun galleryTouchHoldsSideWorkForTwoMinutes() {
        assertEquals(120_000L, GalleryGridScrollGate.GALLERY_USE_PAUSE_MS)
        GalleryGridScrollGate.galleryInUse = true
        GalleryGridScrollGate.isUserScrollingGrid = false
        ThumbnailPace.syncQueueScreenVisible = false
        val now = ThumbnailPace.nowMs()
        try {
            GalleryGridScrollGate.lastGalleryTouchElapsed = now
            assertTrue(GalleryGridScrollGate.galleryUseHoldsSync())
            GalleryGridScrollGate.lastGalleryTouchElapsed = now - 119_000L
            assertTrue(GalleryGridScrollGate.galleryTouchWithinPauseWindow(now))
            GalleryGridScrollGate.lastGalleryTouchElapsed = now - 120_000L
            assertFalse(GalleryGridScrollGate.galleryTouchWithinPauseWindow(now))
            assertFalse(GalleryGridScrollGate.galleryUseHoldsSync())
            GalleryGridScrollGate.noteGalleryTouch()
            assertTrue(GalleryGridScrollGate.galleryUseHoldsSync())
            ThumbnailPace.syncQueueScreenVisible = true
            assertFalse(GalleryGridScrollGate.galleryUseHoldsSync())
        } finally {
            GalleryGridScrollGate.galleryInUse = false
            GalleryGridScrollGate.isUserScrollingGrid = false
            GalleryGridScrollGate.lastGalleryTouchElapsed = 0L
            ThumbnailPace.syncQueueScreenVisible = false
        }
    }

    @Test
    fun albumAssemblyWaitsUnlessOpenAlbumsScreenNeedsTheList() {
        GalleryGridScrollGate.galleryInUse = true
        GalleryGridScrollGate.albumsSurfaceInUse = false
        GalleryGridScrollGate.albumsContentPending = true
        GalleryGridScrollGate.isUserScrollingGrid = false
        ThumbnailPace.syncQueueScreenVisible = false
        GalleryGridScrollGate.noteGalleryTouch()
        try {
            assertTrue(GalleryGridScrollGate.albumListAssemblyShouldWait())
            GalleryGridScrollGate.albumsSurfaceInUse = true
            assertFalse(GalleryGridScrollGate.albumListAssemblyShouldWait())
        } finally {
            GalleryGridScrollGate.galleryInUse = false
            GalleryGridScrollGate.albumsSurfaceInUse = false
            GalleryGridScrollGate.albumsContentPending = false
            GalleryGridScrollGate.lastGalleryTouchElapsed = 0L
            ThumbnailPace.syncQueueScreenVisible = false
        }
    }

    @Test
    fun largeIndexChangeOrErrorsRestart() {
        assertTrue(GalleryUseSyncPause.shouldRestart(indexRowDelta = 9, newInconsistencyErrors = 0))
        assertTrue(GalleryUseSyncPause.shouldRestart(indexRowDelta = 0, newInconsistencyErrors = 3))
    }
}

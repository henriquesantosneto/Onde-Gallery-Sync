package com.onegallery.sync.sync

import com.onegallery.sync.ui.gallery.GalleryGridScrollGate
import com.onegallery.sync.ui.gallery.routeKeepsSyncQuiet
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ThumbnailPrefetchRunnerAdaptiveTest {

    @Test
    fun adaptiveParallelSlots_followsWhetherThePhoneIsRestingOrInUse() {
        GalleryGridScrollGate.isUserScrollingGrid = false
        GalleryGridScrollGate.galleryInUse = false
        GalleryGridScrollGate.inlineVideoPreviewEnabled = true
        ThumbnailPace.appInForeground = false
        ThumbnailPace.screenInteractive = false
        ThumbnailPace.lastInteractionElapsed = 0L
        ThumbnailPace.syncQueueScreenVisible = false
        try {
            assertEquals(8, ThumbnailPrefetchRunner.adaptiveParallelSlots(8))
            ThumbnailPace.screenInteractive = true
            ThumbnailPace.appInForeground = true
            ThumbnailPace.lastInteractionElapsed = ThumbnailPace.nowMs()
            assertEquals(2, ThumbnailPrefetchRunner.adaptiveParallelSlots(8))
            ThumbnailPace.syncQueueScreenVisible = true
            assertEquals(12, ThumbnailPrefetchRunner.adaptiveParallelSlots(8))
            ThumbnailPace.syncQueueScreenVisible = false
            ThumbnailPace.lastInteractionElapsed = ThumbnailPace.nowMs() - ThumbnailPace.IDLE_AFTER_MS - 1
            assertEquals(4, ThumbnailPrefetchRunner.adaptiveParallelSlots(8))
            ThumbnailPace.appInForeground = false
            assertEquals(8, ThumbnailPrefetchRunner.adaptiveParallelSlots(8))
            GalleryGridScrollGate.isUserScrollingGrid = true
            assertEquals(1, ThumbnailPrefetchRunner.adaptiveParallelSlots(8))
            GalleryGridScrollGate.isUserScrollingGrid = false
            GalleryGridScrollGate.inlineVideoPreviewEnabled = false
            assertEquals(1, ThumbnailPrefetchRunner.adaptiveParallelSlots(8))
        } finally {
            GalleryGridScrollGate.isUserScrollingGrid = false
            GalleryGridScrollGate.galleryInUse = false
            GalleryGridScrollGate.inlineVideoPreviewEnabled = true
            ThumbnailPace.appInForeground = false
            ThumbnailPace.screenInteractive = true
            ThumbnailPace.lastInteractionElapsed = 0L
            ThumbnailPace.syncQueueScreenVisible = false
        }
    }

    @Test
    fun bulkPrefetchDefersOnlyWhileTheGridIsScrolling() {
        GalleryGridScrollGate.isUserScrollingGrid = false
        GalleryGridScrollGate.galleryInUse = false
        try {
            assertFalse(GalleryGridScrollGate.shouldDeferBulkThumbnailPrefetch())
            GalleryGridScrollGate.galleryInUse = true
            assertFalse(GalleryGridScrollGate.shouldDeferBulkThumbnailPrefetch())
            assertTrue(GalleryGridScrollGate.shouldUseQuietGalleryThumbnailPass())
            GalleryGridScrollGate.isUserScrollingGrid = true
            assertTrue(GalleryGridScrollGate.shouldDeferBulkThumbnailPrefetch())
            assertFalse(GalleryGridScrollGate.shouldUseQuietGalleryThumbnailPass())
        } finally {
            GalleryGridScrollGate.isUserScrollingGrid = false
            GalleryGridScrollGate.galleryInUse = false
        }
    }

    @Test
    fun syncScreenAndSettingsKeepTheFastThumbnailPath() {
        assertTrue(routeKeepsSyncQuiet("gallery"))
        assertTrue(routeKeepsSyncQuiet("albums"))
        assertTrue(routeKeepsSyncQuiet("media/photo.jpg"))
        assertFalse(routeKeepsSyncQuiet("settings"))
        assertFalse(routeKeepsSyncQuiet("settings/sync"))
        assertFalse(routeKeepsSyncQuiet(null))
    }
}

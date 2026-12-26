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
        ThumbnailPace.phoneLightlyUsed = false
        ThumbnailPace.loadCeiling = ThumbnailPace.SYNC_SCREEN
        try {
            assertEquals(8, ThumbnailPrefetchRunner.adaptiveParallelSlots(8))
            ThumbnailPace.screenInteractive = true
            ThumbnailPace.appInForeground = true
            ThumbnailPace.lastInteractionElapsed = ThumbnailPace.nowMs()
            assertEquals(2, ThumbnailPrefetchRunner.adaptiveParallelSlots(8))
            ThumbnailPace.syncQueueScreenVisible = true
            assertEquals(16, ThumbnailPrefetchRunner.adaptiveParallelSlots(8))
            assertEquals(
                "12/40 · faltam 28 · até 16 em paralelo.",
                ThumbnailPrefetchRunner.thumbnailProgressDetail(12, 40),
            )
            ThumbnailPace.loadCeiling = 4
            assertEquals(
                "12/40 · faltam ~28 · até 4 em paralelo.",
                ThumbnailPrefetchRunner.thumbnailProgressDetail(12, 40, approximateRemaining = true),
            )
            ThumbnailPace.loadCeiling = ThumbnailPace.SYNC_SCREEN
            ThumbnailPace.syncQueueScreenVisible = false
            ThumbnailPace.lastInteractionElapsed = ThumbnailPace.nowMs() - ThumbnailPace.IDLE_AFTER_MS - 1
            assertEquals(4, ThumbnailPrefetchRunner.adaptiveParallelSlots(8))
            ThumbnailPace.appInForeground = false
            assertEquals(8, ThumbnailPrefetchRunner.adaptiveParallelSlots(8))
            ThumbnailPace.phoneLightlyUsed = true
            assertEquals(16, ThumbnailPrefetchRunner.adaptiveParallelSlots(8))
            ThumbnailPace.phoneLightlyUsed = false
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
            ThumbnailPace.phoneLightlyUsed = false
            ThumbnailPace.loadCeiling = ThumbnailPace.SYNC_SCREEN
        }
    }

    @Test
    fun loadCeiling_stepsDownWhileBusyAndBackUpWhenThePhoneEases() {
        var ceiling = ThumbnailPace.SYNC_SCREEN
        var ease = 0
        val busyApp = nextLoadCeiling(ThumbnailPace.SYNC_SCREEN, thermalBusy = false, overloaded = false, easeStreak = 0)
        assertEquals(ThumbnailPace.SYNC_SCREEN, busyApp.ceiling)
        repeat(4) {
            val next = nextLoadCeiling(ceiling, thermalBusy = false, overloaded = true, easeStreak = ease)
            ceiling = next.ceiling
            ease = next.easeStreak
        }
        assertEquals(1, ceiling)
        repeat(3) {
            val next = nextLoadCeiling(ceiling, thermalBusy = false, overloaded = false, easeStreak = ease)
            ceiling = next.ceiling
            ease = next.easeStreak
        }
        assertEquals(2, ceiling)
        assertTrue(mainThreadStalled(nowMs = 4_000L, lastBeatMs = 2_000L))
        assertFalse(mainThreadStalled(nowMs = 2_400L, lastBeatMs = 2_000L))
        val hot = nextLoadCeiling(8, thermalBusy = true, overloaded = false, easeStreak = 2)
        assertEquals(4, hot.ceiling)
        ThumbnailPace.loadCeiling = 4
        ThumbnailPace.syncQueueScreenVisible = true
        ThumbnailPace.appInForeground = true
        ThumbnailPace.screenInteractive = true
        try {
            assertEquals(4, ThumbnailPace.currentSlots())
            assertEquals(4, ThumbnailPace.stageCap(5))
        } finally {
            ThumbnailPace.loadCeiling = ThumbnailPace.SYNC_SCREEN
            ThumbnailPace.syncQueueScreenVisible = false
            ThumbnailPace.appInForeground = false
        }
    }

    @Test
    fun minimizedBoostWaitsForLowCpuAndDropsWhenBusyOrHot() {
        assertEquals(
            25,
            processCpuPercent(
                previousCpuMs = 1_000L,
                currentCpuMs = 3_000L,
                previousWallMs = 10_000L,
                currentWallMs = 12_000L,
                cores = 4,
            ),
        )
        var state = nextLightState(false, 20, thermalBusy = false, lowStreak = 0, cpuReadable = true)
        state = nextLightState(state.light, 20, thermalBusy = false, lowStreak = state.lowStreak, cpuReadable = true)
        assertFalse(state.light)
        state = nextLightState(state.light, 20, thermalBusy = false, lowStreak = state.lowStreak, cpuReadable = true)
        assertTrue(state.light)
        state = nextLightState(state.light, 80, thermalBusy = false, lowStreak = state.lowStreak, cpuReadable = true)
        assertTrue(state.light)
        state = nextLightState(true, 20, thermalBusy = true, lowStreak = 3, cpuReadable = true)
        assertTrue(state.light)
        state = nextLightState(false, 20, thermalBusy = true, lowStreak = 0, cpuReadable = true)
        assertFalse(state.light)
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

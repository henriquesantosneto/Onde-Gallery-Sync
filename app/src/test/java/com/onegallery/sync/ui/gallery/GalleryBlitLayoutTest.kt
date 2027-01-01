package com.onegallery.sync.ui.gallery

import android.graphics.Bitmap
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GalleryBlitLayoutTest {

    @Test
    fun headersSpanTheRowAndPhotosFillColumns() {
        val kinds = listOf("year", "a", "b", "c", "d")
        val layout = buildBlitLayout(
            count = kinds.size,
            isHeader = { kinds[it] == "year" },
            isYear = { kinds[it] == "year" },
            pathAt = { if (kinds[it] == "year") null else kinds[it] },
            titleAt = { if (kinds[it] == "year") "2024" else null },
            width = 340,
            cellMin = 100,
            gap = 4,
            padStart = 0,
            padEnd = 0,
            padTop = 0,
            padBottom = 0,
            headerHeight = 40,
            yearHeaderHeight = 50,
        )
        assertEquals(3, layout.columns)
        assertEquals(110, layout.cellSize)
        assertEquals("2024", layout.slots[0].title)
        assertEquals(50, layout.slots[0].height)
        assertEquals("a", blitPathAt(layout.slots, 10, 60))
        assertEquals("b", blitPathAt(layout.slots, 120, 60))
        assertEquals("d", blitPathAt(layout.slots, 10, 50 + 110 + 4 + 10))
        assertNull(blitPathAt(layout.slots, 10, 10))
    }

    @Test
    fun firstVisibleSkipsSlotsAboveTheScroll() {
        val layout = buildBlitLayout(
            count = 4,
            isHeader = { false },
            isYear = { false },
            pathAt = { "p$it" },
            titleAt = { null },
            width = 100,
            cellMin = 100,
            gap = 0,
            padStart = 0,
            padEnd = 0,
            padTop = 0,
            padBottom = 0,
            headerHeight = 10,
            yearHeaderHeight = 10,
        )
        assertEquals(0, blitFirstVisibleIndex(layout.slots, 0))
        assertEquals(2, blitFirstVisibleIndex(layout.slots, layout.slots[2].top + 1))
    }

    @Test
    fun fingerDownStopsCoastWithoutJumpingAndIgnoresThatTap() {
        val coast = BlitCoast()
        coast.onFlingStarted()
        assertTrue(coast.onFingerDown(eventTimeMs = 1_000L, scrollerActive = true))
        assertTrue(coast.ignoreTapAfterCoast)
        assertTrue(coast.fingerDown)
        assertFalse(coast.flinging)
        assertEquals(40, blitContentOffset(fingerDown = true, offset = 40, scrollerY = 900))

        assertFalse(coast.onFingerDown(eventTimeMs = 1_000L, scrollerActive = false))
        assertTrue(coast.ignoreTapAfterCoast)
        assertFalse(coast.onFingerDown(eventTimeMs = 1_020L, scrollerActive = false))
        assertTrue(coast.ignoreTapAfterCoast)

        coast.onFingerUp()
        assertFalse(coast.fingerDown)
        assertFalse(coast.onFingerDown(eventTimeMs = 1_400L, scrollerActive = false))
        assertFalse(coast.ignoreTapAfterCoast)
        assertEquals(900, blitContentOffset(fingerDown = false, offset = 40, scrollerY = 900))
    }

    @Test
    fun thumbTargetMatchesTheCellInsteadOfATinyPreview() {
        assertEquals(360, blitThumbTargetPx(120))
        assertEquals(480, blitThumbTargetPx(480))
        assertEquals(640, blitThumbTargetPx(1_200))
        assertEquals(Bitmap.Config.RGB_565, blitGridBitmapConfig())
    }

    @Test
    fun scrollIndexPublishesImmediatelyWhenIdleAndCoalescesWhileMoving() {
        assertTrue(
            shouldPublishBlitScrollIndex(
                scrolling = false,
                index = 4,
                lastPublished = 3,
                nowMs = 100,
                lastPublishMs = 90,
            ),
        )
        assertFalse(
            shouldPublishBlitScrollIndex(
                scrolling = true,
                index = 8,
                lastPublished = 4,
                nowMs = 120,
                lastPublishMs = 100,
            ),
        )
        assertTrue(
            shouldPublishBlitScrollIndex(
                scrolling = true,
                index = 8,
                lastPublished = 4,
                nowMs = 160,
                lastPublishMs = 100,
            ),
        )
        assertFalse(
            shouldPublishBlitScrollIndex(
                scrolling = false,
                index = 8,
                lastPublished = 8,
                nowMs = 200,
                lastPublishMs = 100,
            ),
        )
    }

    @Test
    fun pinchAbortsOnlyTheSelectionThisGestureOpened() {
        assertTrue(pinchAbortsSelectionOpenedByThisGesture(pointerCount = 2, openedSelectionThisGesture = true))
        assertFalse(pinchAbortsSelectionOpenedByThisGesture(pointerCount = 2, openedSelectionThisGesture = false))
        assertFalse(pinchAbortsSelectionOpenedByThisGesture(pointerCount = 1, openedSelectionThisGesture = true))
    }

    @Test
    fun sessionBudgetKeepsMostOfTheHeapAndLeavesRoomForTheApp() {
        assertEquals(341 * 1024 * 1024, blitSessionCacheBytes(512))
        assertEquals(48 * 1024 * 1024, blitSessionCacheBytes(128))
        assertEquals(48 * 1024 * 1024, blitSessionCacheBytes(0))
        assertEquals(384 * 1024 * 1024, blitSessionCacheBytes(900))
        assertEquals(96 * 1024 * 1024, blitSessionCacheBytes(256))
    }

    @Test
    fun scrollDecodePrefersTheVisibleWindowThenTheDirectionOfTravel() {
        val down = blitScrollDecodeIndexes(
            slotCount = 20,
            visibleFrom = 6,
            visibleTo = 8,
            scrollingDown = true,
            aheadSlots = 2,
            maxIndexes = 8,
        )
        assertEquals(listOf(6, 7, 8, 9, 10, 5, 4), down)
        val up = blitScrollDecodeIndexes(
            slotCount = 20,
            visibleFrom = 6,
            visibleTo = 8,
            scrollingDown = false,
            aheadSlots = 2,
            maxIndexes = 8,
        )
        assertEquals(listOf(6, 7, 8, 5, 4, 9, 10), up)
    }

    @Test
    fun evictionDropsTheFarthestThumbOutsideTheVisibleWindow() {
        val indexes = mapOf(
            "behind" to 0,
            "near" to 14,
            "visible" to 20,
            "far" to 100,
            "farther" to 400,
        )
        val order = blitThumbEvictOrder(indexes, anchor = 20, protectFrom = 14, protectTo = 26)
        assertEquals(listOf("farther", "far", "behind"), order)
        assertFalse(order.contains("visible"))
        assertFalse(order.contains("near"))
    }

    @Test
    fun aThumbAlreadyNearTheCellSizeIsNotDecodedAgain() {
        assertTrue(blitThumbCoversTarget(bitmapEdge = 448, targetPx = 480))
        assertTrue(blitThumbCoversTarget(bitmapEdge = 480, targetPx = 480))
        assertFalse(blitThumbCoversTarget(bitmapEdge = 360, targetPx = 480))
    }

    @Test
    fun prefetchWalksOutFromTheVisibleWindow() {
        val first = blitPrefetchScan(
            slotCount = 10,
            visibleFrom = 3,
            visibleTo = 5,
            startStep = 0,
            maxIndexes = 4,
        )
        assertEquals(listOf(3, 4, 5, 6), first.indexes)
        assertEquals(4, first.nextStep)
        assertTrue(first.more)
        val second = blitPrefetchScan(
            slotCount = 10,
            visibleFrom = 3,
            visibleTo = 5,
            startStep = first.nextStep,
            maxIndexes = 4,
        )
        assertEquals(listOf(7, 8, 9, 2), second.indexes)
        assertTrue(second.more)
        val rest = blitPrefetchScan(
            slotCount = 10,
            visibleFrom = 3,
            visibleTo = 5,
            startStep = second.nextStep,
            maxIndexes = 8,
        )
        assertEquals(listOf(1, 0), rest.indexes)
        assertFalse(rest.more)
    }

    @Test
    fun anotherPageIsRequestedWhileThereIsStillABufferBelowTheScreen() {
        assertEquals(160, GalleryGridPagination.initialLimit)
        assertTrue(GalleryGridPagination.preloadTailSlots > 0)
        assertTrue(GalleryGridPagination.preloadTailSlots < GalleryGridPagination.pageSize)
        assertFalse(GalleryGridPagination.needsAnotherPage(slotCount = 0, lastVisibleIndex = 0))
        assertFalse(
            GalleryGridPagination.needsAnotherPage(
                slotCount = GalleryGridPagination.initialLimit,
                lastVisibleIndex = 20,
            ),
        )
        assertTrue(
            GalleryGridPagination.needsAnotherPage(
                slotCount = GalleryGridPagination.initialLimit,
                lastVisibleIndex = GalleryGridPagination.initialLimit - GalleryGridPagination.preloadTailSlots,
            ),
        )
    }

    @Test
    fun reservedLibraryLayoutKeepsTheTopsOfTheMountedPrefix() {
        val prefix = buildBlitLayout(
            count = 4,
            isHeader = { false },
            isYear = { false },
            pathAt = { "p$it" },
            titleAt = { null },
            width = 100,
            cellMin = 100,
            gap = 0,
            padStart = 0,
            padEnd = 0,
            padTop = 0,
            padBottom = 0,
            headerHeight = 10,
            yearHeaderHeight = 10,
        )
        val full = buildBlitLayout(
            count = 8,
            isHeader = { false },
            isYear = { false },
            pathAt = { if (it < 4) "p$it" else null },
            titleAt = { null },
            width = 100,
            cellMin = 100,
            gap = 0,
            padStart = 0,
            padEnd = 0,
            padTop = 0,
            padBottom = 0,
            headerHeight = 10,
            yearHeaderHeight = 10,
        )
        assertEquals(prefix.slots.map { it.top }, full.slots.take(4).map { it.top })
        assertTrue(full.contentHeight > prefix.contentHeight)
        val filled = full.slots.mapIndexed { index, slot ->
            if (index < 4) slot else slot.copy(path = "p$index")
        }
        assertEquals(full.slots.map { it.top }, filled.map { it.top })
    }

    @Test
    fun scrollFractionAndEndUseTheWholeLibrary() {
        assertEquals(0f, blitLibraryScrollFraction(0, 400, atStart = true, atEnd = false))
        assertEquals(0.25f, blitLibraryScrollFraction(100, 401, atStart = false, atEnd = false))
        assertEquals(1f, blitLibraryScrollFraction(399, 400, atStart = false, atEnd = true))
        assertFalse(
            blitAtLibraryEnd(
                contentOffset = 800,
                maxScroll = 800,
                laidOutCount = 160,
                libraryCount = 400,
            ),
        )
        assertTrue(
            blitAtLibraryEnd(
                contentOffset = 2400,
                maxScroll = 2400,
                laidOutCount = 400,
                libraryCount = 400,
            ),
        )
        assertEquals(320, GalleryGridPagination.windowLimitCovering(neededPhotos = 200, currentLimit = 160))
        assertEquals(160, GalleryGridPagination.windowLimitCovering(neededPhotos = 80, currentLimit = 160))
    }

    @Test
    fun reservedFlingKeepsGoingWhenTheMaxDidNotChange() {
        assertFalse(blitFlingMaxChanged(previousMax = 2400, nextMax = 2400))
        assertTrue(blitFlingMaxChanged(previousMax = 2400, nextMax = 3200))
    }

    @Test
    fun aNewPageFillsOnlyTheSlotsThatJustEntered() {
        val slots = arrayListOf(
            BlitSlot(0, 0, 0, 100, 100, "p0", null),
            BlitSlot(1, 0, 100, 100, 100, "p1", null),
            BlitSlot(2, 0, 200, 100, 100, null, null),
            BlitSlot(3, 0, 300, 100, 100, null, null),
        )
        val firstTop = slots[0].top
        val reserved = slots[3]
        fillMountedBlitSlotPaths(
            slots = slots,
            entries = listOf(
                GalleryGridEntry.Photo(photo("p0")),
                GalleryGridEntry.Photo(photo("p1")),
                GalleryGridEntry.Photo(photo("p2")),
            ),
            previousMounted = 2,
        )
        assertEquals("p0", slots[0].path)
        assertEquals("p1", slots[1].path)
        assertEquals("p2", slots[2].path)
        assertEquals(null, slots[3].path)
        assertEquals(firstTop, slots[0].top)
        assertEquals(reserved.top, slots[3].top)
        assertTrue(slots[3] === reserved)
    }

    private fun photo(path: String) = GalleryDisplayItem(
        canonicalPath = path,
        displayName = path,
        albumName = "Camera",
        kind = com.onegallery.sync.data.local.MediaKind.IMAGE,
        cloudState = com.onegallery.sync.sync.CloudSyncState.SYNCED,
        localMediaId = 1L,
        oneDriveItemId = null,
        pendingDeleteTarget = com.onegallery.sync.sync.PendingDeleteTarget.NONE,
        localUri = null,
        cachedOriginal = null,
        cachedPlaceholderThumb = null,
        sortTimestamp = 1L,
    )
}

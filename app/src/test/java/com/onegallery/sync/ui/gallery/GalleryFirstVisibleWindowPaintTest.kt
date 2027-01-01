package com.onegallery.sync.ui.gallery

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GalleryFirstVisibleWindowPaintTest {

    @Test
    fun waitsUntilHeightReservedAndVisibleThumbsInMemory() {
        assertFalse(
            blitFirstVisibleWindowPainted(
                width = 1080,
                height = 1600,
                libraryCount = 400,
                slotCount = 0,
                visiblePhotoCount = 0,
                visiblePhotosMounted = false,
                visibleThumbsInMemory = false,
                visibleDecodeSettled = false,
            ),
        )
        assertFalse(
            blitFirstVisibleWindowPainted(
                width = 1080,
                height = 1600,
                libraryCount = 400,
                slotCount = 400,
                visiblePhotoCount = 12,
                visiblePhotosMounted = true,
                visibleThumbsInMemory = false,
                visibleDecodeSettled = false,
            ),
        )
        assertTrue(
            blitFirstVisibleWindowPainted(
                width = 1080,
                height = 1600,
                libraryCount = 400,
                slotCount = 400,
                visiblePhotoCount = 12,
                visiblePhotosMounted = true,
                visibleThumbsInMemory = true,
                visibleDecodeSettled = false,
            ),
        )
    }

    @Test
    fun doesNotWaitForWholeLibraryOrUnmountedRest() {
        assertTrue(
            blitFirstVisibleWindowPainted(
                width = 1080,
                height = 1600,
                libraryCount = 8_000,
                slotCount = 8_000,
                visiblePhotoCount = 16,
                visiblePhotosMounted = true,
                visibleThumbsInMemory = true,
                visibleDecodeSettled = false,
            ),
        )
    }

    @Test
    fun settledDecodeWithoutThumbStillCountsAsPaintedWindow() {
        assertTrue(
            blitFirstVisibleWindowPainted(
                width = 1080,
                height = 1600,
                libraryCount = 40,
                slotCount = 40,
                visiblePhotoCount = 8,
                visiblePhotosMounted = true,
                visibleThumbsInMemory = false,
                visibleDecodeSettled = true,
            ),
        )
    }
}

package com.onegallery.sync.sync

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GalleryStartupAutoSyncDeferTest {

    @Test
    fun openGalleryWaitsUntilFirstWindowPainted() {
        assertTrue(
            galleryStartupHoldsAutoSync(
                deferUntilUsable = true,
                markedUsable = false,
                galleryUiStarted = true,
                appInForeground = true,
                processVisibleToUser = true,
            ),
        )
    }

    @Test
    fun paintedWindowReleasesHold() {
        assertFalse(
            galleryStartupHoldsAutoSync(
                deferUntilUsable = false,
                markedUsable = true,
                galleryUiStarted = true,
                appInForeground = true,
                processVisibleToUser = true,
            ),
        )
    }

    @Test
    fun workManagerWithoutGalleryUiDoesNotWaitForPaint() {
        assertFalse(
            galleryStartupHoldsAutoSync(
                deferUntilUsable = true,
                markedUsable = false,
                galleryUiStarted = false,
                appInForeground = false,
                processVisibleToUser = false,
            ),
        )
    }
}

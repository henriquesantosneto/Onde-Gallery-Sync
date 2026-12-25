package com.onegallery.sync.sync

import org.junit.Assert.assertEquals
import org.junit.Test

class GalleryThumbnailEncodePolicyTest {

    @Test
    fun gridSampleKeepsA1280ThumbNearTheCell() {
        assertEquals(2, CloudThumbnailSample.forSide(1280, 960))
        assertEquals(1, CloudThumbnailSample.forSide(512, 400))
        assertEquals(512, GalleryThumbnailEncodePolicy.GRID_MAX_SIDE_PX)
        assertEquals(1280, GalleryThumbnailEncodePolicy.FULL_MAX_SIDE_PX)
    }
}

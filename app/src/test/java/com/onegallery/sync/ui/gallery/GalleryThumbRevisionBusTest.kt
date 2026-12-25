package com.onegallery.sync.ui.gallery

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class GalleryThumbRevisionBusTest {

    @Test
    fun drainReturnsCommittedPathsOnce() {
        GalleryThumbRevisionBus.drainCommittedPaths()
        GalleryThumbRevisionBus.onThumbnailCommitted("a.jpg")
        GalleryThumbRevisionBus.onThumbnailCommitted("b.jpg")
        val first = GalleryThumbRevisionBus.drainCommittedPaths()
        assertEquals(setOf("a.jpg", "b.jpg"), first)
        assertTrue(GalleryThumbRevisionBus.drainCommittedPaths().isEmpty())
        assertEquals(1, GalleryThumbRevisionBus.revisionFor("a.jpg"))
    }
}

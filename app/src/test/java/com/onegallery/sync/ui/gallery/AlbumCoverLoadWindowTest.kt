package com.onegallery.sync.ui.gallery

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AlbumCoverLoadWindowTest {
    @Test
    fun window_coversVisibleAlbumsAndAShortSlackBelow() {
        assertEquals(6, AlbumCoverLoadWindow.preloadBelow)
        assertTrue(AlbumCoverLoadWindow.preloadBelow > 0)
        assertTrue(AlbumCoverLoadWindow.preloadBelow < 48)
        assertEquals(0..10, AlbumCoverLoadWindow.indices(0, 4, 40))
        assertEquals(10..21, AlbumCoverLoadWindow.indices(10, 15, 40))
        assertEquals(34..39, AlbumCoverLoadWindow.indices(34, 39, 40))
        assertEquals(IntRange.EMPTY, AlbumCoverLoadWindow.indices(-1, -1, 40))
        assertEquals(IntRange.EMPTY, AlbumCoverLoadWindow.indices(0, 0, 0))
    }
}

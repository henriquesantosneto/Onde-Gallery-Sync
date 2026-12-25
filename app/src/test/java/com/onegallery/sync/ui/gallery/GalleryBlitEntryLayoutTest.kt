package com.onegallery.sync.ui.gallery

import com.onegallery.sync.data.local.MediaKind
import com.onegallery.sync.sync.CloudSyncState
import com.onegallery.sync.sync.PendingDeleteTarget
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GalleryBlitEntryLayoutTest {

    @Test
    fun samePathsKeepTheLayoutWhenOnlyTheThumbChanges() {
        val header = GalleryGridEntry.Header(
            GalleryTimelineHeader(id = "d1", title = "Hoje", kind = TimelineHeaderKind.DAY),
        )
        val before = listOf(header, GalleryGridEntry.Photo(photo("a.jpg", thumb = "old.jpg")))
        val after = listOf(header, GalleryGridEntry.Photo(photo("a.jpg", thumb = "new.jpg")))
        assertTrue(sameBlitEntryLayout(before, after))
    }

    @Test
    fun aNewPhotoBreaksTheLayout() {
        val before = listOf(GalleryGridEntry.Photo(photo("a.jpg")))
        val after = listOf(
            GalleryGridEntry.Photo(photo("a.jpg")),
            GalleryGridEntry.Photo(photo("b.jpg")),
        )
        assertFalse(sameBlitEntryLayout(before, after))
    }

    private fun photo(path: String, thumb: String? = null) = GalleryDisplayItem(
        canonicalPath = path,
        displayName = path,
        albumName = "Camera",
        kind = MediaKind.IMAGE,
        cloudState = CloudSyncState.SYNCED,
        localMediaId = 1L,
        oneDriveItemId = null,
        pendingDeleteTarget = PendingDeleteTarget.NONE,
        localUri = null,
        cachedOriginal = null,
        cachedPlaceholderThumb = thumb?.let { java.io.File(it) },
        sortTimestamp = 1L,
    )
}

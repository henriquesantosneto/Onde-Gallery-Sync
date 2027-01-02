package com.onegallery.sync.ui.gallery

import android.net.Uri
import com.onegallery.sync.TestApplication
import com.onegallery.sync.data.local.MediaKind
import com.onegallery.sync.sync.CloudSyncState
import com.onegallery.sync.sync.PendingDeleteTarget
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = TestApplication::class)
class GalleryGridReturnStateTest {

    @Test
    fun photosScopeIsSeparateFromAlbumBrowse() {
        assertEquals("photos", galleryGridScopeKey(false, null, null))
        assertEquals("album:Camera", galleryGridScopeKey(true, "Camera", null))
        assertEquals("place:rio", galleryGridScopeKey(true, null, "rio"))
    }

    @Test
    fun albumAndPlaceOpenAtStart() {
        assertTrue(galleryGridRestoresScroll("photos"))
        assertTrue(!galleryGridRestoresScroll("album:Camera"))
        assertTrue(!galleryGridRestoresScroll("place:rio"))
        assertTrue(!galleryGridRestoresScroll("browse"))
    }

    @Test
    fun savedEntriesReturnWhenSortMatchesAndPhotosRemain() {
        val hold = hold(photo("a"), photo("b"))
        val reused = galleryGridEntriesReusable(
            hold = hold,
            scopeKey = "photos",
            sort = GallerySortOrder.DATE_NEWEST,
            grouping = TimelineGrouping.RELAXED,
            dateTimeline = true,
            browsePaths = setOf("a", "b", "c"),
        )
        assertEquals(hold.entries, reused)
    }

    @Test
    fun savedEntriesDropWhenAPhotoLeftTheGrid() {
        val reused = galleryGridEntriesReusable(
            hold = hold(photo("a"), photo("gone")),
            scopeKey = "photos",
            sort = GallerySortOrder.DATE_NEWEST,
            grouping = TimelineGrouping.RELAXED,
            dateTimeline = true,
            browsePaths = setOf("a"),
        )
        assertTrue(reused.isEmpty())
    }

    @Test
    fun savedEntriesDropWhenSortChanged() {
        val reused = galleryGridEntriesReusable(
            hold = hold(photo("a")),
            scopeKey = "photos",
            sort = GallerySortOrder.DATE_OLDEST,
            grouping = TimelineGrouping.RELAXED,
            dateTimeline = true,
            browsePaths = setOf("a"),
        )
        assertTrue(reused.isEmpty())
    }

    private fun hold(vararg photos: GalleryGridEntry.Photo) = GalleryGridEntriesHold(
        scopeKey = "photos",
        sort = GallerySortOrder.DATE_NEWEST,
        grouping = TimelineGrouping.RELAXED,
        dateTimeline = true,
        entries = photos.toList(),
    )

    private fun photo(path: String) = GalleryGridEntry.Photo(
        GalleryDisplayItem(
            canonicalPath = path,
            displayName = "f.jpg",
            albumName = "Camera",
            kind = MediaKind.IMAGE,
            cloudState = CloudSyncState.SYNCED,
            localMediaId = 1L,
            oneDriveItemId = null,
            pendingDeleteTarget = PendingDeleteTarget.NONE,
            localUri = Uri.parse("content://media/external/images/1"),
            cachedOriginal = null,
            sortTimestamp = 1L,
        ),
    )
}

package com.onegallery.sync.ui.gallery

import com.onegallery.sync.TestApplication
import com.onegallery.sync.data.local.MediaKind
import com.onegallery.sync.sync.CloudSyncState
import org.junit.Assert.assertEquals
import com.onegallery.sync.sync.PendingDeleteTarget
import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = TestApplication::class)
class GalleryGridFrameTest {

    @Test
    fun identicalRowsStayOnThePublishedFrame() {
        val frame = frame(listOf(photo("a.jpg", null)))
        assertTrue(samePhotoGridFrame(frame, frame(listOf(photo("a.jpg", null)))))
    }

    @Test
    fun aNewThumbnailIsOneFrameChange() {
        val current = frame(listOf(photo("a.jpg", null)))
        val next = frame(listOf(photo("a.jpg", File("/cache/a.jpg"))))
        assertFalse(samePhotoGridFrame(current, next))
    }

    @Test
    fun gridBadgeUsesTheItemWithoutAskingMediaStore() {
        val synced = photo("a.jpg", null).copy(
            oneDriveItemId = "remote",
            cloudState = CloudSyncState.SYNCED,
            localMediaId = 7L,
        )
        val cloud = photo("b.jpg", null).copy(
            oneDriveItemId = "remote",
            cloudState = CloudSyncState.CLOUD_ONLY,
            localMediaId = null,
            localUri = null,
        )
        val local = photo("c.jpg", null).copy(cloudState = CloudSyncState.LOCAL_ONLY)
        assertEquals(CloudSyncState.SYNCED, galleryGridCloudBadge(synced))
        assertEquals(CloudSyncState.CLOUD_ONLY, galleryGridCloudBadge(cloud))
        assertEquals(CloudSyncState.LOCAL_ONLY, galleryGridCloudBadge(local))
        val syncedWithoutLocalFile = photo("d.jpg", null).copy(
            oneDriveItemId = "remote",
            cloudState = CloudSyncState.SYNCED,
            localMediaId = null,
            localUri = null,
        )
        assertEquals(CloudSyncState.SYNCED, galleryGridCloudBadge(syncedWithoutLocalFile))
        assertEquals(
            CloudSyncState.SYNCED,
            mergeGalleryGridBadge(CloudSyncState.SYNCED, CloudSyncState.CLOUD_ONLY),
        )
    }

    @Test
    fun localOnlyGalleryShowsThePhoneEvenWhenTheIndexStillHasACloudId() {
        val stillLinked = photo("a.jpg", null).copy(
            oneDriveItemId = "remote",
            cloudState = CloudSyncState.SYNCED,
            localMediaId = 7L,
        )
        assertEquals(
            CloudSyncState.LOCAL_ONLY,
            galleryGridCloudBadge(stillLinked, deviceLibraryOnly = true),
        )
        assertEquals(
            CloudSyncState.LOCAL_ONLY,
            mergeGalleryGridBadge(CloudSyncState.LOCAL_ONLY, CloudSyncState.SYNCED),
        )
        val phoneOnly = photo("b.jpg", null).copy(
            oneDriveItemId = "stale",
            cloudState = CloudSyncState.LOCAL_ONLY,
            localMediaId = 3L,
        )
        assertEquals(CloudSyncState.LOCAL_ONLY, galleryGridCloudBadge(phoneOnly))
        val onDeviceBeforeCloud = photo("f.jpg", null).copy(
            oneDriveItemId = null,
            cloudState = CloudSyncState.SYNCED,
            localMediaId = 5L,
        )
        assertEquals(CloudSyncState.LOCAL_ONLY, galleryGridCloudBadge(onDeviceBeforeCloud))
        val linkedAwaitingCross = photo("g.jpg", null).copy(
            oneDriveItemId = "remote",
            cloudState = CloudSyncState.PENDING_UPLOAD,
            localMediaId = 6L,
        )
        assertEquals(CloudSyncState.LOCAL_ONLY, galleryGridCloudBadge(linkedAwaitingCross))
    }

    @Test
    fun recalledOriginalTurnsTheAlbumGridBadgeToSynced() {
        val cloud = photo("a.jpg", null).copy(
            oneDriveItemId = "remote",
            cloudState = CloudSyncState.CLOUD_ONLY,
            localMediaId = null,
            localUri = null,
        )
        val frame = frame(listOf(cloud))
        val patched = frame.applyingRecalledOriginals(mapOf("a.jpg" to "/cache/a.jpg"))
        val item = patched.items.single()
        assertEquals(CloudSyncState.SYNCED, item.cloudState)
        assertEquals("/cache/a.jpg", item.cachedOriginal?.path)
        assertFalse(item.localReleasedForSpace)
        assertEquals(CloudSyncState.SYNCED, galleryGridCloudBadge(item))
        assertFalse(samePhotoGridFrame(frame, patched))
        val again = patched.applyingRecalledOriginals(mapOf("a.jpg" to "/cache/a.jpg"))
        assertTrue(samePhotoGridFrame(patched, again))
        val released = frame(listOf(cloud.copy(localReleasedForSpace = true)))
            .applyingRecalledOriginals(mapOf("a.jpg" to "/cache/a.jpg"))
        assertTrue(released.items.single().localReleasedForSpace)
        assertEquals(CloudSyncState.CLOUD_ONLY, released.items.single().cloudState)
    }

    @Test
    fun syncStatusChangePublishesANewGridFrame() {
        val current = frame(listOf(photo("a.jpg", null)))
        val synced = frame(
            listOf(
                photo("a.jpg", null).copy(
                    cloudState = CloudSyncState.SYNCED,
                    oneDriveItemId = "remote",
                ),
            ),
        )
        assertFalse(samePhotoGridFrame(current, synced))
    }

    @Test
    fun removingAPhotoPublishesImmediately() {
        val current = frame(listOf(photo("a.jpg", null), photo("b.jpg", null)))
        val next = frame(listOf(photo("b.jpg", null)))
        assertEquals(setOf("a.jpg"), next.removedPhotoPaths(current))
        assertTrue(next.replacesPhotoGridImmediately(current))
        val stripped = current.withoutPaths(setOf("a.jpg"))
        assertEquals(listOf("b.jpg"), stripped.libraryItems.map { it.canonicalPath })
        val pending = photo("a.jpg", null).copy(
            pendingDeleteTarget = com.onegallery.sync.sync.PendingDeleteTarget.BOTH,
            localUri = android.net.Uri.parse("content://media/1"),
            localMediaId = 1L,
        )
        assertFalse(pending.belongsOnBrowseGridWithoutDisk())
    }

    @Test
    fun mountedWindowIsAPrefixOfTheLibraryEntries() {
        val library = (0 until 5).map { index ->
            GalleryGridEntry.Photo(photo("p$index.jpg", null))
        }
        val mounted = GalleryGridPagination.takeMountedGridEntries(library, photoLimit = 2)
        assertEquals(listOf("p0.jpg", "p1.jpg"), mounted.map { (it as GalleryGridEntry.Photo).item.canonicalPath })
        assertEquals(3, GalleryGridPagination.photosNeededToMountEntryIndex(library, entryIndex = 2))
        assertEquals(library, GalleryGridPagination.takeMountedGridEntries(library, photoLimit = 5))
    }

    @Test
    fun sortAndAlbumFilterSwapImmediately() {
        val current = frame(listOf(photo("a.jpg", null)))
        val resorted = current.copy(sortOrder = GallerySortOrder.DATE_OLDEST)
        val filtered = current.copy(albumFilter = "Camera")
        assertTrue(resorted.replacesPhotoGridImmediately(current))
        assertTrue(filtered.replacesPhotoGridImmediately(current))
        assertFalse(current.replacesPhotoGridImmediately(current))
    }

    private fun frame(items: List<GalleryDisplayItem>) = GalleryGridPublication(
        libraryItems = items,
        items = items,
    )

    private fun photo(path: String, thumb: File?) = GalleryDisplayItem(
        canonicalPath = path,
        displayName = path,
        albumName = "Camera",
        kind = MediaKind.IMAGE,
        cloudState = CloudSyncState.LOCAL_ONLY,
        localMediaId = 1L,
        oneDriveItemId = null,
        pendingDeleteTarget = PendingDeleteTarget.NONE,
        localUri = null,
        cachedOriginal = null,
        cachedPlaceholderThumb = thumb,
        sortTimestamp = 1L,
    )
}

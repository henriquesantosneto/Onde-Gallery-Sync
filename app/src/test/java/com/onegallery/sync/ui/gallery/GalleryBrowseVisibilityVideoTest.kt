package com.onegallery.sync.ui.gallery

import android.net.Uri
import com.onegallery.sync.data.local.MediaCacheRepository
import com.onegallery.sync.data.local.MediaKind
import com.onegallery.sync.sync.CloudSyncState
import com.onegallery.sync.sync.PendingDeleteTarget
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = com.onegallery.sync.TestApplication::class)
class GalleryBrowseVisibilityVideoTest {

    private lateinit var repo: MediaCacheRepository

    @Before
    fun setUp() {
        repo = MediaCacheRepository(org.robolectric.RuntimeEnvironment.getApplication())
    }

    @Test
    fun cloudOnlyVideo_neverCountsAsLocalBrowseThumb() {
        val item = GalleryDisplayItem(
            canonicalPath = "v.mp4",
            displayName = "v.mp4",
            albumName = "A",
            kind = MediaKind.VIDEO,
            cloudState = CloudSyncState.CLOUD_ONLY,
            localMediaId = null,
            oneDriveItemId = "remote",
            pendingDeleteTarget = PendingDeleteTarget.NONE,
            localUri = null,
            cachedOriginal = null,
            sortTimestamp = 1L,
        )
        assertFalse(item.videoCountsAsLocalBrowseThumb())
    }

    @Test
    fun syncedCloudPhoto_staleUriWithoutLocalCopy_notBrowsableAsLocal() {
        val item = GalleryDisplayItem(
            canonicalPath = "p.jpg",
            displayName = "p.jpg",
            albumName = "A",
            kind = MediaKind.IMAGE,
            cloudState = CloudSyncState.SYNCED,
            localMediaId = 99L,
            oneDriveItemId = "remote",
            pendingDeleteTarget = PendingDeleteTarget.NONE,
            localUri = Uri.parse("content://media/external/images/media/99"),
            cachedOriginal = null,
            sortTimestamp = 1L,
        )
        assertFalse(item.imageCountsAsLocalBrowseThumb())
    }

    @Test
    fun syncedCloudVideo_staleUriWithoutLocalCopy_notBrowsableAsLocal() {
        val item = GalleryDisplayItem(
            canonicalPath = "v.mp4",
            displayName = "v.mp4",
            albumName = "A",
            kind = MediaKind.VIDEO,
            cloudState = CloudSyncState.SYNCED,
            localMediaId = 99L,
            oneDriveItemId = "remote",
            pendingDeleteTarget = PendingDeleteTarget.NONE,
            localUri = Uri.parse("content://media/external/video/99"),
            cachedOriginal = null,
            sortTimestamp = 1L,
        )
        assertFalse(item.videoCountsAsLocalBrowseThumb())
    }

    @Test
    fun cloudOnlyImage_needsRecall_notLocalBrowseThumb() {
        val item = GalleryDisplayItem(
            canonicalPath = "p.jpg",
            displayName = "p.jpg",
            albumName = "A",
            kind = MediaKind.IMAGE,
            cloudState = CloudSyncState.CLOUD_ONLY,
            localMediaId = null,
            oneDriveItemId = "remote",
            pendingDeleteTarget = PendingDeleteTarget.NONE,
            localUri = null,
            cachedOriginal = null,
            sortTimestamp = 1L,
        )
        assertFalse(item.imageCountsAsLocalBrowseThumb())
    }

    @Test
    fun localOnlyVideo_withUri_countsAsLocalBrowseThumb() {
        val item = GalleryDisplayItem(
            canonicalPath = "v.mp4",
            displayName = "v.mp4",
            albumName = "A",
            kind = MediaKind.VIDEO,
            cloudState = CloudSyncState.LOCAL_ONLY,
            localMediaId = 1L,
            oneDriveItemId = null,
            pendingDeleteTarget = PendingDeleteTarget.NONE,
            localUri = Uri.parse("content://media/external/video/1"),
            cachedOriginal = null,
            sortTimestamp = 1L,
        )
        assertTrue(item.videoCountsAsLocalBrowseThumb())
    }

    @Test
    fun localOnlyPhoto_withUri_entersGridFromMediaStore() {
        val item = GalleryDisplayItem(
            canonicalPath = "p.jpg",
            displayName = "p.jpg",
            albumName = "A",
            kind = MediaKind.IMAGE,
            cloudState = CloudSyncState.LOCAL_ONLY,
            localMediaId = 2L,
            oneDriveItemId = null,
            pendingDeleteTarget = PendingDeleteTarget.NONE,
            localUri = Uri.parse("content://media/external/images/2"),
            cachedOriginal = null,
            sortTimestamp = 1L,
        )
        assertTrue(item.isLocalPhotoOnDevice())
        assertTrue(item.canBrowseFromMediaStore())
        assertTrue(item.hasBrowsableThumbnail(repo))
        assertTrue(recomputeShowInBrowseGrid(item))
        assertEquals(listOf("p.jpg"), filterVisibleForGalleryBrowse(listOf(item), repo).map { it.canonicalPath })
    }

    @Test
    fun syncedCloudVideo_withLocalCopy_noPoster_staysOutUntilJpeg() {
        val item = GalleryDisplayItem(
            canonicalPath = "v.mp4",
            displayName = "v.mp4",
            albumName = "A",
            kind = MediaKind.VIDEO,
            cloudState = CloudSyncState.SYNCED,
            localMediaId = 99L,
            oneDriveItemId = "remote",
            pendingDeleteTarget = PendingDeleteTarget.NONE,
            localUri = Uri.parse("content://media/external/video/99"),
            cachedOriginal = java.io.File("/tmp/v.mp4"),
            sortTimestamp = 1L,
        )
        assertFalse(item.videoCountsAsLocalBrowseThumb())
        assertTrue(item.hasLocalVideoCoverOnDevice())
        assertTrue(item.canBrowseFromMediaStore())
        assertTrue(item.hasBrowsableThumbnail(repo))
        assertTrue(recomputeShowInBrowseGrid(item))
    }

    @Test
    fun cloudOnlyVideo_withoutPoster_notBrowsableUntilSync() {
        val item = GalleryDisplayItem(
            canonicalPath = "v.mp4",
            displayName = "v.mp4",
            albumName = "A",
            kind = MediaKind.VIDEO,
            cloudState = CloudSyncState.CLOUD_ONLY,
            localMediaId = null,
            oneDriveItemId = "remote",
            pendingDeleteTarget = PendingDeleteTarget.NONE,
            localUri = null,
            cachedOriginal = null,
            sortTimestamp = 1L,
            showInBrowseGrid = true,
        )
        assertFalse(item.hasBrowsableThumbnail(repo))
        assertFalse(recomputeShowInBrowseGrid(item))
    }

    @Test
    fun cloudOnlyVideo_missingThumbnailIcon_staysOnTheGrid() {
        val item = GalleryDisplayItem(
            canonicalPath = "v.mp4",
            displayName = "v.mp4",
            albumName = "A",
            kind = MediaKind.VIDEO,
            cloudState = CloudSyncState.CLOUD_ONLY,
            localMediaId = null,
            oneDriveItemId = "remote",
            pendingDeleteTarget = PendingDeleteTarget.NONE,
            localUri = null,
            cachedOriginal = null,
            sortTimestamp = 1L,
            showInBrowseGrid = true,
            missingThumbnail = true,
        )
        assertTrue(item.appearsInOneDriveGalleryBrowse(repo))
        assertTrue(recomputeShowInBrowseGrid(item))
        assertTrue(item.belongsOnBrowseGridWithoutDisk())
    }
}

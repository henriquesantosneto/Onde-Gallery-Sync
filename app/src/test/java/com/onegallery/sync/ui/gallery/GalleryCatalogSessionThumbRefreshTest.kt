package com.onegallery.sync.ui.gallery

import com.onegallery.sync.data.local.MediaCacheRepository
import com.onegallery.sync.data.local.MediaKind
import com.onegallery.sync.sync.CloudSyncState
import com.onegallery.sync.sync.PendingDeleteTarget
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = com.onegallery.sync.TestApplication::class)
class GalleryCatalogSessionThumbRefreshTest {

    private lateinit var repo: MediaCacheRepository

    @Before
    fun setUp() {
        repo = MediaCacheRepository(RuntimeEnvironment.getApplication())
        repo.clearAll()
    }

    @Test
    fun changedPathEntersTheGridWithoutRebuildingUnrelatedItems() {
        val ready = photo("ready.jpg", thumb = commit("ready.jpg"))
        val waiting = photo("waiting.jpg", thumb = null)
        val session = GalleryCatalogSession()
        session.publish(
            GalleryCatalogSession.SnapshotBundle(
                catalogItems = listOf(ready, waiting),
                visibleItems = listOf(ready),
                userAlbums = emptyList(),
                fingerprint = GalleryCatalogFingerprint.fromDisplayPaths(listOf("ready.jpg", "waiting.jpg")),
                localRevision = 1L,
            ),
        )
        commit("waiting.jpg")
        val next = session.refreshThumbnailFlags(
            repo,
            onlyItemsWithThumbnail = true,
            changedPaths = setOf("waiting.jpg"),
        )
        assertEquals(listOf("ready.jpg", "waiting.jpg"), next!!.visibleItems.map { it.canonicalPath })
        assertTrue(next.visibleItems.all { it.cachedPlaceholderThumb?.isFile == true })
    }

    @Test
    fun wipedThumbsClearTheVisibleGrid() {
        val ready = photo("ready.jpg", thumb = commit("ready.jpg"))
        val session = GalleryCatalogSession()
        session.publish(
            GalleryCatalogSession.SnapshotBundle(
                catalogItems = listOf(ready),
                visibleItems = listOf(ready),
                userAlbums = emptyList(),
                fingerprint = GalleryCatalogFingerprint.fromDisplayPaths(listOf("ready.jpg")),
                localRevision = 1L,
            ),
        )
        repo.clearAll()
        val next = session.refreshThumbnailFlags(repo, onlyItemsWithThumbnail = true)
        assertTrue(next!!.visibleItems.isEmpty())
    }

    private fun commit(path: String): java.io.File {
        val staging = repo.thumbStagingFile(path)
        galleryTestJpeg().copyTo(staging, overwrite = true)
        return repo.commitThumbnail(staging, path)!!
    }

    private fun photo(path: String, thumb: java.io.File?) = GalleryDisplayItem(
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
        cachedPlaceholderThumb = thumb,
        sortTimestamp = 1L,
        showInBrowseGrid = thumb != null,
    )
}

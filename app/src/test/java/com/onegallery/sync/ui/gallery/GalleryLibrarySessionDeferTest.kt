package com.onegallery.sync.ui.gallery

import com.onegallery.sync.data.local.db.SyncMetadataEntity
import com.onegallery.sync.data.local.db.UserAlbumEntity
import com.onegallery.sync.sync.CloudSyncState
import com.onegallery.sync.sync.PendingDeleteTarget
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GalleryLibrarySessionDeferTest {

    @Test
    fun defersSynchronizedRebuildForLargeLibrariesWithSessionVisibleRows() {
        val metadata = List(GalleryLargeLibrary.REBUILD_DEFER_ROW_COUNT + 1) { index ->
            stubRow("path/$index.jpg")
        }
        val visible = listOf(stubDisplayItem("path/1.jpg"))
        val resolved = GalleryLibrarySession.ResolvedCatalog(
            bundle = GalleryCatalogSession.SnapshotBundle(
                catalogItems = visible,
                visibleItems = visible,
                userAlbums = emptyList(),
                fingerprint = GalleryLibrarySession.fingerprintOf(metadata),
                localRevision = 0L,
            ),
            source = GalleryLibrarySession.ResolvedCatalog.Source.SESSION_CACHE,
        )
        assertTrue(
            GalleryLibrarySession.shouldDeferSynchronizedFullRebuild(metadata, resolved),
        )
    }

    @Test
    fun catalogWithoutVisibleRowsDoesNotDeferRebuild() {
        val metadata = List(GalleryLargeLibrary.REBUILD_DEFER_ROW_COUNT + 1) { index ->
            stubRow("path/$index.jpg")
        }
        val catalogOnly = listOf(stubDisplayItem("path/1.jpg").copy(showInBrowseGrid = false))
        val resolved = GalleryLibrarySession.ResolvedCatalog(
            bundle = GalleryCatalogSession.SnapshotBundle(
                catalogItems = catalogOnly,
                visibleItems = emptyList(),
                userAlbums = emptyList(),
                fingerprint = GalleryLibrarySession.fingerprintOf(metadata),
                localRevision = 0L,
            ),
            source = GalleryLibrarySession.ResolvedCatalog.Source.SESSION_CACHE,
        )
        assertFalse(
            GalleryLibrarySession.shouldDeferSynchronizedFullRebuild(metadata, resolved),
        )
    }

    @Test
    fun previewSmallerThanSavedCatalogKeepsCloudRowsOnScreen() {
        assertTrue(
            GalleryLibrarySession.shouldKeepSessionUntilFullIndex(
                metadataSize = 1_500,
                sessionRowCount = 40_000,
                sessionCatalogSize = 8_000,
            ),
        )
        assertFalse(
            GalleryLibrarySession.shouldKeepSessionUntilFullIndex(
                metadataSize = 40_000,
                sessionRowCount = 40_000,
                sessionCatalogSize = 8_000,
            ),
        )
    }

    @Test
    fun smallLibrariesStillRebuildSynchronouslyWhenIncomplete() {
        val metadata = List(100) { index -> stubRow("p/$index.jpg") }
        val visible = listOf(stubDisplayItem("p/1.jpg"))
        val resolved = GalleryLibrarySession.ResolvedCatalog(
            bundle = GalleryCatalogSession.SnapshotBundle(
                catalogItems = visible,
                visibleItems = visible,
                userAlbums = emptyList(),
                fingerprint = GalleryLibrarySession.fingerprintOf(metadata),
                localRevision = 0L,
            ),
            source = GalleryLibrarySession.ResolvedCatalog.Source.SESSION_CACHE,
        )
        assertFalse(
            GalleryLibrarySession.shouldDeferSynchronizedFullRebuild(metadata, resolved),
        )
    }

    private fun stubRow(path: String): SyncMetadataEntity =
        SyncMetadataEntity(
            canonicalPath = path,
            displayName = path.substringAfterLast('/'),
            albumName = "A",
            localMediaId = 1L,
            localContentUri = null,
            oneDriveItemId = "id",
            localModifiedAt = 1L,
            remoteModifiedAt = 1L,
            cloudState = CloudSyncState.SYNCED,
            cachedFilePath = null,
            pendingDeleteTarget = PendingDeleteTarget.NONE,
            lastError = null,
            localReleasedForSpace = false,
        )

    private fun stubDisplayItem(path: String): GalleryDisplayItem =
        GalleryDisplayItem(
            canonicalPath = path,
            displayName = "x.jpg",
            albumName = "A",
            kind = com.onegallery.sync.data.local.MediaKind.IMAGE,
            cloudState = CloudSyncState.SYNCED,
            localMediaId = 1L,
            oneDriveItemId = "id",
            pendingDeleteTarget = PendingDeleteTarget.NONE,
            localUri = null,
            cachedOriginal = null,
            cachedPlaceholderThumb = null,
            sortTimestamp = 0L,
            localReleasedForSpace = false,
            showInBrowseGrid = true,
        )
}
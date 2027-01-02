package com.onegallery.sync.ui.gallery

import android.net.Uri
import com.onegallery.sync.TestApplication
import com.onegallery.sync.data.local.MediaKind
import com.onegallery.sync.sync.CloudSyncState
import com.onegallery.sync.sync.PendingDeleteTarget
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = TestApplication::class)
class GallerySessionCatalogSpillTest {

    @Test
    fun format5RoundTripKeepsChecksumsAndItem() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        GallerySessionCatalogSpill.clear(context)
        val thumb = File(context.cacheDir, "spill-thumb.jpg").apply { writeBytes(byteArrayOf(1, 2, 3, 4)) }
        val item = GalleryDisplayItem(
            canonicalPath = "/storage/a.jpg",
            displayName = "a.jpg",
            albumName = "Camera",
            kind = MediaKind.IMAGE,
            cloudState = CloudSyncState.SYNCED,
            localMediaId = 7L,
            oneDriveItemId = null,
            pendingDeleteTarget = PendingDeleteTarget.NONE,
            localUri = Uri.parse("content://media/external/images/7"),
            cachedOriginal = null,
            cachedPlaceholderThumb = thumb,
            sortTimestamp = 10L,
            latitude = -23.5,
            longitude = -46.6,
            locationLabel = "São Paulo",
        )
        val fingerprint = GalleryCatalogFingerprint(
            rowCount = 1,
            pathChecksum = 42L,
            maxModifiedSeconds = 9L,
            locationChecksum = 77L,
        )
        GallerySessionCatalogSpill.save(
            context,
            GalleryCatalogSession.SnapshotBundle(
                catalogItems = listOf(item),
                visibleItems = listOf(item),
                userAlbums = emptyList(),
                fingerprint = fingerprint,
                localRevision = 3L,
            ),
        )
        val cache = GalleryProcessCatalogCache()
        GallerySessionCatalogSpill.hydrateProcessCache(context, cache)
        val restored = cache.peek()
        assertNotNull(restored)
        assertEquals(42L, restored!!.fingerprint.pathChecksum)
        assertEquals(77L, restored.fingerprint.locationChecksum)
        assertEquals("/storage/a.jpg", restored.visibleItems.single().canonicalPath)
        assertTrue(thumb.delete())
    }

    @Test
    fun unreadableSpillIsNotDeleted() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        GallerySessionCatalogSpill.clear(context)
        val file = File(context.filesDir, "gallery_session_v1.gz")
        file.writeBytes(byteArrayOf(1, 2, 3, 4))
        val cache = GalleryProcessCatalogCache()
        GallerySessionCatalogSpill.hydrateProcessCache(context, cache)
        assertTrue(file.isFile)
        assertEquals(null, cache.peek())
    }
}

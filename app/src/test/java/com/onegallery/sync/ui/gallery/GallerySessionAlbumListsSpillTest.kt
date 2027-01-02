package com.onegallery.sync.ui.gallery

import com.onegallery.sync.TestApplication
import com.onegallery.sync.data.local.MediaAlbum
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
class GallerySessionAlbumListsSpillTest {

    @Test
    fun format4RoundTripKeepsLocationChecksumAndPlaceList() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        GallerySessionAlbumListsSpill.clear(context)
        val cover = File(context.cacheDir, "album-cover.jpg").apply { writeBytes(ByteArray(160) { 7 }) }
        val fingerprint = GalleryCatalogFingerprint(
            rowCount = 4,
            pathChecksum = 42L,
            maxModifiedSeconds = 9L,
            locationChecksum = 77L,
        )
        GallerySessionAlbumListsSpill.save(
            context,
            GalleryProcessAlbumListsCache.Entry(
                albums = listOf(
                    MediaAlbum(
                        bucketId = "album:Camera",
                        title = "Camera",
                        itemCount = 3,
                        coverModel = cover,
                    ),
                ),
                placeAlbums = listOf(
                    MediaAlbum(
                        bucketId = "place:geo",
                        title = "São Paulo",
                        itemCount = 1,
                    ),
                ),
                fingerprint = fingerprint,
                localRevision = 3L,
                albumListSort = AlbumListSort.NAME_A_Z,
                coverRevisionStamp = 5L,
            ),
        )
        val cache = GalleryProcessAlbumListsCache()
        GallerySessionAlbumListsSpill.hydrateProcessCache(context, cache)
        val restored = cache.peek()
        assertNotNull(restored)
        assertEquals(42L, restored!!.fingerprint.pathChecksum)
        assertEquals(77L, restored.fingerprint.locationChecksum)
        assertEquals("Camera", restored.albums.single().title)
        assertEquals(cover.absolutePath, (restored.albums.single().coverModel as File).absolutePath)
        assertEquals("São Paulo", restored.placeAlbums.single().title)
        assertTrue(cover.delete())
    }

    @Test
    fun savedCoverStaysValidWhenOpeningRevisionIsZero() {
        assertTrue(albumCoverDiskRevisionMatches(savedRevision = 99L, requestedRevision = 0L))
        assertTrue(albumCoverDiskRevisionMatches(savedRevision = 99L, requestedRevision = 99L))
        assertTrue(!albumCoverDiskRevisionMatches(savedRevision = 99L, requestedRevision = 100L))
    }
}

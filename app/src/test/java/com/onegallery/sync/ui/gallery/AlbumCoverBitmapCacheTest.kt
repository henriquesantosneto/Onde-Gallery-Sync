package com.onegallery.sync.ui.gallery

import android.graphics.Bitmap
import android.net.Uri
import com.onegallery.sync.TestApplication
import com.onegallery.sync.data.local.MediaKind
import com.onegallery.sync.sync.CloudSyncState
import com.onegallery.sync.sync.PendingDeleteTarget
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = TestApplication::class)
class AlbumCoverBitmapCacheTest {

    @Before
    fun clear() {
        AlbumCoverBitmapCache.clearForTest()
    }

    @Test
    fun seed_skipsUriAndVideoPosterAndKeepsShownFile() {
        val file = File("cover.jpg")
        val uri = Uri.parse("content://media/external/images/media/7")
        val video = DeviceVideoCover(Uri.parse("content://media/external/video/media/3"), 3L)
        assertNull(albumCoverDisplaySeed(cached = null, fallback = uri))
        assertNull(albumCoverDisplaySeed(cached = null, fallback = video))
        assertEquals(file, albumCoverDisplaySeed(cached = null, fallback = file))
        assertEquals(file, albumCoverDisplaySeed(cached = file, fallback = uri))
        assertFalse(uri.isPaintableAlbumCoverModel())
        assertFalse(video.isPaintableAlbumCoverModel())
    }

    @Test
    fun failedResolve_keepsCoverAlreadyOnScreen() {
        val shown = File("shown.jpg")
        val uri = Uri.parse("content://media/external/images/media/9")
        assertEquals(shown, nextAlbumCoverModel(current = shown, resolved = null, fallback = null))
        assertEquals(shown, nextAlbumCoverModel(current = shown, resolved = uri, fallback = File("other.jpg")))
        assertEquals(File("newer.jpg"), nextAlbumCoverModel(current = shown, resolved = File("newer.jpg"), fallback = null))
        assertNull(nextAlbumCoverModel(current = uri, resolved = null, fallback = uri))
    }

    @Test
    fun cache_roundTripsPaintableCoverAndRejectsUri() {
        val file = File("album-a.jpg")
        AlbumCoverBitmapCache.put("album:a", file, isVideo = false, cacheKey = "album-a.jpg", revision = 4L)
        assertNull(AlbumCoverBitmapCache.get("album:a"))
        val bitmap = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888)
        AlbumCoverBitmapCache.put("album:a", bitmap, isVideo = false, cacheKey = "album-a.jpg", revision = 4L)
        val hit = AlbumCoverBitmapCache.get("album:a")
        assertTrue(hit?.model === bitmap)
        assertEquals(4L, hit?.revision)
        assertEquals(false, hit?.empty)
        val uri = Uri.parse("content://media/external/images/media/1")
        AlbumCoverBitmapCache.put("album:uri", uri, isVideo = false, cacheKey = "uri", revision = 1L)
        assertNull(AlbumCoverBitmapCache.get("album:uri"))
    }

    @Test
    fun coverCandidates_keepTheThumbAndThePhotoOnTheDevice() {
        val thumb = File("thumb.jpg")
        val uri = Uri.parse("content://media/external/images/media/4")
        val item = GalleryDisplayItem(
            canonicalPath = "/Photos/a.jpg",
            displayName = "a.jpg",
            albumName = "Photos",
            kind = MediaKind.IMAGE,
            cloudState = CloudSyncState.LOCAL_ONLY,
            localMediaId = 4L,
            oneDriveItemId = null,
            pendingDeleteTarget = PendingDeleteTarget.NONE,
            localUri = uri,
            cachedOriginal = null,
            cachedPlaceholderThumb = thumb,
            sortTimestamp = 1L,
        )
        assertEquals(listOf<Any>(thumb, uri), albumCoverBitmapCandidates(model = null, item = item))
    }

    @Test
    fun unresolved_doesNotReplaceAShownCover() {
        val bitmap = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888)
        AlbumCoverBitmapCache.put("album:b", bitmap, isVideo = true, cacheKey = "kept.jpg", revision = 1L)
        AlbumCoverBitmapCache.markUnresolved("album:b", 2L)
        val hit = AlbumCoverBitmapCache.get("album:b")
        assertTrue(hit?.model === bitmap)
        assertEquals(1L, hit?.revision)
        assertTrue(hit?.isVideo == true)
    }

    @Test
    fun cache_dropsTheLeastRecentCoverPastTheCap() {
        val first = Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888)
        AlbumCoverBitmapCache.put("album:0", first, false, "cover-0.jpg", 1L)
        val cap = AlbumCoverBitmapCache.MAX_ENTRIES
        var last: Bitmap? = null
        for (index in 1..cap) {
            last = Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888)
            AlbumCoverBitmapCache.put(
                "album:$index",
                last,
                false,
                "cover-$index.jpg",
                1L,
            )
        }
        assertNull(AlbumCoverBitmapCache.get("album:0"))
        assertTrue(AlbumCoverBitmapCache.get("album:$cap")?.model === last)
        assertEquals(32, cap)
    }

    @Test
    fun softwareBitmap_copyLeavesTheSourceDrawableAlive() {
        val source = Bitmap.createBitmap(8, 8, Bitmap.Config.RGB_565)
        val same = source.toSoftwareBitmap()
        assertTrue(same === source)
        assertFalse(source.isRecycled)
        val owned = source.ownedSoftwareBitmap()
        assertTrue(owned === source)
        assertFalse(source.isRecycled)
        val copy = source.copyOwnedSoftwareBitmap()
        assertTrue(copy != null && copy !== source)
        assertFalse(source.isRecycled)
        copy!!.recycle()
        assertFalse(source.isRecycled)
        source.recycle()
        assertNull(source.copyOwnedSoftwareBitmap())
        assertNull(source.toSoftwareBitmap())
    }

    @Test
    fun bitmapCover_isKeptUntilTheByteBudgetDropsIt() {
        val bitmap = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888)
        AlbumCoverBitmapCache.put("album:bmp", bitmap, isVideo = true, cacheKey = "clip", revision = 8L)
        val hit = AlbumCoverBitmapCache.get("album:bmp")
        assertTrue(hit?.model === bitmap)
        assertEquals(8L, hit?.revision)
        assertTrue(hit?.isVideo == true)
    }
}

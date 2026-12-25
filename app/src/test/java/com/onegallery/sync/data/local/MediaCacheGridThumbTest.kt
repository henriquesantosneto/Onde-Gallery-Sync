package com.onegallery.sync.data.local

import com.onegallery.sync.ui.gallery.galleryTestJpeg
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = com.onegallery.sync.TestApplication::class)
class MediaCacheGridThumbTest {

    private lateinit var repo: MediaCacheRepository

    @Before
    fun setUp() {
        repo = MediaCacheRepository(RuntimeEnvironment.getApplication())
        repo.clearAll()
    }

    @Test
    fun commitWritesGridThumbAndVisibilityStillUsesFullThumb() {
        val path = "DCIM/Camera/foto.jpg"
        val staging = repo.thumbStagingFile(path)
        galleryTestJpeg().copyTo(staging, overwrite = true)
        val committed = repo.commitThumbnail(staging, path)
        assertNotNull(committed)
        assertTrue(committed!!.isFile)
        assertTrue(repo.thumbFile(path).isFile)
        val grid = repo.gridThumbIfReady(path)
        assertNotNull(grid)
        assertTrue(grid!!.isFile)
        assertTrue(repo.isThumbnailCachedFast(path))
        repo.invalidateCommittedThumbnail(path, oneDriveItemId = null)
        assertFalse(repo.thumbFile(path).isFile)
        assertFalse(repo.gridThumbFile(path).isFile)
    }
}

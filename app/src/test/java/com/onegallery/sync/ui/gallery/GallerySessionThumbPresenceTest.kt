package com.onegallery.sync.ui.gallery

import com.onegallery.sync.data.local.MediaKind
import com.onegallery.sync.sync.CloudSyncState
import com.onegallery.sync.sync.PendingDeleteTarget
import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GallerySessionThumbPresenceTest {

    @Test
    fun wipedThumbFilesCannotRestoreTheOldGrid() {
        val missing = File("/tmp/onegallery-missing-thumb-${System.nanoTime()}.jpg")
        val item = photo("a.jpg", missing)
        assertFalse(GalleryLibrarySession.sessionThumbsStillOnDisk(listOf(item)))
    }

    @Test
    fun sessionStaysWhenASampleThumbIsStillOnDisk() {
        val file = File.createTempFile("og-session", ".jpg")
        file.writeBytes(ByteArray(256) { 1 })
        try {
            assertTrue(GalleryLibrarySession.sessionThumbsStillOnDisk(listOf(photo("a.jpg", file))))
        } finally {
            file.delete()
        }
    }

    private fun photo(path: String, thumb: File) = GalleryDisplayItem(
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
    )
}

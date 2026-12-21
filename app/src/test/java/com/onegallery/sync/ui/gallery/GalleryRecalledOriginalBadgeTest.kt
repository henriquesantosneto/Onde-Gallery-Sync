package com.onegallery.sync.ui.gallery

import com.onegallery.sync.data.local.MediaKind
import com.onegallery.sync.sync.CloudSyncState
import com.onegallery.sync.sync.PendingDeleteTarget
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class GalleryRecalledOriginalBadgeTest {

    @get:Rule
    val folder = TemporaryFolder()

    @Test
    fun recalledFileMarksCloudOnlyItemAsSynced() {
        val file = folder.newFile("photo.jpg").also { it.writeBytes(ByteArray(64) { 1 }) }
        val cloud = cloudItem()
        val patched = cloud.withRecalledOriginalFile(file.absolutePath)
        assertEquals(CloudSyncState.SYNCED, patched.cloudState)
        assertEquals(file.absolutePath, patched.cachedOriginal?.absolutePath)
    }

    @Test
    fun missingFileLeavesTheCloudItemUnchanged() {
        val cloud = cloudItem()
        val patched = cloud.withRecalledOriginalFile(File(folder.root, "missing.jpg").absolutePath)
        assertSame(cloud, patched)
        assertEquals(CloudSyncState.CLOUD_ONLY, patched.cloudState)
    }

    private fun cloudItem() = GalleryDisplayItem(
        canonicalPath = "Fotos/a.jpg",
        displayName = "a.jpg",
        albumName = "Fotos",
        kind = MediaKind.IMAGE,
        cloudState = CloudSyncState.CLOUD_ONLY,
        localMediaId = null,
        oneDriveItemId = "remote",
        pendingDeleteTarget = PendingDeleteTarget.NONE,
        localUri = null,
        cachedOriginal = null,
        sortTimestamp = 1L,
    )
}

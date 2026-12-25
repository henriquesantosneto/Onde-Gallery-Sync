package com.onegallery.sync.sync

import com.onegallery.sync.data.local.db.SyncMetadataEntity
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CloudDeletionPolicyTest {

    @Test
    fun onlyRowsThatWereOnTheCloudMirrorARemoteDelete() {
        assertTrue(rowWasOnCloud(row(remoteId = "abc", state = CloudSyncState.SYNCED)))
        assertTrue(rowWasOnCloud(row(remoteId = null, state = CloudSyncState.SYNCED)))
        assertFalse(rowWasOnCloud(row(remoteId = null, state = CloudSyncState.LOCAL_ONLY)))
        assertFalse(rowWasOnCloud(row(remoteId = null, state = CloudSyncState.PENDING_UPLOAD)))
    }

    private fun row(remoteId: String?, state: CloudSyncState) = SyncMetadataEntity(
        canonicalPath = "DCIM/Camera/a.jpg",
        displayName = "a.jpg",
        albumName = "Camera",
        localMediaId = 1L,
        localContentUri = "content://media/1",
        oneDriveItemId = remoteId,
        localModifiedAt = 1L,
        remoteModifiedAt = null,
        cloudState = state,
        cachedFilePath = null,
        pendingDeleteTarget = PendingDeleteTarget.NONE,
        lastError = null,
    )
}

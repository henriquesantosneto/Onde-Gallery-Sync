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

    @Test
    fun phoneCopyStaysWhenCloudCheckIsUncertainOrListingDidNotFinish() {
        assertFalse(mayDeleteLocalCopyAfterCloudCheck(listingFinished = false, cloudCopyConfirmedGone = true))
        assertFalse(mayDeleteLocalCopyAfterCloudCheck(listingFinished = true, cloudCopyConfirmedGone = null))
        assertFalse(mayDeleteLocalCopyAfterCloudCheck(listingFinished = true, cloudCopyConfirmedGone = false))
        assertTrue(mayDeleteLocalCopyAfterCloudCheck(listingFinished = true, cloudCopyConfirmedGone = true))
    }

    @Test
    fun largeSuddenBatchDoesNotDeletePhoneCopies() {
        assertFalse(cloudDeleteBatchLooksUnsafe(confirmedGone = 2, syncedLocalCopies = 100))
        assertFalse(cloudDeleteBatchLooksUnsafe(confirmedGone = 10, syncedLocalCopies = 100))
        assertTrue(cloudDeleteBatchLooksUnsafe(confirmedGone = 30, syncedLocalCopies = 100))
        assertTrue(cloudDeleteBatchLooksUnsafe(confirmedGone = 40, syncedLocalCopies = 80))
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

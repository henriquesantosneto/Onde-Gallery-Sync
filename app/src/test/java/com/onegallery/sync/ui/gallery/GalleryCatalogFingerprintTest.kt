package com.onegallery.sync.ui.gallery

import com.onegallery.sync.data.local.db.SyncMetadataEntity
import com.onegallery.sync.sync.CloudSyncState
import com.onegallery.sync.sync.PendingDeleteTarget
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GalleryCatalogFingerprintTest {

    @Test
    fun gpsWrittenLaterChangesTheIndexSignature() {
        val withoutGps = row(latitude = null, longitude = null, label = null)
        val withGps = row(latitude = -23.55, longitude = -46.63, label = "São Paulo, Brasil")

        val before = GalleryCatalogFingerprint.from(listOf(withoutGps))
        val after = GalleryCatalogFingerprint.from(listOf(withGps))

        assertFalse(before.matchesIndex(after))
        assertTrue(after.matchesIndex(GalleryCatalogFingerprint.from(listOf(withGps))))
    }

    private fun row(
        latitude: Double?,
        longitude: Double?,
        label: String?,
    ): SyncMetadataEntity {
        return SyncMetadataEntity(
            canonicalPath = "DCIM/Camera/foto.jpg",
            displayName = "foto.jpg",
            albumName = "Camera",
            localMediaId = 7L,
            localContentUri = "content://media/external/images/media/7",
            oneDriveItemId = null,
            localModifiedAt = 1_700_000_000L,
            remoteModifiedAt = null,
            localSizeBytes = 1200L,
            cloudState = CloudSyncState.LOCAL_ONLY,
            cachedFilePath = null,
            pendingDeleteTarget = PendingDeleteTarget.NONE,
            lastError = null,
            locationLabel = label,
            latitude = latitude,
            longitude = longitude,
        )
    }
}

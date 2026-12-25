package com.onegallery.sync.sync

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalDeviceIndexSkipTest {
    @Test
    fun preparedWhenCaptureWasAlreadyReadEvenWithoutGps() {
        assertTrue(
            localMetadataAlreadyPrepared(
                capturedAtSeconds = 1_700_000_000L,
                localCaptureTimeProbed = false,
            ),
        )
        assertTrue(
            localMetadataAlreadyPrepared(
                capturedAtSeconds = null,
                localCaptureTimeProbed = true,
            ),
        )
    }

    @Test
    fun notPreparedWhileCaptureStillNeedsAFirstRead() {
        assertFalse(
            localMetadataAlreadyPrepared(
                capturedAtSeconds = null,
                localCaptureTimeProbed = false,
            ),
        )
    }

    @Test
    fun skipOnlyWhenFileMetadataAndThumbnailAreAlreadyDone() {
        assertTrue(
            canSkipPreparedLocalDeviceItem(
                unchanged = true,
                metadataPrepared = true,
                needsThumbnail = false,
            ),
        )
        assertFalse(
            canSkipPreparedLocalDeviceItem(
                unchanged = true,
                metadataPrepared = true,
                needsThumbnail = true,
            ),
        )
        assertFalse(
            canSkipPreparedLocalDeviceItem(
                unchanged = false,
                metadataPrepared = true,
                needsThumbnail = false,
            ),
        )
    }
}

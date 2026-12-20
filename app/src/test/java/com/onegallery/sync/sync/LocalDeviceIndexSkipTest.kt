package com.onegallery.sync.sync

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalDeviceIndexSkipTest {
    @Test
    fun preparedWhenCaptureAndGpsWereAlreadyRead() {
        assertTrue(
            localMetadataAlreadyPrepared(
                capturedAtSeconds = 1_700_000_000L,
                localCaptureTimeProbed = false,
                latitude = -23.5,
                longitude = -46.6,
                localGpsProbed = false,
            ),
        )
        assertTrue(
            localMetadataAlreadyPrepared(
                capturedAtSeconds = null,
                localCaptureTimeProbed = true,
                latitude = null,
                longitude = null,
                localGpsProbed = true,
            ),
        )
    }

    @Test
    fun notPreparedWhileGpsOrCaptureStillNeedAFirstRead() {
        assertFalse(
            localMetadataAlreadyPrepared(
                capturedAtSeconds = 1_700_000_000L,
                localCaptureTimeProbed = true,
                latitude = null,
                longitude = null,
                localGpsProbed = false,
            ),
        )
        assertFalse(
            localMetadataAlreadyPrepared(
                capturedAtSeconds = null,
                localCaptureTimeProbed = false,
                latitude = null,
                longitude = null,
                localGpsProbed = true,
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

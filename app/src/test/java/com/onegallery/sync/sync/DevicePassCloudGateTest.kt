package com.onegallery.sync.sync

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DevicePassCloudGateTest {
    @Test
    fun cloudListingWaitsUntilTheDeviceWalkFinishes() {
        assertFalse(
            devicePassAllowsCloudListing(
                walkedCount = 12,
                knownLocalCount = 12,
                completed = false,
            ),
        )
        assertTrue(
            devicePassAllowsCloudListing(
                walkedCount = 12,
                knownLocalCount = 12,
                completed = true,
            ),
        )
    }

    @Test
    fun emptyWalkDoesNotOpenCloudWhenTheDeviceStillHasFiles() {
        assertFalse(
            devicePassAllowsCloudListing(
                walkedCount = 0,
                knownLocalCount = 8,
                completed = true,
            ),
        )
    }

    @Test
    fun confirmedEmptyDeviceMayContinue() {
        assertTrue(
            devicePassAllowsCloudListing(
                walkedCount = 0,
                knownLocalCount = 0,
                completed = true,
            ),
        )
    }
}

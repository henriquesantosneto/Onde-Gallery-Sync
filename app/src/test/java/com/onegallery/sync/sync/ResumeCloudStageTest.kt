package com.onegallery.sync.sync

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ResumeCloudStageTest {

    @Test
    fun emptyIndex_startsFromTheDevice() {
        assertFalse(shouldResumeCloudStage(resumeFlag = true, indexRowCount = 0))
        assertFalse(shouldResumeCloudStage(resumeFlag = false, indexRowCount = 0))
    }

    @Test
    fun interruptedCloudListing_resumesOnlyWhenTheIndexStillHasRows() {
        assertTrue(shouldResumeCloudStage(resumeFlag = true, indexRowCount = 12))
        assertFalse(shouldResumeCloudStage(resumeFlag = false, indexRowCount = 12))
        assertFalse(
            shouldResumeCloudStage(
                resumeFlag = true,
                indexRowCount = 12,
                userInitiated = true,
            ),
        )
    }

    @Test
    fun afterIndexReset_devicePassComesBeforeCloudListing() {
        assertFalse(
            shouldResumeCloudStage(
                resumeFlag = true,
                indexRowCount = 12,
                forceDevicePass = true,
            ),
        )
        assertTrue(mustFinishDevicePassBeforeCloud(forceDevicePass = true, indexRowCount = 12))
        assertTrue(mustFinishDevicePassBeforeCloud(forceDevicePass = false, indexRowCount = 0))
        assertFalse(mustFinishDevicePassBeforeCloud(forceDevicePass = false, indexRowCount = 12))
    }
}

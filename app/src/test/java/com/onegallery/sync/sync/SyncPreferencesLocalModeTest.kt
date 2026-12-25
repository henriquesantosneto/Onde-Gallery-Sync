package com.onegallery.sync.sync

import com.onegallery.sync.TestApplication
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = TestApplication::class)
class SyncPreferencesLocalModeTest {

    @Test
    fun explicitLocalModeSurvivesRepairWhenOneDriveFolderRemains() {
        val prefs = SyncPreferences(RuntimeEnvironment.getApplication())
        prefs.syncMode = SyncMode.LOCAL_ONLY
        prefs.repairPersistedConnection(
            graphFolderConfigured = true,
            localOneDriveFolderConnected = true,
        )
        assertEquals(SyncMode.LOCAL_ONLY, prefs.syncMode)
    }

    @Test
    fun missingModeRestoresConfiguredOneDrive() {
        val context = RuntimeEnvironment.getApplication()
        context.getSharedPreferences("onegallery_sync", 0).edit().clear().apply()
        val prefs = SyncPreferences(context)
        prefs.repairPersistedConnection(
            graphFolderConfigured = true,
            localOneDriveFolderConnected = false,
        )
        assertEquals(SyncMode.ONEDRIVE_GRAPH, prefs.syncMode)
    }
}

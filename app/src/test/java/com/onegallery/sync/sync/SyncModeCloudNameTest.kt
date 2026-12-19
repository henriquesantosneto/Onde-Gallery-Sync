package com.onegallery.sync.sync

import org.junit.Assert.assertEquals
import org.junit.Test

class SyncModeCloudNameTest {
    @Test
    fun dropboxSyncMessageNamesDropbox() {
        assertEquals("Dropbox", SyncMode.DROPBOX.cloudServiceName())
        assertEquals("Sincronizando com Dropbox…", SyncMode.DROPBOX.syncingMessage())
    }

    @Test
    fun oneDriveSyncMessageNamesOneDrive() {
        assertEquals("OneDrive", SyncMode.ONEDRIVE_GRAPH.cloudServiceName())
        assertEquals("Sincronizando com OneDrive…", SyncMode.ONEDRIVE_GRAPH.syncingMessage())
    }
}

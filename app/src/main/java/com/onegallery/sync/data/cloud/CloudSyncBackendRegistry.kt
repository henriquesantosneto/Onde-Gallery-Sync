package com.onegallery.sync.data.cloud

import com.onegallery.sync.sync.SyncMode
import com.onegallery.sync.sync.SyncPreferences

/**
 * Escolhe o backend API ativo (Graph / Dropbox) conforme modo + provedor.
 * Modos legados (SAF, espelho local) continuam fora deste contrato.
 */
class CloudSyncBackendRegistry(
    private val oneDriveGraph: OneDriveGraphCloudBackend,
    private val dropbox: DropboxCloudBackend,
    private val syncPreferences: SyncPreferences,
) {
    fun activeApiBackend(): CloudSyncBackend? {
        return when (syncPreferences.syncMode) {
            SyncMode.ONEDRIVE_GRAPH -> oneDriveGraph
            SyncMode.DROPBOX -> dropbox
            else -> null
        }
    }

    fun oneDriveGraphBackend(): OneDriveGraphCloudBackend = oneDriveGraph
}

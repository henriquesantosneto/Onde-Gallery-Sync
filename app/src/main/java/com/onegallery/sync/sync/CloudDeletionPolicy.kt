package com.onegallery.sync.sync

import com.onegallery.sync.data.local.db.SyncMetadataEntity

/** Arquivo que já esteve na nuvem. Foto só no aparelho, ainda sem envio, fica de fora. */
internal fun rowWasOnCloud(row: SyncMetadataEntity): Boolean {
    if (!row.oneDriveItemId.isNullOrBlank()) return true
    return row.cloudState == CloudSyncState.SYNCED ||
        row.cloudState == CloudSyncState.PENDING_DOWNLOAD
}

package com.onegallery.sync.sync

import com.onegallery.sync.data.local.db.SyncMetadataEntity
import com.onegallery.sync.data.onedrive.RemoteDriveFile

/**
 * “Registrando só na nuvem” só entra de novo quando o arquivo ainda não está no índice
 * ou a identidade na nuvem mudou. GPS ausente não recoloca o item na fila a cada sync.
 */
internal fun shouldRegisterCloudOnlyItem(
    path: String,
    remote: RemoteDriveFile,
    existing: SyncMetadataEntity?,
    onDevicePaths: Set<String>,
    userDeletedPaths: Set<String>,
): Boolean {
    if (path in onDevicePaths || path in userDeletedPaths) return false
    if (existing == null) return true
    if (existing.localMediaId == null &&
        (
            existing.oneDriveItemId.isNullOrBlank() ||
                existing.cloudState == CloudSyncState.LOCAL_ONLY ||
                existing.cloudState == CloudSyncState.ERROR
            )
    ) {
        return true
    }
    return remoteCloudIdentityChanged(existing, remote)
}

/**
 * A listagem já gravou o arquivo no índice. O passo seguinte ainda fecha
 * data, GPS e miniatura quando isso não terminou.
 */
internal fun cloudOnlyItemStillNeedsFinish(
    path: String,
    existing: SyncMetadataEntity?,
    onDevicePaths: Set<String>,
    userDeletedPaths: Set<String>,
    thumbnailMissing: Boolean,
): Boolean {
    if (existing == null) return false
    if (path in onDevicePaths || path in userDeletedPaths) return false
    if (existing.localMediaId != null) return false
    if (existing.cloudState != CloudSyncState.CLOUD_ONLY) return false
    return thumbnailMissing || !existing.localCaptureTimeProbed || !existing.localGpsProbed
}

internal fun remoteCloudIdentityChanged(
    existing: SyncMetadataEntity,
    remote: RemoteDriveFile,
): Boolean {
    if (!existing.oneDriveItemId.isNullOrBlank() && existing.oneDriveItemId != remote.itemId) {
        return true
    }
    if (remote.quickXorHash != null && existing.remoteQuickXorHash != remote.quickXorHash) {
        return true
    }
    if (remote.sizeBytes != null && remote.sizeBytes > 0L && existing.remoteSizeBytes != remote.sizeBytes) {
        return true
    }
    if (remote.modifiedAtEpoch != null &&
        remote.modifiedAtEpoch > 0L &&
        existing.remoteModifiedAt != remote.modifiedAtEpoch
    ) {
        return true
    }
    return existing.displayName != remote.name
}

package com.onegallery.sync.sync

import com.onegallery.sync.data.local.db.SyncMetadataEntity

/** Arquivo que já esteve na nuvem. Foto só no aparelho, ainda sem envio, fica de fora. */
internal fun rowWasOnCloud(row: SyncMetadataEntity): Boolean {
    if (!row.oneDriveItemId.isNullOrBlank()) return true
    return row.cloudState == CloudSyncState.SYNCED ||
        row.cloudState == CloudSyncState.PENDING_DOWNLOAD
}

/**
 * A listagem sozinha não autoriza apagar no celular.
 * Só apaga quando a consulta do item na nuvem confirmou que ele sumiu.
 */
internal fun mayDeleteLocalCopyAfterCloudCheck(
    listingFinished: Boolean,
    cloudCopyConfirmedGone: Boolean?,
): Boolean = listingFinished && cloudCopyConfirmedGone == true

/**
 * Uma leva grande demais parece falha de acesso, não exclusão feita pela pessoa.
 * Nesse caso o sync não apaga nenhuma cópia do aparelho.
 */
internal fun cloudDeleteBatchLooksUnsafe(confirmedGone: Int, syncedLocalCopies: Int): Boolean {
    if (confirmedGone <= 0 || syncedLocalCopies <= 0) return false
    if (confirmedGone * 2 >= syncedLocalCopies && syncedLocalCopies >= 8) return true
    return confirmedGone >= 30 && confirmedGone * 100 >= syncedLocalCopies * 15
}

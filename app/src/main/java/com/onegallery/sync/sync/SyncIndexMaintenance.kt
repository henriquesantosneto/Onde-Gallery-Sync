package com.onegallery.sync.sync

import com.onegallery.sync.data.local.MediaCacheRepository
import com.onegallery.sync.data.local.db.SyncMetadataDao
import com.onegallery.sync.data.local.db.SyncMetadataEntity

data class IndexSanitizeResult(
    val removedRows: Int,
    val fullRebuild: Boolean,
)

/**
 * Remove entradas órfãs do índice (fora do aparelho e fora da pasta na nuvem atual).
 */
suspend fun sanitizeSyncMetadataIndex(
    syncMode: SyncMode,
    dao: SyncMetadataDao,
    mediaCacheRepository: MediaCacheRepository,
    seenLocalCanonicalPaths: Set<String>,
    seenLocalMediaIds: Set<Long>,
    remoteCanonicalPaths: Set<String>,
    remoteListingAvailable: Boolean,
    onRow: suspend (SyncMetadataEntity) -> Unit = {},
    onRowDone: (String) -> Unit = {},
    beforeDuplicates: suspend () -> Unit = {},
): IndexSanitizeResult {
    fun rowStillOnDevice(row: SyncMetadataEntity): Boolean {
        val id = row.localMediaId ?: return false
        return row.canonicalPath in seenLocalCanonicalPaths || id in seenLocalMediaIds
    }
    if (syncMode == SyncMode.LOCAL_ONLY) {
        val purged = purgeOrphans(
            dao = dao,
            mediaCacheRepository = mediaCacheRepository,
            keep = { row, _ -> rowStillOnDevice(row) },
            onRow = onRow,
            onRowDone = onRowDone,
        )
        beforeDuplicates()
        val dupes = removeDuplicateMetadataRows(dao, mediaCacheRepository, onRow, onRowDone)
        return purged.copy(removedRows = purged.removedRows + dupes)
    }
    if (!remoteListingAvailable) {
        beforeDuplicates()
        val dupes = removeDuplicateMetadataRows(dao, mediaCacheRepository, onRow, onRowDone)
        return IndexSanitizeResult(removedRows = dupes, fullRebuild = false)
    }
    val purged = purgeOrphans(
        dao = dao,
        mediaCacheRepository = mediaCacheRepository,
        keep = { row, _ ->
            rowStillOnDevice(row) || row.canonicalPath in remoteCanonicalPaths
        },
        onRow = onRow,
        onRowDone = onRowDone,
    )
    beforeDuplicates()
    val dupes = removeDuplicateMetadataRows(dao, mediaCacheRepository, onRow, onRowDone)
    return purged.copy(removedRows = purged.removedRows + dupes)
}

/** Mesma mídia indexada duas vezes (caminho antigo/novo ou nuvem + local). */
suspend fun removeDuplicateMetadataRows(
    dao: SyncMetadataDao,
    mediaCacheRepository: MediaCacheRepository,
    onRow: suspend (SyncMetadataEntity) -> Unit = {},
    onRowDone: (String) -> Unit = {},
): Int {
    val rows = dao.getAll()
    if (rows.size <= 1) return 0
    val localSeen = mutableSetOf<Long>()
    val cloudSeen = mutableSetOf<String>()
    val uriSeen = mutableSetOf<String>()
    val pathSeen = mutableSetOf<String>()
    val contentSigSeen = mutableSetOf<String>()
    fun score(row: SyncMetadataEntity): Long {
        var s = 0L
        if (row.oneDriveItemId != null) s += 5_000_000_000L
        if (row.localMediaId != null) s += 1_000_000_000L
        if (!row.localContentUri.isNullOrBlank()) s += 100_000_000L
        if (!row.cachedFilePath.isNullOrBlank()) s += 10_000_000L
        s += row.localModifiedAt ?: row.remoteModifiedAt ?: 0L
        return s
    }
    val sorted = rows.sortedByDescending { score(it) }
    val keep = mutableSetOf<String>()
    for (row in sorted) {
        onRow(row)
        val duplicate = row.localMediaId?.let { it in localSeen } == true ||
            row.oneDriveItemId?.let { it in cloudSeen } == true ||
            row.localContentUri?.takeIf { it.isNotBlank() }?.let { it in uriSeen } == true ||
            row.canonicalPath in pathSeen ||
            metadataLocalContentSignature(row)?.let { it in contentSigSeen } == true
        if (duplicate) {
            onRowDone(row.canonicalPath)
            continue
        }
        row.localMediaId?.let { localSeen.add(it) }
        row.oneDriveItemId?.let { cloudSeen.add(it) }
        row.localContentUri?.takeIf { it.isNotBlank() }?.let { uriSeen.add(it) }
        metadataLocalContentSignature(row)?.let { contentSigSeen.add(it) }
        pathSeen.add(row.canonicalPath)
        keep.add(row.canonicalPath)
        onRowDone(row.canonicalPath)
    }
    var removed = 0
    for (row in rows) {
        if (row.canonicalPath in keep) continue
        dao.deleteByCanonicalPath(row.canonicalPath)
        mediaCacheRepository.deleteCached(row.canonicalPath)
        removed++
    }
    return removed
}

/** Cópias locais duplicadas (IDs diferentes, mesma foto) — ainda sem vínculo OneDrive. */
private fun metadataLocalContentSignature(row: SyncMetadataEntity): String? {
    if (row.oneDriveItemId != null) return null
    val name = row.displayName.trim().lowercase().replace(Regex(" \\(\\d+\\)(?=\\.)"), "")
    val captured = row.capturedAtSeconds?.takeIf { it > 0L } ?: return null
    if (name.isBlank()) return null
    return "$name|$captured"
}

private suspend fun purgeOrphans(
    dao: SyncMetadataDao,
    mediaCacheRepository: MediaCacheRepository,
    keep: (SyncMetadataEntity, Set<String>) -> Boolean,
    onRow: suspend (SyncMetadataEntity) -> Unit = {},
    onRowDone: (String) -> Unit = {},
): IndexSanitizeResult {
    val rows = dao.getAll()
    var removed = 0
    rows.forEachIndexed { index, row ->
        if (index % 48 == 0) {
            kotlinx.coroutines.yield()
        }
        onRow(row)
        try {
            if (keep(row, emptySet())) return@forEachIndexed
            dao.deleteByCanonicalPath(row.canonicalPath)
            mediaCacheRepository.deleteCached(row.canonicalPath)
            removed++
        } finally {
            onRowDone(row.canonicalPath)
        }
    }
    return IndexSanitizeResult(removedRows = removed, fullRebuild = false)
}

suspend fun rebuildSyncMetadataIndex(
    dao: SyncMetadataDao,
    mediaCacheRepository: MediaCacheRepository,
    onProgress: suspend (detail: String, done: Int, total: Int) -> Unit = { _, _, _ -> },
) {
    onProgress("Apagando o índice local…", 0, 2)
    dao.deleteAll()
    onProgress("Limpando miniaturas e originais em cache…", 1, 2)
    mediaCacheRepository.clearAll()
    onProgress("Índice e cache limpos.", 2, 2)
}

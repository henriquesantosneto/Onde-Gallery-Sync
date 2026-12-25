package com.onegallery.sync.data.local.db

/** Leitura paginada do índice, para bibliotecas grandes não caberem duas vezes na memória. */
const val SYNC_METADATA_PAGE_SIZE = 400

suspend fun SyncMetadataDao.forEachPage(
    pageSize: Int = SYNC_METADATA_PAGE_SIZE,
    block: suspend (List<SyncMetadataEntity>) -> Unit,
) {
    var afterPath = ""
    while (true) {
        val page = getPageAfter(afterPath, pageSize)
        if (page.isEmpty()) return
        block(page)
        afterPath = page.last().canonicalPath
        if (page.size < pageSize) return
    }
}

suspend fun SyncMetadataDao.loadAllPaged(
    pageSize: Int = SYNC_METADATA_PAGE_SIZE,
): List<SyncMetadataEntity> {
    val rows = ArrayList<SyncMetadataEntity>()
    forEachPage(pageSize) { page -> rows.addAll(page) }
    return rows
}

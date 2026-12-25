package com.onegallery.sync.sync

/** Passo e progresso do trabalho que ainda segura a vez do sincronismo. */
internal data class SyncLongTaskWaitStatus(
    val phase: SyncProgressPhase,
    val headline: String,
    val detail: String,
    val done: Int?,
    val total: Int?,
)

/**
 * Status real da etapa em curso enquanto o sincronismo espera o mutex.
 * A frase genérica de espera não entra aqui.
 */
internal fun syncLongTaskWaitStatus(
    localIndexRunning: Boolean,
    indexedCount: Int,
    thumbnailWork: Boolean,
    missingThumbnails: Int,
    thumbnailDone: Int,
    thumbnailTotal: Int,
    indexingCaptureDate: Boolean,
    currentHeadline: String,
    currentDetail: String,
    currentPhase: SyncProgressPhase,
): SyncLongTaskWaitStatus {
    if (localIndexRunning) {
        val detail = if (indexedCount > 0) {
            "$indexedCount arquivos já no índice."
        } else {
            "Lendo fotos e vídeos do aparelho."
        }
        return SyncLongTaskWaitStatus(
            phase = SyncProgressPhase.INDEXING_LOCAL,
            headline = "Indexando arquivos do aparelho…",
            detail = detail,
            done = indexedCount.takeIf { it > 0 },
            total = null,
        )
    }
    if (indexingCaptureDate) {
        return SyncLongTaskWaitStatus(
            phase = SyncProgressPhase.BACKFILL_CAPTURE_DATE,
            headline = currentHeadline.ifBlank { "Indexando data de captura…" },
            detail = currentDetail.ifBlank { "Lendo a data de captura dos arquivos." },
            done = null,
            total = null,
        )
    }
    if (thumbnailWork || missingThumbnails > 0) {
        val total = when {
            thumbnailTotal > 0 -> thumbnailTotal
            missingThumbnails > 0 -> missingThumbnails + thumbnailDone.coerceAtLeast(0)
            else -> 0
        }
        val done = if (total > 0) {
            thumbnailDone.coerceIn(0, total).let { counted ->
                if (thumbnailTotal > 0) counted else (total - missingThumbnails).coerceIn(0, total)
            }
        } else {
            0
        }
        val detail = if (total > 0) {
            val remaining = (total - done).coerceAtLeast(0)
            "$done/$total · faltam $remaining"
        } else {
            "Contando o total de miniaturas…"
        }
        val headline = currentHeadline.takeIf { headline ->
            headline.isNotBlank() && !isGenericSyncStartHeadline(headline)
        } ?: "Completando miniaturas no cache…"
        return SyncLongTaskWaitStatus(
            phase = SyncProgressPhase.PREFETCH_THUMBNAILS,
            headline = headline,
            detail = detail,
            done = done.takeIf { total > 0 },
            total = total.takeIf { it > 0 },
        )
    }
    val keptHeadline = currentHeadline.takeIf { it.isNotBlank() && !isGenericSyncStartHeadline(it) }
    if (keptHeadline != null) {
        return SyncLongTaskWaitStatus(
            phase = currentPhase.takeIf { it != SyncProgressPhase.IDLE } ?: SyncProgressPhase.PREPARING,
            headline = keptHeadline,
            detail = currentDetail,
            done = null,
            total = null,
        )
    }
    val phase = currentPhase.takeIf { it != SyncProgressPhase.IDLE } ?: SyncProgressPhase.PREPARING
    return SyncLongTaskWaitStatus(
        phase = phase,
        headline = phase.runningHeadlineFallback(),
        detail = currentDetail,
        done = null,
        total = null,
    )
}

internal fun isGenericSyncStartHeadline(headline: String): Boolean {
    val text = headline.trim()
    return text.startsWith("Iniciando sincronismo") ||
        text.startsWith("Aguardando as miniaturas") ||
        text.startsWith("Pronto para sincronizar") ||
        text.startsWith("Preparando sincronismo")
}

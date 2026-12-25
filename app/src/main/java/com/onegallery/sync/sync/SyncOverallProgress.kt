package com.onegallery.sync.sync

/**
 * Percentual único do sync em andamento.
 * Cada fase ocupa um trecho; dentro da fase o avanço usa a contagem já conhecida.
 */
internal fun syncOverallPercent(
    phase: SyncProgressPhase,
    done: Int? = null,
    total: Int? = null,
): Int? {
    val span = phaseSpan(phase) ?: return null
    val fraction = if (done != null && total != null && total > 0) {
        (done.toFloat() / total.toFloat()).coerceIn(0f, 1f)
    } else {
        0f
    }
    val raw = span.first + ((span.last - span.first) * fraction)
    return raw.toInt().coerceIn(0, 99)
}

private fun phaseSpan(phase: SyncProgressPhase): IntRange? = when (phase) {
    SyncProgressPhase.IDLE,
    SyncProgressPhase.PREPARING,
    -> null
    SyncProgressPhase.INDEXING_LOCAL -> 0..14
    SyncProgressPhase.LISTING_REMOTE -> 14..24
    SyncProgressPhase.RECONCILING_LOCAL -> 24..58
    SyncProgressPhase.REGISTERING_CLOUD_ONLY -> 58..68
    SyncProgressPhase.SANITIZING_INDEX -> 68..71
    SyncProgressPhase.BACKFILL_GPS -> 71..74
    SyncProgressPhase.FINISHING -> 74..76
    SyncProgressPhase.PREFETCH_THUMBNAILS -> 76..92
    SyncProgressPhase.BACKFILL_CAPTURE_DATE -> 92..99
}

/** Comparação ocupa a primeira parte da reconciliação; o envio, o restante. */
internal fun reconcileComparePercent(done: Int, total: Int): Int {
    val fraction = if (total > 0) (done.toFloat() / total.toFloat()).coerceIn(0f, 1f) else 0f
    return (24 + (44 - 24) * fraction).toInt().coerceIn(24, 44)
}

/**
 * Percentual da operação em curso (preview, GPS, data de captura).
 * Essas fases seguem depois do sync e usam a própria contagem.
 */
internal fun operationProgressPercent(
    phase: SyncProgressPhase,
    done: Int?,
    total: Int?,
): Int? {
    val counted = when (phase) {
        SyncProgressPhase.PREFETCH_THUMBNAILS,
        SyncProgressPhase.BACKFILL_GPS,
        SyncProgressPhase.BACKFILL_CAPTURE_DATE,
        -> true
        else -> false
    }
    if (!counted) return null
    if (done == null || total == null || total <= 0) return null
    return ((done * 100L) / total).toInt().coerceIn(0, 99)
}

/** Texto da notificação e da tela Sync: operação genérica e percentual. */
internal fun syncProgressStatusText(operation: String, percent: Int?): String {
    val name = operation.trim().ifBlank { "Sincronizando…" }
    return if (percent != null) "$name $percent%" else name
}

internal fun reconcileUploadPercent(done: Int, total: Int): Int {
    val fraction = if (total > 0) (done.toFloat() / total.toFloat()).coerceIn(0f, 1f) else 1f
    return (44 + (58 - 44) * fraction).toInt().coerceIn(44, 58)
}

/** Percentual só da operação atual, de 0 a 99. */
internal fun operationSlicePercent(done: Int?, total: Int?): Int? {
    if (done == null || total == null || total <= 0) return null
    return ((done * 100L) / total).toInt().coerceIn(0, 99)
}

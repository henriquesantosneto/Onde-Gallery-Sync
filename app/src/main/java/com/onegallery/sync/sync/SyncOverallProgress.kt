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
    SyncProgressPhase.IDLE -> null
    SyncProgressPhase.PREPARING -> 0..4
    SyncProgressPhase.INDEXING_LOCAL -> 4..22
    SyncProgressPhase.LISTING_REMOTE -> 22..36
    SyncProgressPhase.RECONCILING_LOCAL -> 36..86
    SyncProgressPhase.REGISTERING_CLOUD_ONLY -> 86..96
    SyncProgressPhase.BACKFILL_GPS,
    SyncProgressPhase.BACKFILL_CAPTURE_DATE,
    SyncProgressPhase.PREFETCH_THUMBNAILS,
    -> null
    SyncProgressPhase.SANITIZING_INDEX -> 96..98
    SyncProgressPhase.FINISHING -> 98..99
}

/** Comparação ocupa a primeira parte da reconciliação; o envio, o restante. */
internal fun reconcileComparePercent(done: Int, total: Int): Int {
    val fraction = if (total > 0) (done.toFloat() / total.toFloat()).coerceIn(0f, 1f) else 0f
    return (36 + (68 - 36) * fraction).toInt().coerceIn(36, 68)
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
    return (68 + (86 - 68) * fraction).toInt().coerceIn(68, 86)
}

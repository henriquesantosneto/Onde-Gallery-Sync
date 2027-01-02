package com.onegallery.sync.sync

/**
 * Pausa preguiçosa do sync e do prefetch enquanto a galeria está em uso.
 * A listagem da grade, a janela visível e as capas sob demanda não passam por aqui.
 */
object GalleryUseSyncPause {
    /** Mais do que isso no índice, durante a pausa, recomeça a passagem pelo aparelho. */
    const val INDEX_ROW_DELTA_LIMIT = 8

    /** Erros novos de inconsistência, durante a pausa, que recomeçam a passagem. */
    const val INCONSISTENCY_ERROR_LIMIT = 3

    const val POLL_MS = 500L

    fun shouldRestart(indexRowDelta: Int, newInconsistencyErrors: Int): Boolean =
        indexRowDelta > INDEX_ROW_DELTA_LIMIT ||
            newInconsistencyErrors >= INCONSISTENCY_ERROR_LIMIT

    class Restart : Exception("A galeria mudou demais. O sync recomeça pelo aparelho.")
}

package com.onegallery.sync.ui.gallery

/** Limites para bibliotecas com dezenas de milhares de linhas no Room. */
object GalleryLargeLibrary {
    /** Acima disso, a abertura não remonta o catálogo inteiro na thread do snapshot. */
    const val REBUILD_DEFER_ROW_COUNT = 5_000

    /** Filtro de visibilidade usa flags do índice antes de stat em disco. */
    const val FAST_VISIBLE_FILTER_ROW_COUNT = 3_000

    /** Antes de varrer o MediaStore para aquecer Room vazio (não bloqueia spill). */
    const val WARM_LOCAL_INDEX_DEFER_MS = 12_000L
}
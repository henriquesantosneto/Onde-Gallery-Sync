package com.onegallery.sync.ui.gallery

/**
 * A grade não monta a biblioteca inteira de uma vez.
 * A primeira pintura fica perto do que cabe na tela, com uma folga curta.
 * A página seguinte entra antes do fim da janela, inclusive com a rolagem em curso.
 */
object GalleryGridPagination {
    const val pageSize: Int = 160
    const val initialPages: Int = 1
    const val initialLimit: Int = pageSize * initialPages

    /** Itens já montados abaixo da tela antes de pedir outra página. Folga curta, nunca zero. */
    const val preloadTailSlots: Int = 48

    fun needsAnotherPage(slotCount: Int, lastVisibleIndex: Int): Boolean {
        if (slotCount <= 0) return false
        val tail = slotCount - 1 - lastVisibleIndex.coerceAtLeast(0)
        return tail <= preloadTailSlots
    }
}

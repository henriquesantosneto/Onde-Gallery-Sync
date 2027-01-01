package com.onegallery.sync.ui.gallery

/**
 * Capa de álbum só na janela da grade.
 * A lista de nomes pode estar inteira; o decode fica no visível e numa folga curta abaixo.
 */
object AlbumCoverLoadWindow {
    /** Álbuns abaixo da tela cuja capa já pode entrar na memória. Folga curta, nunca a lista toda. */
    const val preloadBelow: Int = 6

    fun indices(firstVisible: Int, lastVisible: Int, itemCount: Int): IntRange {
        if (itemCount <= 0 || firstVisible < 0 || lastVisible < 0) return IntRange.EMPTY
        val start = firstVisible.coerceIn(0, itemCount - 1)
        val last = lastVisible.coerceAtLeast(start).coerceAtMost(itemCount - 1)
        val end = (last + preloadBelow).coerceAtMost(itemCount - 1)
        return start..end
    }
}

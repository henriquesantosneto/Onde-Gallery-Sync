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

    /** Prefixo montado: as primeiras [photoLimit] fotos e os cabeçalhos delas. */
    fun takeMountedGridEntries(
        libraryEntries: List<GalleryGridEntry>,
        photoLimit: Int,
    ): List<GalleryGridEntry> {
        if (photoLimit <= 0 || libraryEntries.isEmpty()) return emptyList()
        var photos = 0
        var end = 0
        for (index in libraryEntries.indices) {
            if (libraryEntries[index] is GalleryGridEntry.Photo) {
                if (photos >= photoLimit) break
                photos++
            }
            end = index + 1
        }
        return if (end >= libraryEntries.size) libraryEntries else libraryEntries.subList(0, end)
    }

    /**
     * Fotos necessárias para o índice da biblioteca já estar na janela montada.
     * Cabeçalho pede a foto seguinte, para a seção existir no prefixo.
     */
    fun photosNeededToMountEntryIndex(
        libraryEntries: List<GalleryGridEntry>,
        entryIndex: Int,
    ): Int {
        if (libraryEntries.isEmpty()) return 0
        val end = entryIndex.coerceIn(0, libraryEntries.lastIndex)
        var photos = 0
        for (index in 0..end) {
            if (libraryEntries[index] is GalleryGridEntry.Photo) photos++
        }
        if (libraryEntries[end] is GalleryGridEntry.Header) {
            for (index in (end + 1) until libraryEntries.size) {
                if (libraryEntries[index] is GalleryGridEntry.Photo) {
                    photos++
                    break
                }
            }
        }
        return photos.coerceAtLeast(1)
    }

    fun windowLimitCovering(neededPhotos: Int, currentLimit: Int): Int {
        if (neededPhotos <= currentLimit) return currentLimit
        val pages = (neededPhotos + pageSize - 1) / pageSize
        return (pages * pageSize).coerceAtLeast(currentLimit)
    }
}

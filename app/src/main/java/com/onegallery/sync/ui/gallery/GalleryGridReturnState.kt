package com.onegallery.sync.ui.gallery

import android.graphics.Bitmap

/** Última lista desenhável da grade, com a ordenação que a montou. */
internal data class GalleryGridEntriesHold(
    val scopeKey: String,
    val sort: GallerySortOrder,
    val grouping: TimelineGrouping,
    val dateTimeline: Boolean,
    val entries: List<GalleryGridEntry>,
)

/** Posição da grade ao sair da tela. */
internal data class GalleryGridScrollHold(
    val scopeKey: String,
    val contentOffset: Int,
    val firstVisibleIndex: Int,
)

internal fun galleryGridScopeKey(
    requiresActiveBrowseFilter: Boolean,
    routeAlbumFolderKey: String?,
    routePlaceMatchKey: String?,
): String {
    if (!requiresActiveBrowseFilter) return "photos"
    if (!routeAlbumFolderKey.isNullOrBlank()) return "album:$routeAlbumFolderKey"
    if (!routePlaceMatchKey.isNullOrBlank()) return "place:$routePlaceMatchKey"
    return "browse"
}

/** Álbum e local abrem no começo. Só a grade de Fotos restaura a rolagem. */
internal fun galleryGridRestoresScroll(scopeKey: String): Boolean = scopeKey == "photos"

/**
 * A lista guardada só volta se a ordenação é a mesma e nenhuma foto dela saiu da grade.
 * Foto nova pode faltar no primeiro quadro; a montagem seguinte completa.
 */
internal fun galleryGridEntriesReusable(
    hold: GalleryGridEntriesHold?,
    scopeKey: String,
    sort: GallerySortOrder,
    grouping: TimelineGrouping,
    dateTimeline: Boolean,
    browsePaths: Set<String>,
): List<GalleryGridEntry> {
    if (hold == null || hold.entries.isEmpty()) return emptyList()
    if (hold.scopeKey != scopeKey) return emptyList()
    if (hold.sort != sort || hold.grouping != grouping || hold.dateTimeline != dateTimeline) {
        return emptyList()
    }
    for (entry in hold.entries) {
        val photo = entry as? GalleryGridEntry.Photo ?: continue
        if (photo.item.canonicalPath !in browsePaths) return emptyList()
    }
    return hold.entries
}

internal fun recycleParkedGridThumbs(thumbs: Map<String, Bitmap>) {
    for (bitmap in thumbs.values) {
        if (!bitmap.isRecycled) bitmap.recycle()
    }
}

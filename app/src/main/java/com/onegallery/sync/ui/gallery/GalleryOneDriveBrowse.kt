package com.onegallery.sync.ui.gallery

import com.onegallery.sync.data.local.MediaCacheRepository
import com.onegallery.sync.data.local.MediaKind
import com.onegallery.sync.sync.CloudSyncState
import com.onegallery.sync.sync.PendingDeleteTarget

/** Foto que ainda está no aparelho (MediaStore). Não espera JPEG do sync. */
fun GalleryDisplayItem.isLocalPhotoOnDevice(): Boolean {
    if (kind != MediaKind.IMAGE) return false
    if (localReleasedForSpace || localUri == null) return false
    if (cloudState == CloudSyncState.CLOUD_ONLY ||
        cloudState == CloudSyncState.PENDING_DOWNLOAD
    ) {
        return false
    }
    return true
}

/**
 * Grade: item só na nuvem espera o JPEG gravado.
 * Foto ou vídeo ainda no aparelho entra com a miniatura do MediaStore.
 */
fun GalleryDisplayItem.appearsInOneDriveGalleryBrowse(
    mediaCacheRepository: MediaCacheRepository,
): Boolean {
    if (GalleryMapper.isAudioFileName(displayName)) return false
    if (kind != MediaKind.IMAGE && kind != MediaKind.VIDEO) return false
    if (canBrowseFromMediaStore()) return true
    if (missingThumbnail) return true
    return hasCachedThumbnailFile(this, mediaCacheRepository)
}

fun filterOneDriveGalleryBrowse(
    items: List<GalleryDisplayItem>,
    mediaCacheRepository: MediaCacheRepository,
    onlyItemsWithThumbnail: Boolean = false,
): List<GalleryDisplayItem> {
    if (items.isEmpty()) return items
    val fastPath = items.size >= GalleryLargeLibrary.FAST_VISIBLE_FILTER_ROW_COUNT
    return items.mapNotNull { item ->
        if (fastPath && item.belongsOnBrowseGridWithoutDisk()) {
            item
        } else {
            item.preparedForBrowseGrid(mediaCacheRepository)
        }
    }
}

/**
 * A contagem do álbum olha o JPEG no disco. A linha do índice pode ter sido montada
 * antes desse arquivo existir (`showInBrowseGrid` falso). Gruda o arquivo aqui,
 * fora da rolagem, para a lista de dentro usar o mesmo conjunto da contagem.
 */
fun GalleryDisplayItem.preparedForBrowseGrid(
    mediaCacheRepository: MediaCacheRepository,
): GalleryDisplayItem? {
    if (pendingDeleteTarget != PendingDeleteTarget.NONE) return null
    if (GalleryMapper.isAudioFileName(displayName)) return null
    if (kind != MediaKind.IMAGE && kind != MediaKind.VIDEO) return null
    val file = cachedBrowseThumbFile(this, mediaCacheRepository)
    if (file != null) {
        val missing = kind == MediaKind.VIDEO &&
            mediaCacheRepository.isSyncFailurePlaceholderThumbnail(file)
        if (showInBrowseGrid && cachedPlaceholderThumb == file && missingThumbnail == missing) return this
        return copy(
            showInBrowseGrid = true,
            cachedPlaceholderThumb = file,
            missingThumbnail = missing,
        )
    }
    if (missingThumbnail) {
        if (showInBrowseGrid) return this
        return copy(showInBrowseGrid = true)
    }
    if (!canBrowseFromMediaStore()) return null
    if (showInBrowseGrid) return this
    return copy(showInBrowseGrid = true)
}

fun recomputeOneDriveShowInBrowseGrid(item: GalleryDisplayItem): Boolean =
    item.missingThumbnail || item.hasStubBrowseThumbnailFile() || item.canBrowseFromMediaStore()

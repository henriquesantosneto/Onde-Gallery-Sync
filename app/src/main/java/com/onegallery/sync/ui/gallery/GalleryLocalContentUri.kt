package com.onegallery.sync.ui.gallery

import android.net.Uri
import com.onegallery.sync.data.local.LocalMediaRepository
import com.onegallery.sync.data.local.MediaKind
import com.onegallery.sync.data.local.db.SyncMetadataEntity

/** Mesma ordem que [com.onegallery.sync.sync.GalleryThumbnailService.localContentUri]. */
object GalleryLocalContentUri {
    fun resolve(
        entity: SyncMetadataEntity,
        kind: MediaKind,
        localMediaRepository: LocalMediaRepository?,
        verifyOnDisk: Boolean = true,
    ): Uri? {
        if (localMediaRepository == null) return null
        entity.localContentUri?.takeIf { it.isNotBlank() }?.let { parsed ->
            val uri = Uri.parse(parsed)
            if (!verifyOnDisk || localMediaRepository.mediaUriExists(uri)) return uri
        }
        val id = entity.localMediaId ?: return null
        if (!verifyOnDisk) return localMediaRepository.indexedContentUri(id, kind)
        return localMediaRepository.contentUriForMediaId(id, kind)
    }
}

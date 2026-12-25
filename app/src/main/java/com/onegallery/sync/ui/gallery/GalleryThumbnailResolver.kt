package com.onegallery.sync.ui.gallery

import android.content.Context
import com.onegallery.sync.data.local.MediaCacheRepository
import com.onegallery.sync.data.local.MediaKind
import com.onegallery.sync.data.local.VideoThumbnailHelper
import com.onegallery.sync.data.onedrive.CloudThumbnailStaging
import com.onegallery.sync.sync.CloudSyncState
import com.onegallery.sync.sync.GalleryThumbnailCache

object GalleryThumbnailResolver {

    fun initialDisplayData(
        item: GalleryDisplayItem,
        mediaCacheRepository: MediaCacheRepository,
        style: GalleryThumbnailStyle = GalleryThumbnailStyle.Grid,
    ): Any? {
        val isVideo = item.kind == MediaKind.VIDEO
        val filmstripVideo = isVideo && style == GalleryThumbnailStyle.Filmstrip
        val gridFastThumb = style == GalleryThumbnailStyle.Grid
        val filmstripPhoto = style == GalleryThumbnailStyle.Filmstrip && !isVideo
        if (gridFastThumb || filmstripVideo || filmstripPhoto) {
            cachedDisplayableThumb(item, mediaCacheRepository)?.let { return it }
        }
        if (filmstripPhoto) {
            item.cachedPlaceholderThumb?.let { thumb ->
                if (mediaCacheRepository.isDisplayableGalleryThumbFile(thumb)) return thumb
            }
        }
        if (!filmstripVideo && !gridFastThumb) {
            item.localUri?.let { uri -> return uri }
        }
        if (gridFastThumb) {
            item.cachedPlaceholderThumb?.let { thumb ->
                if (mediaCacheRepository.isDisplayableGalleryThumbFile(thumb) &&
                    (!isVideo || VideoThumbnailHelper.isGalleryVideoThumbnailFile(thumb))
                ) {
                    return thumb
                }
            }
            cloudVideoCoilKey(item, forFilmstrip = false)?.let { return it }
            return null
        }
        if (!filmstripVideo) {
            item.localUri?.let { uri -> return uri }
        }
        cachedDisplayableThumb(item, mediaCacheRepository)?.let { return it }
        item.cachedPlaceholderThumb?.let { thumb ->
            if (mediaCacheRepository.isDisplayableGalleryThumbFile(thumb) &&
                (!isVideo || VideoThumbnailHelper.isGalleryVideoThumbnailFile(thumb))
            ) {
                return thumb
            }
        }
        cloudVideoCoilKey(item, forFilmstrip = filmstripVideo)?.let { return it }
        if (filmstripVideo) {
            return null
        }
        if (isVideo) return null
        item.cachedOriginal?.takeIf { it.isFile && it.length() > 0L }?.let { return it }
        return null
    }

    private fun cachedDisplayableThumb(
        item: GalleryDisplayItem,
        mediaCacheRepository: MediaCacheRepository,
    ): Any? {
        if (item.kind == MediaKind.VIDEO) {
            return item.resolvedGridVideoThumbFile(mediaCacheRepository)
        }
        return mediaCacheRepository.displayableThumbnailIfCached(
            item.canonicalPath,
            item.oneDriveItemId,
        )
    }

    fun isStaleDisplayData(
        item: GalleryDisplayItem,
        displayData: Any?,
        mediaCacheRepository: MediaCacheRepository,
    ): Boolean {
        val file = displayData as? java.io.File ?: return false
        if (mediaCacheRepository.isSyncFailurePlaceholderThumbnail(file)) {
            return item.localUri != null && item.kind != MediaKind.VIDEO
        }
        if (item.kind == MediaKind.VIDEO && !VideoThumbnailHelper.isGalleryVideoThumbnailFile(file)) {
            return true
        }
        return false
    }

    fun shouldShowResolvingSpinner(
        displayData: Any?,
        thumbnailCache: GalleryThumbnailCache?,
        item: GalleryDisplayItem,
        mediaCacheRepository: MediaCacheRepository? = null,
    ): Boolean {
        if (displayData is OneDriveCloudThumbnailKey) return false
        if (item.kind == MediaKind.VIDEO && displayData is android.net.Uri) return true
        if (displayData != null) return false
        if (thumbnailCache == null) return false
        if (item.kind == MediaKind.IMAGE) {
            if (mediaCacheRepository != null &&
                !item.hasBrowsableThumbnail(mediaCacheRepository)
            ) {
                return false
            }
            if (item.cloudState == CloudSyncState.CLOUD_ONLY ||
                item.cloudState == CloudSyncState.PENDING_DOWNLOAD
            ) {
                return false
            }
            if (item.needsCloudOriginalRecall()) return false
            return item.oneDriveItemId != null && item.localUri == null
        }
        return item.oneDriveItemId != null ||
            (item.kind == MediaKind.VIDEO && item.localUri != null)
    }

    suspend fun resolveGridVideoThumbnail(
        context: Context,
        item: GalleryDisplayItem,
        thumbnailCache: GalleryThumbnailCache?,
        mediaCacheRepository: MediaCacheRepository,
        sizePx: Int,
        diskCacheOnly: Boolean = false,
    ): Any? {
        if (item.kind != MediaKind.VIDEO) return null
        if (item.canBrowseFromMediaStore()) {
            GalleryThumbnailModels.loadGridVideoBitmapFast(context, item, sizePx)?.let { return it }
        }
        cachedDisplayableThumb(item, mediaCacheRepository)?.let { return it }
        if (diskCacheOnly) return null
        thumbnailCache?.ensureThumbnailCached(
            item.canonicalPath,
            preferCloudFirst = item.localUri == null && item.oneDriveItemId != null,
            cloudVideoAggressive = true,
            lightweightPrefetch = false,
            localSourcesOnly = false,
        )?.getOrNull()
            ?.takeIf { VideoThumbnailHelper.isGalleryVideoThumbnailFile(it) }
            ?.let { return it }
        if (item.localUri != null) {
            captureAndCommitLocalVideoThumb(context, item, mediaCacheRepository)?.let { return it }
            GalleryThumbnailModels.resolveGridModel(context, item, sizePx)?.let { model ->
                if (model !is android.net.Uri) return model
            }
            VideoThumbnailHelper.captureFromContentUri(
                context,
                item.localUri,
                strictFrames = false,
                quickFrameScan = false,
            )?.let { return it }
            return item.localUri
        }
        cloudVideoCoilKey(item, forFilmstrip = true)?.let { return it }
        cloudVideoCoilKey(item)?.let { return it }
        return null
    }

    private fun captureAndCommitLocalVideoThumb(
        context: Context,
        item: GalleryDisplayItem,
        mediaCacheRepository: MediaCacheRepository,
    ): java.io.File? {
        val uri = item.localUri ?: return null
        val staging = mediaCacheRepository.thumbStagingFile(item.canonicalPath)
        staging.delete()
        val captured = VideoThumbnailHelper.captureToFile(
            context = context,
            uri = uri,
            destination = staging,
            localMediaId = item.localMediaId,
            mediaStoreOnly = false,
            quickFrameScan = false,
        )
        if (!captured) {
            staging.delete()
            return null
        }
        val committed = CloudThumbnailStaging.commitGalleryVideoThumbnailIfValid(
            staging = staging,
            mediaCacheRepository = mediaCacheRepository,
            canonicalPath = item.canonicalPath,
            oneDriveItemId = item.oneDriveItemId,
            fromGraphPoster = false,
        )
        if (committed == null) {
            staging.delete()
        }
        return committed
    }

    suspend fun resolveForGrid(
        context: Context,
        item: GalleryDisplayItem,
        thumbnailCache: GalleryThumbnailCache?,
        mediaCacheRepository: MediaCacheRepository,
        sizePx: Int,
        style: GalleryThumbnailStyle = GalleryThumbnailStyle.Grid,
        diskCacheOnly: Boolean = false,
    ): Any? {
        val isVideo = item.kind == MediaKind.VIDEO
        val preferCloud = item.cloudState == CloudSyncState.CLOUD_ONLY ||
            item.cloudState == CloudSyncState.PENDING_DOWNLOAD
        val filmstripVideo = isVideo && style == GalleryThumbnailStyle.Filmstrip
        if (!isVideo &&
            style == GalleryThumbnailStyle.Grid &&
            preferCloud &&
            item.localUri == null
        ) {
            return cachedDisplayableThumb(item, mediaCacheRepository)
        }
        if (isVideo && style == GalleryThumbnailStyle.Grid) {
            return resolveGridVideoThumbnail(
                context,
                item,
                thumbnailCache,
                mediaCacheRepository,
                sizePx,
                diskCacheOnly,
            )
        }
        if (style == GalleryThumbnailStyle.Grid && item.canBrowseFromMediaStore()) {
            GalleryThumbnailModels.resolveGridModel(context, item, sizePx)?.let { model ->
                if (model !is android.net.Uri) return model
            }
        }
        cachedDisplayableThumb(item, mediaCacheRepository)?.let { return it }
        if (diskCacheOnly) return null
        if (filmstripVideo && item.localUri != null) {
            GalleryThumbnailModels.resolveFilmstripVideoModel(context, item, sizePx)?.let { return it }
        }
        if (isVideo && thumbnailCache != null) {
            val gridVideo = !filmstripVideo
            if (item.localUri != null) {
                thumbnailCache.ensureThumbnailCached(
                    item.canonicalPath,
                    preferCloudFirst = false,
                    localSourcesOnly = true,
                    cloudVideoAggressive = true,
                    lightweightPrefetch = false,
                ).getOrNull()
                    ?.takeIf { VideoThumbnailHelper.isGalleryVideoThumbnailFile(it) }
                    ?.let { return it }
            }
            if (gridVideo || filmstripVideo || preferCloud) {
                thumbnailCache.ensureThumbnailCached(
                    item.canonicalPath,
                    preferCloudFirst = item.localUri != null && preferCloud,
                    cloudSourcesOnly = !item.oneDriveItemId.isNullOrBlank() && item.localUri == null,
                    cloudVideoAggressive = true,
                    lightweightPrefetch = false,
                ).getOrNull()
                    ?.takeIf { VideoThumbnailHelper.isGalleryVideoThumbnailFile(it) }
                    ?.let { return it }
            }
        }
        if (item.localUri != null && !filmstripVideo) {
            GalleryThumbnailModels.resolveGridModel(context, item, sizePx)?.let { model ->
                if (isVideo || model !is android.net.Uri) return model
            }
            if (isVideo) {
                return item.localUri
            }
        }
        if (filmstripVideo) {
            cloudVideoCoilKey(item, forFilmstrip = true)?.let { return it }
            return null
        }
        thumbnailCache?.ensureThumbnailCached(
            item.canonicalPath,
            preferCloudFirst = preferCloud,
            cloudSourcesOnly = isVideo && preferCloud && !item.oneDriveItemId.isNullOrBlank(),
            cloudVideoAggressive = isVideo && (preferCloud || filmstripVideo),
        )?.getOrNull()
            ?.takeIf {
                if (isVideo) {
                    VideoThumbnailHelper.isGalleryVideoThumbnailFile(it)
                } else {
                    mediaCacheRepository.isDisplayableGalleryThumbFile(it)
                }
            }
            ?.let { return it }
        if (isVideo) {
            return cloudVideoCoilKey(item)
        }
        if (style == GalleryThumbnailStyle.Grid && preferCloud && item.localUri == null) {
            return null
        }
        return item.thumbnailModel
    }

    fun cloudVideoCoilKey(
        item: GalleryDisplayItem,
        forFilmstrip: Boolean = false,
    ): OneDriveCloudThumbnailKey? {
        if (item.kind != MediaKind.VIDEO) return null
        val itemId = item.oneDriveItemId?.takeIf { it.isNotBlank() } ?: return null
        if (!forFilmstrip &&
            item.kind != MediaKind.VIDEO &&
            item.localUri != null &&
            item.cloudState != CloudSyncState.CLOUD_ONLY &&
            item.cloudState != CloudSyncState.PENDING_DOWNLOAD
        ) {
            return null
        }
        return OneDriveCloudThumbnailKey(item.canonicalPath, itemId)
    }
}

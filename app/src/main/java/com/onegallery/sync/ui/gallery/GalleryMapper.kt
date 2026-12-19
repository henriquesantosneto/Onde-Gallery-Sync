package com.onegallery.sync.ui.gallery

import android.net.Uri
import com.onegallery.sync.data.local.LocalMediaItem
import com.onegallery.sync.data.local.LocalMediaRepository
import com.onegallery.sync.data.local.MediaCacheRepository
import com.onegallery.sync.data.local.MediaKind
import com.onegallery.sync.sync.PendingDeleteTarget
import com.onegallery.sync.sync.SyncPaths
import com.onegallery.sync.data.local.db.SyncMetadataEntity
import com.onegallery.sync.sync.CloudSyncState
import java.io.File

object GalleryMapper {
    val VIDEO_EXTENSIONS = setOf("mp4", "mkv", "webm", "mov", "3gp", "avi", "m4v")
    val IMAGE_EXTENSIONS = setOf(
        "jpg", "jpeg", "png", "webp", "heic", "heif", "gif", "bmp", "tif", "tiff", "dng", "raw",
    )
    val AUDIO_EXTENSIONS = setOf(
        "opus", "ogg", "oga", "mp3", "m4a", "aac", "wav", "flac", "amr", "3ga", "aiff", "aif", "wma",
    )
    val DOCUMENT_EXTENSIONS = setOf(
        "pdf", "doc", "docx", "xls", "xlsx", "ppt", "pptx", "txt", "zip", "rar", "apk",
    )

    private val videoExtensions = VIDEO_EXTENSIONS
    private val imageExtensions = IMAGE_EXTENSIONS
    private val audioExtensions = AUDIO_EXTENSIONS

    fun isVideoFileName(displayName: String): Boolean {
        return fileExtension(displayName) in videoExtensions
    }

    fun isAudioFileName(displayName: String): Boolean {
        return fileExtension(displayName) in audioExtensions
    }

    /** Tipos para os quais faz sentido baixar/gerar miniatura (foto ou vídeo). */
    fun supportsGeneratedThumbnail(displayName: String): Boolean {
        val ext = fileExtension(displayName)
        if (ext in imageExtensions || ext in videoExtensions) return true
        if (ext in audioExtensions) return false
        // Extensão desconhecida: tenta só se parecer imagem/vídeo pelo nome
        return ext.isNotBlank() && ext !in documentLikeExtensions
    }

    private val documentLikeExtensions = DOCUMENT_EXTENSIONS

    /** Predicado SQL: `LOWER(displayName) LIKE '%.ext'` para estatísticas do índice (Room). */
    fun sqlDisplayNameExtensionMatch(extensions: Collection<String>): String =
        extensions.joinToString(separator = " OR ") { ext ->
            "LOWER(displayName) LIKE '%.${ext.lowercase()}'"
        }

    private fun fileExtension(displayName: String): String =
        displayName.substringAfterLast('.', "").lowercase()

    fun toDisplayItem(
        entity: SyncMetadataEntity,
        mediaCacheRepository: MediaCacheRepository,
        localMediaRepository: LocalMediaRepository? = null,
        forIndexBuild: Boolean = false,
    ): GalleryDisplayItem {
        val kind = if (isVideoFileName(entity.displayName)) MediaKind.VIDEO else MediaKind.IMAGE
        val localUri = effectiveBrowseLocalUri(
            entity,
            kind,
            localMediaRepository,
            verifyOnDisk = !forIndexBuild,
        )
        val cached = entity.cachedFilePath?.let { path -> File(path) }
            ?.takeIf { it.isFile && it.length() > 0L }
        val placeholderThumb = if (forIndexBuild) {
            mediaCacheRepository.thumbnailFileForIndexBuild(
                entity.canonicalPath,
                entity.oneDriveItemId,
            )
        } else when {
            kind == MediaKind.IMAGE && localUri != null ->
                mediaCacheRepository.galleryThumbnailResolved(
                    entity.canonicalPath,
                    entity.oneDriveItemId,
                    requireVideoAcceptable = false,
                )
            else ->
                mediaCacheRepository.galleryThumbnailResolved(
                    entity.canonicalPath,
                    entity.oneDriveItemId,
                    requireVideoAcceptable = kind == MediaKind.VIDEO,
                )
        }
        val cloudBacked = !entity.oneDriveItemId.isNullOrBlank() ||
            entity.cloudState == CloudSyncState.CLOUD_ONLY ||
            entity.cloudState == CloudSyncState.PENDING_DOWNLOAD
        val hasThumb = if (forIndexBuild) {
            val fileReady = placeholderThumb != null &&
                placeholderThumb.isFile &&
                placeholderThumb.length() >= 128L
            when (kind) {
                MediaKind.VIDEO ->
                    fileReady ||
                        (!cloudBacked &&
                            localUri != null &&
                            videoEntityAllowsLocalBrowseThumb(entity) &&
                            videoEntityHasLocalCopy(entity))
                else ->
                    fileReady || (localUri != null && imageEntityAllowsLocalBrowseGrid(entity))
            }
        } else when (kind) {
            MediaKind.VIDEO ->
                (placeholderThumb != null &&
                    com.onegallery.sync.data.local.VideoThumbnailHelper
                        .isDisplayableVideoThumbnailFile(placeholderThumb)) ||
                    (!cloudBacked &&
                        localUri != null &&
                        videoEntityAllowsLocalBrowseThumb(entity) &&
                        videoEntityHasLocalCopy(entity))
            else ->
                (placeholderThumb != null &&
                    mediaCacheRepository.isDisplayableGalleryThumbFile(placeholderThumb) &&
                    !mediaCacheRepository.isSyncFailurePlaceholderThumbnail(placeholderThumb)) ||
                    (localUri != null && imageEntityAllowsLocalBrowseGrid(entity))
        }
        val sort = entity.capturedAtSeconds?.takeIf { it > 0L }
            ?: entity.remoteModifiedAt?.takeIf { it > 0L }
            ?: entity.localModifiedAt?.takeIf { it > 0L }
            ?: 0L
        return GalleryDisplayItem(
            canonicalPath = entity.canonicalPath,
            displayName = entity.displayName,
            albumName = resolveDisplayAlbumName(entity),
            kind = kind,
            cloudState = entity.cloudState,
            localMediaId = entity.localMediaId,
            oneDriveItemId = entity.oneDriveItemId,
            pendingDeleteTarget = entity.pendingDeleteTarget,
            localUri = localUri,
            cachedOriginal = cached,
            cachedPlaceholderThumb = placeholderThumb,
            sortTimestamp = sort,
            locationLabel = entity.locationLabel,
            latitude = entity.latitude,
            longitude = entity.longitude,
            videoDurationMs = entity.videoDurationMs,
            localReleasedForSpace = entity.localReleasedForSpace,
            showInBrowseGrid = computeShowInBrowseGrid(
                kind = kind,
                localUri = localUri,
                cachedOriginal = cached,
                localMediaId = entity.localMediaId,
                localReleasedForSpace = entity.localReleasedForSpace,
                oneDriveItemId = entity.oneDriveItemId,
                cloudState = entity.cloudState,
                hasThumb = hasThumb,
            ),
        )
    }

    /** URI local só conta na grade se o arquivo ainda está no aparelho (não só na nuvem). */
    fun effectiveBrowseLocalUri(
        entity: SyncMetadataEntity,
        kind: MediaKind,
        localMediaRepository: LocalMediaRepository?,
        verifyOnDisk: Boolean = true,
    ): android.net.Uri? {
        if (entity.localReleasedForSpace) return null
        if (entity.cloudState == CloudSyncState.CLOUD_ONLY ||
            entity.cloudState == CloudSyncState.PENDING_DOWNLOAD
        ) {
            return null
        }
        return GalleryLocalContentUri.resolve(entity, kind, localMediaRepository, verifyOnDisk)
    }

    private fun videoEntityAllowsLocalBrowseThumb(entity: SyncMetadataEntity): Boolean {
        if (entity.localReleasedForSpace) return false
        if (entity.cloudState == CloudSyncState.CLOUD_ONLY ||
            entity.cloudState == CloudSyncState.PENDING_DOWNLOAD
        ) {
            return false
        }
        return true
    }

    private fun videoEntityHasLocalCopy(entity: SyncMetadataEntity): Boolean {
        if (entity.cloudState == CloudSyncState.LOCAL_ONLY ||
            entity.oneDriveItemId.isNullOrBlank()
        ) {
            return true
        }
        val cached = entity.cachedFilePath?.let { path -> java.io.File(path) }
            ?.takeIf { it.isFile && it.length() > 0L }
        return cached != null
    }

    private fun imageEntityAllowsLocalBrowseGrid(entity: SyncMetadataEntity): Boolean {
        if (entity.localReleasedForSpace) return false
        if (entity.cloudState == CloudSyncState.CLOUD_ONLY ||
            entity.cloudState == CloudSyncState.PENDING_DOWNLOAD
        ) {
            return false
        }
        return true
    }

    private fun computeShowInBrowseGrid(
        kind: MediaKind,
        localUri: Uri?,
        cachedOriginal: File?,
        localMediaId: Long?,
        localReleasedForSpace: Boolean,
        oneDriveItemId: String?,
        cloudState: CloudSyncState,
        hasThumb: Boolean,
    ): Boolean {
        val cloudBacked = !oneDriveItemId.isNullOrBlank() ||
            cloudState == CloudSyncState.CLOUD_ONLY ||
            cloudState == CloudSyncState.PENDING_DOWNLOAD
        if (kind == MediaKind.VIDEO || cloudBacked) {
            return hasThumb
        }
        if (hasThumb) return true
        if (localUri != null) return true
        if (cachedOriginal != null) return true
        if (localMediaId != null && !localReleasedForSpace && oneDriveItemId.isNullOrBlank()) {
            return true
        }
        return cloudState != CloudSyncState.LOCAL_ONLY
    }

    private fun resolveDisplayAlbumName(entity: SyncMetadataEntity): String {
        return GalleryAlbumKeys.forEntity(entity)
    }

    /** MediaStore antes do sync indexar a linha no Room. */
    fun toDisplayItemFromLocal(
        item: LocalMediaItem,
        mediaCacheRepository: MediaCacheRepository,
    ): GalleryDisplayItem {
        val canonical = SyncPaths.canonicalFromLocal(item)
        val kind = if (isVideoFileName(item.displayName)) MediaKind.VIDEO else MediaKind.IMAGE
        val placeholderThumb = if (kind == MediaKind.VIDEO) {
            mediaCacheRepository.galleryThumbnailResolved(canonical, null, requireVideoAcceptable = true)
        } else {
            mediaCacheRepository.displayableThumbnailIfCached(canonical, null)
        }
        val sort = item.dateTakenSeconds?.takeIf { it > 0L }
            ?: item.dateAddedSeconds.takeIf { it > 0L }
            ?: item.dateModifiedSeconds.takeIf { it > 0L }
            ?: 0L
        return GalleryDisplayItem(
            canonicalPath = canonical,
            displayName = item.displayName,
            albumName = SyncPaths.folderAlbumName(
                canonicalPath = canonical,
                relativePath = item.relativePath,
                bucketDisplayName = item.bucketDisplayName,
            ),
            kind = kind,
            cloudState = CloudSyncState.LOCAL_ONLY,
            localMediaId = item.id,
            oneDriveItemId = null,
            pendingDeleteTarget = PendingDeleteTarget.NONE,
            localUri = item.uri,
            cachedOriginal = null,
            cachedPlaceholderThumb = placeholderThumb,
            sortTimestamp = sort,
            locationLabel = null,
            latitude = item.latitude,
            longitude = item.longitude,
            videoDurationMs = item.durationMs,
            localReleasedForSpace = false,
            showInBrowseGrid = kind != MediaKind.VIDEO ||
                placeholderThumb != null ||
                item.uri != null,
        )
    }

    /** Tamanho efetivo por linha: local se existir, senão remoto (evita somar os dois). */
    private const val SQL_EFFECTIVE_SIZE_BYTES = """
        CASE
            WHEN localSizeBytes IS NOT NULL AND localSizeBytes > 0 THEN localSizeBytes
            WHEN remoteSizeBytes IS NOT NULL AND remoteSizeBytes > 0 THEN remoteSizeBytes
            ELSE 0
        END
    """

    /** SQL agregado para [com.onegallery.sync.data.local.db.SyncIndexStatsRow] (Room RawQuery). */
    fun buildSyncIndexStatsSql(): String {
        val video = sqlDisplayNameExtensionMatch(VIDEO_EXTENSIONS)
        val image = sqlDisplayNameExtensionMatch(IMAGE_EXTENSIONS)
        val audio = sqlDisplayNameExtensionMatch(AUDIO_EXTENSIONS)
        val document = sqlDisplayNameExtensionMatch(DOCUMENT_EXTENSIONS)
        val notVideo = "NOT ($video)"
        val notVideoImage = "$notVideo AND NOT ($image)"
        val notVideoImageAudio = "$notVideoImage AND NOT ($audio)"
        val size = SQL_EFFECTIVE_SIZE_BYTES.trim()
        fun countWhen(condition: String) =
            "CAST(COALESCE(SUM(CASE WHEN $condition THEN 1 ELSE 0 END), 0) AS INTEGER)"
        fun bytesWhen(condition: String) =
            "COALESCE(SUM(CASE WHEN $condition THEN $size ELSE 0 END), 0)"
        return """
            SELECT
                COUNT(*) AS total,
                ${countWhen("localMediaId IS NOT NULL")} AS withLocal,
                ${countWhen("cloudState = 'SYNCED'")} AS synced,
                ${countWhen("cloudState = 'PENDING_UPLOAD'")} AS pendingUpload,
                ${countWhen("cloudState = 'PENDING_DOWNLOAD'")} AS pendingDownload,
                ${countWhen("cloudState = 'CLOUD_ONLY'")} AS cloudOnly,
                ${countWhen("cloudState = 'LOCAL_ONLY'")} AS localOnly,
                ${countWhen("cloudState = 'ERROR'")} AS errors,
                ${countWhen("cloudState = 'CONFLICT' OR pendingDeleteTarget != 'NONE'")} AS conflicts,
                ${countWhen("cloudState = 'ERROR' OR cloudState = 'CONFLICT' OR (lastError IS NOT NULL AND TRIM(lastError) != '')")} AS attention,
                ${countWhen("$notVideo AND ($image)")} AS images,
                ${countWhen("($video)")} AS videos,
                ${countWhen("$notVideoImage AND ($audio)")} AS audio,
                ${countWhen("$notVideoImageAudio AND ($document)")} AS documents,
                ${countWhen("$notVideoImageAudio AND NOT ($document)")} AS otherTypes,
                ${bytesWhen("1")} AS totalBytes,
                ${bytesWhen("$notVideo AND ($image)")} AS imageBytes,
                ${bytesWhen("($video)")} AS videoBytes,
                ${bytesWhen("$notVideoImage AND ($audio)")} AS audioBytes,
                ${bytesWhen("$notVideoImageAudio AND ($document)")} AS documentBytes,
                ${bytesWhen("$notVideoImageAudio AND NOT ($document)")} AS otherTypeBytes
            FROM sync_metadata
        """.trimIndent()
    }
}

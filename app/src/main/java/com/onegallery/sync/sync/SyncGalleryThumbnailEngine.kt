package com.onegallery.sync.sync

import com.onegallery.sync.data.local.db.SyncMetadataDao
import com.onegallery.sync.ui.gallery.AlbumCoverThumbnailPlanner
import kotlinx.coroutines.yield

/**
 * Motor único de miniaturas da galeria OneDrive: local + nuvem no mesmo fluxo,
 * prioridade vídeo/recentes, capas de álbum, esgotamento do índice.
 */
internal interface SyncGalleryThumbnailEngineHost : ThumbnailSyncPipelineHost {
    suspend fun runCompleteThumbnailPrefetchBeforeMetadata(): Int
    suspend fun runMissingThumbnailPrefetchUnified(
        rows: List<com.onegallery.sync.data.local.db.SyncMetadataEntity>,
        progressHeadline: String,
        publishUi: Boolean,
        localSourcesOnly: Boolean = false,
        cloudSourcesOnly: Boolean = false,
    ): Int
}

internal class SyncGalleryThumbnailEngine(
    private val syncMetadataDao: SyncMetadataDao,
    private val mediaCacheRepository: com.onegallery.sync.data.local.MediaCacheRepository,
    private val thumbnails: GalleryThumbnailService,
    private val host: SyncGalleryThumbnailEngineHost,
) {
    suspend fun runPostSyncGalleryThumbnails() {
        host.ensureNotCancelled()
        host.ensureAllLocalMediaPresentInIndex()
        host.ensureThumbnailOverallProgress()
        yield()
        val missing = syncMetadataDao.getAll()
            .asSequence()
            .filter { row ->
                thumbnails.canBuildThumbnail(row) &&
                    thumbnails.needsThumbnailPrefetch(row)
            }
            .sortedWith(missingThumbnailPrefetchComparator)
            .toList()
        val remoteRows = missing.filter {
            !thumbnails.hasLocalThumbnailSource(it) && !it.oneDriveItemId.isNullOrBlank()
        }
        if (remoteRows.isNotEmpty() && host.isOnline() && host.isOneDriveGraphMode()) {
            host.setSyncProgress(
                SyncProgressPhase.PREFETCH_THUMBNAILS,
                "Miniaturas do ${host.cloudServiceName()}…",
                host.thumbnailOverallProgressDetail(),
                alsoUpdateLastMessage = false,
            )
            host.withThumbnailPrefetchUi {
                host.runMissingThumbnailPrefetchUnified(
                    rows = remoteRows.take(REMOTE_PASS_CAP),
                    progressHeadline = "Miniaturas do ${host.cloudServiceName()}…",
                    publishUi = true,
                    cloudSourcesOnly = true,
                )
            }
            host.clearActiveSyncItems()
            host.trimThumbnailRunQueueUi()
            host.notifyGalleryDisplayRefresh()
        }
        host.ensureNotCancelled()
        val coverPaths = AlbumCoverThumbnailPlanner.coverPathsNeedingThumbnail(
            syncMetadataDao.getAll(),
            mediaCacheRepository,
        )
        if (coverPaths.isNotEmpty()) {
            val coverRows = coverPaths.mapNotNull { syncMetadataDao.getByCanonicalPath(it) }
            if (coverRows.isNotEmpty()) {
                host.setSyncProgress(
                    SyncProgressPhase.PREFETCH_THUMBNAILS,
                    "Capas dos álbuns…",
                    host.thumbnailOverallProgressDetail(),
                    alsoUpdateLastMessage = false,
                )
                host.withThumbnailPrefetchUi {
                    host.runMissingThumbnailPrefetchUnified(
                        rows = coverRows,
                        progressHeadline = "Capas dos álbuns…",
                        publishUi = true,
                    )
                }
            }
        }
        host.ensureNotCancelled()
        ThumbnailSyncPipeline(
            syncMetadataDao,
            mediaCacheRepository,
            thumbnails,
            host,
        ).materializeNonVisualThumbnails()
        host.setSyncProgress(
            SyncProgressPhase.PREFETCH_THUMBNAILS,
            "Baixando miniaturas…",
            host.thumbnailOverallProgressDetail(),
            alsoUpdateLastMessage = false,
        )
    }

    companion object {
        const val LOCAL_PASS_CAP = 1_200
        const val REMOTE_PASS_CAP = 400
        const val FIRST_PASS_CAP = LOCAL_PASS_CAP
    }
}

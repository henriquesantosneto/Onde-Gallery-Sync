package com.onegallery.sync.sync

import com.onegallery.sync.data.local.db.SyncMetadataDao
import com.onegallery.sync.data.local.db.forEachPage
import com.onegallery.sync.data.local.db.loadAllPaged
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
    suspend fun runPostSyncGalleryThumbnails(quietUi: Boolean = false) {
        host.ensureNotCancelled()
        host.ensureAllLocalMediaPresentInIndex()
        val publishUi = !quietUi || host.longTaskWaitPublishesUi()
        if (publishUi) host.ensureThumbnailOverallProgress()
        yield()
        val missing = ArrayList<com.onegallery.sync.data.local.db.SyncMetadataEntity>()
        syncMetadataDao.forEachPage { page ->
            page.filterTo(missing) { row ->
                thumbnails.canBuildThumbnail(row) &&
                    thumbnails.needsThumbnailPrefetch(row)
            }
        }
        missing.sortWith(missingThumbnailPrefetchComparator)
        val remoteRows = missing.filter {
            !thumbnails.hasLocalThumbnailSource(it) && !it.oneDriveItemId.isNullOrBlank()
        }
        if (remoteRows.isNotEmpty() && host.isOnline() && host.isOneDriveGraphMode()) {
            if (publishUi) {
                host.setSyncProgress(
                    SyncProgressPhase.PREFETCH_THUMBNAILS,
                    "Miniaturas do ${host.cloudServiceName()}…",
                    host.thumbnailOverallProgressDetail(),
                    alsoUpdateLastMessage = false,
                )
            }
            val remotePass: suspend () -> Unit = {
                host.runMissingThumbnailPrefetchUnified(
                    rows = remoteRows.take(REMOTE_PASS_CAP),
                    progressHeadline = "Miniaturas do ${host.cloudServiceName()}…",
                    publishUi = publishUi,
                    cloudSourcesOnly = true,
                )
            }
            if (!publishUi) remotePass() else host.withThumbnailPrefetchUi { remotePass() }
            if (publishUi) {
                host.clearActiveSyncItems()
                host.trimThumbnailRunQueueUi()
            }
            host.notifyGalleryDisplayRefresh()
        }
        host.ensureNotCancelled()
        val coverPaths = AlbumCoverThumbnailPlanner.coverPathsNeedingThumbnail(
            syncMetadataDao.loadAllPaged(),
            mediaCacheRepository,
        )
        if (coverPaths.isNotEmpty()) {
            val coverRows = coverPaths.mapNotNull { syncMetadataDao.getByCanonicalPath(it) }
            if (coverRows.isNotEmpty()) {
                if (publishUi) {
                    host.setSyncProgress(
                        SyncProgressPhase.PREFETCH_THUMBNAILS,
                        "Capas dos álbuns…",
                        host.thumbnailOverallProgressDetail(),
                        alsoUpdateLastMessage = false,
                    )
                }
                val coverPass: suspend () -> Unit = {
                    host.runMissingThumbnailPrefetchUnified(
                        rows = coverRows,
                        progressHeadline = "Capas dos álbuns…",
                        publishUi = publishUi,
                    )
                }
                if (!publishUi) coverPass() else host.withThumbnailPrefetchUi { coverPass() }
            }
        }
        host.ensureNotCancelled()
        ThumbnailSyncPipeline(
            syncMetadataDao,
            mediaCacheRepository,
            thumbnails,
            host,
        ).materializeNonVisualThumbnails()
        if (publishUi) {
            host.setSyncProgress(
                SyncProgressPhase.PREFETCH_THUMBNAILS,
                "Baixando miniaturas…",
                host.thumbnailOverallProgressDetail(),
                alsoUpdateLastMessage = false,
            )
        }
    }

    companion object {
        const val LOCAL_PASS_CAP = 1_200
        const val REMOTE_PASS_CAP = 400
        const val FIRST_PASS_CAP = LOCAL_PASS_CAP
    }
}

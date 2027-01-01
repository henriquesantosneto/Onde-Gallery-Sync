package com.onegallery.sync.sync

import com.onegallery.sync.data.local.db.SyncMetadataDao
import com.onegallery.sync.data.local.db.loadAllPaged
import com.onegallery.sync.data.local.db.SyncMetadataEntity
import com.onegallery.sync.ui.gallery.AlbumCoverThumbnailPlanner
import com.onegallery.sync.ui.gallery.GalleryMapper
import kotlinx.coroutines.yield
internal interface ThumbnailSyncPipelineHost {
    suspend fun ensureNotCancelled()
    suspend fun setSyncProgress(
        phase: SyncProgressPhase,
        headline: String,
        detail: String,
        alsoUpdateLastMessage: Boolean,
    )
    suspend fun publishFullPendingThumbnailQueueToUi(): Int
    suspend fun trimThumbnailRunQueueUi(): Int
    fun clearActiveSyncItems()
    suspend fun notifyGalleryDisplayRefresh()
    suspend fun warmLocalItemsForThumbnailPass()
    suspend fun ensureAllLocalMediaPresentInIndex()
    suspend fun <T> withThumbnailPrefetchUi(block: suspend () -> T): T
    suspend fun runMissingThumbnailPrefetch(
        rows: List<SyncMetadataEntity>,
        honorSyncCancel: Boolean,
        parallelSlots: Int,
        localSourcesOnly: Boolean,
        cloudSourcesOnly: Boolean,
        progressHeadline: String,
        publishUi: Boolean,
    ): Int
    fun isOnline(): Boolean
    fun isOneDriveGraphMode(): Boolean
    fun cloudServiceName(): String
    suspend fun ensureThumbnailOverallProgress()
    fun thumbnailOverallDone(): Int
    fun thumbnailOverallTotal(): Int
    fun thumbnailOverallProgressDetail(): String
    fun longTaskWaitPublishesUi(): Boolean
}

/** Levas de prefetch durante o sync (local → capas → nuvem → não-visuais). */
internal class ThumbnailSyncPipeline(
    private val syncMetadataDao: SyncMetadataDao,
    private val mediaCacheRepository: com.onegallery.sync.data.local.MediaCacheRepository,
    private val thumbnails: GalleryThumbnailService,
    private val host: ThumbnailSyncPipelineHost,
) {
    suspend fun ensureLocalMediaThumbnailsEarly(
        maxPerRun: Int = LOCAL_THUMB_EARLY_POST_SYNC_MAX,
        showProgress: Boolean = true,
    ) {
        host.ensureNotCancelled()
        if (showProgress) {
            host.ensureThumbnailOverallProgress()
            host.setSyncProgress(
                SyncProgressPhase.PREFETCH_THUMBNAILS,
                "Miniaturas locais no cache…",
                host.thumbnailOverallProgressDetail(),
                alsoUpdateLastMessage = false,
            )
        }
        yield()
        val rows = syncMetadataDao.loadAllPaged()
            .asSequence()
            .filter { row ->
                thumbnails.canBuildThumbnail(row) &&
                    thumbnails.hasLocalThumbnailSource(row) &&
                    thumbnails.needsThumbnailPrefetch(row)
            }
            .sortedWith(missingThumbnailPrefetchComparator)
            .take(maxPerRun)
            .toList()
        if (rows.isEmpty()) {
            if (showProgress) {
                host.setSyncProgress(
                    SyncProgressPhase.PREFETCH_THUMBNAILS,
                    "Miniaturas locais",
                    host.thumbnailOverallProgressDetail(),
                    alsoUpdateLastMessage = false,
                )
            }
            return
        }
        host.warmLocalItemsForThumbnailPass()
        if (showProgress) {
            host.setSyncProgress(
                SyncProgressPhase.PREFETCH_THUMBNAILS,
                "Miniaturas locais…",
                host.thumbnailOverallProgressDetail(),
                alsoUpdateLastMessage = false,
            )
        }
        host.withThumbnailPrefetchUi {
            host.runMissingThumbnailPrefetch(
                rows,
                honorSyncCancel = true,
                parallelSlots = PARALLEL_THUMB_PREFETCH,
                localSourcesOnly = true,
                cloudSourcesOnly = false,
                progressHeadline = "Miniaturas locais no cache…",
                publishUi = showProgress,
            )
        }
        if (showProgress) {
            host.clearActiveSyncItems()
            host.trimThumbnailRunQueueUi()
            host.setSyncProgress(
                SyncProgressPhase.PREFETCH_THUMBNAILS,
                "Miniaturas locais concluídas",
                host.thumbnailOverallProgressDetail(),
                alsoUpdateLastMessage = false,
            )
        }
        host.notifyGalleryDisplayRefresh()
    }

    suspend fun ensureCloudThumbnailsPrefetch(
        maxPerRun: Int = CLOUD_THUMB_PREFETCH_MAX_PER_PASS,
    ) {
        host.ensureNotCancelled()
        if (!host.isOnline() || !host.isOneDriveGraphMode()) return
        host.ensureThumbnailOverallProgress()
        host.setSyncProgress(
            SyncProgressPhase.PREFETCH_THUMBNAILS,
            "Preparando fila ${host.cloudServiceName()}…",
            host.thumbnailOverallProgressDetail(),
            alsoUpdateLastMessage = false,
        )
        yield()
        val rows = syncMetadataDao.loadAllPaged()
            .asSequence()
            .filter { row ->
                !row.oneDriveItemId.isNullOrBlank() &&
                    thumbnails.canBuildThumbnail(row) &&
                    thumbnails.needsThumbnailPrefetch(row)
            }
            .sortedWith(missingThumbnailPrefetchComparator)
            .take(maxPerRun)
            .toList()
        if (rows.isEmpty()) return
        host.setSyncProgress(
            SyncProgressPhase.PREFETCH_THUMBNAILS,
            "Miniaturas do ${host.cloudServiceName()}…",
            host.thumbnailOverallProgressDetail(),
            alsoUpdateLastMessage = false,
        )
        host.withThumbnailPrefetchUi {
            host.runMissingThumbnailPrefetch(
                rows,
                honorSyncCancel = true,
                parallelSlots = PARALLEL_THUMB_PREFETCH,
                localSourcesOnly = false,
                cloudSourcesOnly = true,
                progressHeadline = "Miniaturas do ${host.cloudServiceName()}…",
                publishUi = true,
            )
        }
        host.clearActiveSyncItems()
        host.trimThumbnailRunQueueUi()
        host.setSyncProgress(
            SyncProgressPhase.PREFETCH_THUMBNAILS,
            "Miniaturas do ${host.cloudServiceName()}",
            host.thumbnailOverallProgressDetail(),
            alsoUpdateLastMessage = false,
        )
        host.notifyGalleryDisplayRefresh()
    }

    /** Local + Graph no mesmo item (vídeo sync que falhou no aparelho tenta OneDrive). */
    suspend fun ensureUnifiedGalleryThumbnailPrefetch(
        maxPerRun: Int = SyncGalleryThumbnailEngine.FIRST_PASS_CAP,
    ) {
        host.ensureNotCancelled()
        if (!host.isOnline() || !host.isOneDriveGraphMode()) return
        host.ensureThumbnailOverallProgress()
        host.setSyncProgress(
            SyncProgressPhase.PREFETCH_THUMBNAILS,
            "Miniaturas na galeria…",
            host.thumbnailOverallProgressDetail(),
            alsoUpdateLastMessage = false,
        )
        yield()
        val rows = syncMetadataDao.loadAllPaged()
            .asSequence()
            .filter { row ->
                thumbnails.canBuildThumbnail(row) &&
                    thumbnails.needsThumbnailPrefetch(row)
            }
            .sortedWith(missingThumbnailPrefetchComparator)
            .take(maxPerRun)
            .toList()
        if (rows.isEmpty()) {
            host.setSyncProgress(
                SyncProgressPhase.PREFETCH_THUMBNAILS,
                "Miniaturas",
                host.thumbnailOverallProgressDetail(),
                alsoUpdateLastMessage = false,
            )
            return
        }
        host.setSyncProgress(
            SyncProgressPhase.PREFETCH_THUMBNAILS,
            "Miniaturas na galeria…",
            host.thumbnailOverallProgressDetail(),
            alsoUpdateLastMessage = false,
        )
        host.withThumbnailPrefetchUi {
            host.runMissingThumbnailPrefetch(
                rows,
                honorSyncCancel = true,
                parallelSlots = ThumbnailPrefetchRunner.adaptiveParallelSlots(PARALLEL_THUMB_PREFETCH),
                localSourcesOnly = false,
                cloudSourcesOnly = false,
                progressHeadline = "Miniaturas na galeria…",
                publishUi = true,
            )
        }
        host.clearActiveSyncItems()
        host.trimThumbnailRunQueueUi()
        host.setSyncProgress(
            SyncProgressPhase.PREFETCH_THUMBNAILS,
            "Miniaturas na galeria",
            host.thumbnailOverallProgressDetail(),
            alsoUpdateLastMessage = false,
        )
        host.notifyGalleryDisplayRefresh()
    }

    suspend fun ensureAlbumCoverThumbnails(parallelThumbnails: Int) {
        host.ensureNotCancelled()
        host.ensureThumbnailOverallProgress()
        val paths = AlbumCoverThumbnailPlanner.coverPathsNeedingThumbnail(
            syncMetadataDao.loadAllPaged(),
            mediaCacheRepository,
        )
        if (paths.isEmpty()) return
        val rows = paths.mapNotNull { syncMetadataDao.getByCanonicalPath(it) }
        if (rows.isEmpty()) return
        host.setSyncProgress(
            SyncProgressPhase.PREFETCH_THUMBNAILS,
            "Capas dos álbuns…",
            host.thumbnailOverallProgressDetail(),
            alsoUpdateLastMessage = false,
        )
        host.withThumbnailPrefetchUi {
            host.runMissingThumbnailPrefetch(
                rows,
                honorSyncCancel = true,
                parallelSlots = parallelThumbnails,
                localSourcesOnly = false,
                cloudSourcesOnly = false,
                progressHeadline = "Capas dos álbuns…",
                publishUi = true,
            )
        }
    }

    suspend fun materializeNonVisualThumbnails() {
        val rows = syncMetadataDao.loadAllPaged().filter { row ->
            mediaCacheRepository.thumbnailIfCached(row.canonicalPath, row.oneDriveItemId) == null &&
                !GalleryMapper.supportsGeneratedThumbnail(row.displayName) &&
                (
                    row.oneDriveItemId != null || row.localMediaId != null ||
                        !row.localContentUri.isNullOrBlank() || !row.cachedFilePath.isNullOrBlank()
                    )
        }
        if (rows.isEmpty()) return
        rows.forEach { row ->
            thumbnails.persistMinimalPlaceholderThumbnail(row)
        }
    }

    suspend fun giveUpStubbornThumbnailsBatch(
        maxItems: Int,
        onPlaceholderSaved: (SyncMetadataEntity) -> Unit,
    ): Int {
        val stubborn = syncMetadataDao.loadAllPaged()
            .asSequence()
            .filter { row -> thumbnails.readyToClassifyImpossible(row) }
            .sortedWith(missingThumbnailPrefetchComparator)
            .take(maxItems)
            .toList()
        if (stubborn.isEmpty()) return 0
        var saved = 0
        stubborn.forEach { row ->
            if (GalleryMapper.isVideoFileName(row.displayName)) {
                thumbnails.parkVideoThumbnailForScheduledRetry(row)
                onPlaceholderSaved(row)
                saved++
            } else {
                thumbnails.persistMinimalPlaceholderThumbnail(row)?.let {
                    onPlaceholderSaved(row)
                    saved++
                }
            }
        }
        return saved
    }

    companion object {
        const val LOCAL_THUMB_EARLY_DURING_SYNC_MAX = 800
        const val LOCAL_THUMB_EARLY_POST_SYNC_MAX = 1_200
        const val PARALLEL_THUMB_PREFETCH = 8
        const val CLOUD_THUMB_PREFETCH_MAX_PER_PASS = 2_000
    }
}

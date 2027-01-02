package com.onegallery.sync.sync

import android.os.Process
import com.onegallery.sync.data.local.db.SyncMetadataEntity
import com.onegallery.sync.ui.gallery.GalleryGridScrollGate
import com.onegallery.sync.ui.gallery.GalleryMapper
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.ensureActive

internal interface ThumbnailPrefetchHost {
    val thumbnailPrefetchBlocking: kotlinx.coroutines.CoroutineDispatcher
    fun isSyncCancelRequested(): Boolean
    suspend fun ensureNotCancelled()
    suspend fun ensureSyncMayContinue()
    suspend fun awaitGalleryUseBeforeNextSyncFile()
    fun shouldPublishSyncActivityUi(): Boolean
    suspend fun publishFullPendingThumbnailQueueToUi(): Int
    suspend fun publishThumbnailBatchAtFront(batch: List<SyncMetadataEntity>): Int
    fun upsertActiveSyncItem(item: ActiveSyncItem, force: Boolean)
    fun removeActiveSyncItem(canonicalPath: String)
    fun removeFromRunQueue(canonicalPath: String)
    suspend fun setSyncProgress(
        phase: SyncProgressPhase,
        headline: String,
        detail: String,
        alsoUpdateLastMessage: Boolean = true,
        done: Int? = null,
        total: Int? = null,
    )
    suspend fun ensureThumbnailOverallProgress()
    fun thumbnailOverallDone(): Int
    fun thumbnailOverallTotal(): Int
    fun markThumbnailOverallItemDone()
    suspend fun missingThumbnailCountForProgress(): Int
    fun thumbnailOperationLabel(row: SyncMetadataEntity): String
    fun activeSyncProgressCallback(
        row: SyncMetadataEntity,
        operationLabel: String,
    ): ((Long, Long?) -> Unit)?
    fun thumbnailPrefetchProgressDetailSuffix(localSourcesOnly: Boolean, cloudSourcesOnly: Boolean): String
    suspend fun ensureThumbnailCached(
        canonicalPath: String,
        onProgress: ((Long, Long?) -> Unit)?,
        lightweightPrefetch: Boolean,
        localSourcesOnly: Boolean,
        cloudSourcesOnly: Boolean,
        cloudVideoAggressive: Boolean,
    ): Result<File?>
    fun rowHasGalleryThumbnail(row: SyncMetadataEntity): Boolean
    fun incrementThumbnailFailure(canonicalPath: String)
    fun classifyImpossibleThumbnailIfReady(row: SyncMetadataEntity)
    fun recordThumbPrefetchAttempt(canonicalPath: String)
    fun clearThumbPrefetchAttempt(canonicalPath: String)
}

internal class ThumbnailPrefetchRunner(
    private val host: ThumbnailPrefetchHost,
) {
    suspend fun runMissingThumbnailPrefetch(
        rows: List<SyncMetadataEntity>,
        honorSyncCancel: Boolean,
        @Suppress("UNUSED_PARAMETER") parallelSlots: Int = PARALLEL_THUMBNAILS,
        localSourcesOnly: Boolean = false,
        cloudSourcesOnly: Boolean = false,
        progressHeadline: String = "Completando cache da galeria…",
        publishUi: Boolean = true,
    ): Int {
        if (rows.isEmpty()) return 0
        if (honorSyncCancel && host.isSyncCancelRequested()) return 0
        if (publishUi && host.shouldPublishSyncActivityUi()) {
            host.publishThumbnailBatchAtFront(rows)
        }
        host.ensureThumbnailOverallProgress()
        val overallTotal = host.thumbnailOverallTotal().takeIf { it > 0 } ?: rows.size
        if (publishUi && host.shouldPublishSyncActivityUi()) {
            val overallDone = host.thumbnailOverallDone()
            host.setSyncProgress(
                SyncProgressPhase.PREFETCH_THUMBNAILS,
                progressHeadline,
                thumbnailProgressDetail(overallDone, overallTotal, approximateRemaining = true),
                alsoUpdateLastMessage = false,
                done = overallDone,
                total = overallTotal,
            )
        }
        var total = 0
        val chunks = rows.chunked(THUMB_PREFETCH_RUN_CHUNK)
        chunks.forEachIndexed { index, chunk ->
            if (honorSyncCancel && host.isSyncCancelRequested()) return total
            total += runMissingThumbnailPrefetchChunk(
                chunk,
                honorSyncCancel,
                localSourcesOnly,
                cloudSourcesOnly,
                progressHeadline,
                publishUi,
                overallTotal = overallTotal,
            )
            if (publishUi && host.shouldPublishSyncActivityUi() && index < chunks.lastIndex) {
                val overallDone = host.thumbnailOverallDone()
                host.setSyncProgress(
                    SyncProgressPhase.PREFETCH_THUMBNAILS,
                    progressHeadline,
                    thumbnailProgressDetail(overallDone, overallTotal, approximateRemaining = true),
                    alsoUpdateLastMessage = false,
                    done = overallDone,
                    total = overallTotal,
                )
            }
        }
        return total
    }

    private fun thumbPrefetchItemTimeoutMs(
        row: SyncMetadataEntity,
        cloudSourcesOnly: Boolean,
        localSourcesOnly: Boolean,
    ): Long {
        when {
            cloudSourcesOnly -> return CLOUD_VIDEO_THUMB_FETCH_TIMEOUT_MS
            localSourcesOnly && GalleryMapper.isVideoFileName(row.displayName) ->
                return THUMB_PREFETCH_LOCAL_VIDEO_TIMEOUT_MS
            GalleryMapper.isVideoFileName(row.displayName) ->
                return THUMB_PREFETCH_VIDEO_TIMEOUT_MS
        }
        return THUMB_PREFETCH_ITEM_TIMEOUT_MS
    }

    private suspend fun runMissingThumbnailPrefetchChunk(
        rows: List<SyncMetadataEntity>,
        honorSyncCancel: Boolean,
        localSourcesOnly: Boolean,
        cloudSourcesOnly: Boolean,
        progressHeadline: String,
        publishUi: Boolean,
        overallTotal: Int,
    ): Int {
        if (rows.isEmpty()) return 0
        val completed = AtomicInteger(0)
        return supervisorScope {
            rows.map { row ->
                async {
                    // currentSlots() relê o teto a cada espera. A leva não prende o N do início.
                    host.awaitGalleryUseBeforeNextSyncFile()
                    ThumbnailPace.withPermit {
                        try {
                            if (honorSyncCancel) {
                                coroutineContext.ensureActive()
                                host.ensureNotCancelled()
                                host.ensureSyncMayContinue()
                            }
                            if (publishUi && host.shouldPublishSyncActivityUi()) {
                                host.upsertActiveSyncItem(
                                    ActiveSyncItem(
                                        canonicalPath = row.canonicalPath,
                                        displayName = row.displayName,
                                        operationLabel = host.thumbnailOperationLabel(row),
                                    ),
                                    force = true,
                                )
                            }
                            try {
                                val itemTimeoutMs = thumbPrefetchItemTimeoutMs(
                                    row,
                                    cloudSourcesOnly,
                                    localSourcesOnly,
                                )
                                GalleryGridScrollGate.withGalleryFriendlyThumbnailSlot {
                                    withContext(host.thumbnailPrefetchBlocking) {
                                        val quiet = GalleryGridScrollGate.galleryInUse ||
                                            GalleryGridScrollGate.isUserScrollingGrid
                                        if (quiet) {
                                            Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
                                        }
                                        try {
                                            withTimeout(itemTimeoutMs) {
                                                host.ensureThumbnailCached(
                                                    row.canonicalPath,
                                                    host.activeSyncProgressCallback(
                                                        row,
                                                        host.thumbnailOperationLabel(row),
                                                    ),
                                                    lightweightPrefetch = !localSourcesOnly && !cloudSourcesOnly,
                                                    localSourcesOnly = localSourcesOnly,
                                                    cloudSourcesOnly = cloudSourcesOnly,
                                                    cloudVideoAggressive = GalleryMapper.isVideoFileName(
                                                        row.displayName,
                                                    ) && (cloudSourcesOnly || (!localSourcesOnly && !cloudSourcesOnly)),
                                                )
                                            }
                                        } finally {
                                            if (quiet) {
                                                Process.setThreadPriority(Process.THREAD_PRIORITY_DEFAULT)
                                            }
                                        }
                                    }
                                }
                            } catch (_: kotlinx.coroutines.TimeoutCancellationException) {
                                host.incrementThumbnailFailure(row.canonicalPath)
                                host.classifyImpossibleThumbnailIfReady(row)
                            }
                            var hit = host.rowHasGalleryThumbnail(row)
                            if (!hit) {
                                host.recordThumbPrefetchAttempt(row.canonicalPath)
                            } else {
                                host.clearThumbPrefetchAttempt(row.canonicalPath)
                            }
                            val done = completed.incrementAndGet()
                            host.markThumbnailOverallItemDone()
                            val overallDone = host.thumbnailOverallDone()
                            if (publishUi && host.shouldPublishSyncActivityUi() &&
                                (done % 8 == 0 || done == rows.size)
                            ) {
                                host.setSyncProgress(
                                    SyncProgressPhase.PREFETCH_THUMBNAILS,
                                    progressHeadline,
                                    thumbnailProgressDetail(
                                        overallDone,
                                        overallTotal,
                                        approximateRemaining = true,
                                    ) + " · " +
                                        host.thumbnailPrefetchProgressDetailSuffix(
                                            localSourcesOnly,
                                            cloudSourcesOnly,
                                        ),
                                    alsoUpdateLastMessage = false,
                                    done = overallDone,
                                    total = overallTotal,
                                )
                            }
                            if (hit) 1 else 0
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (restart: GalleryUseSyncPause.Restart) {
                            throw restart
                        } catch (_: Throwable) {
                            0
                        } finally {
                            host.removeActiveSyncItem(row.canonicalPath)
                            host.removeFromRunQueue(row.canonicalPath)
                        }
                    }
                }
            }.awaitAll().sum()
        }
    }

    companion object {
        fun adaptiveParallelSlots(requested: Int = PARALLEL_THUMBNAILS): Int {
            val max = ThumbnailPace.stageCap(requested.coerceAtLeast(1))
            return ThumbnailPace.currentSlots().coerceAtMost(max).coerceAtLeast(1)
        }

        /** Quantas miniaturas esta etapa pode fazer ao mesmo tempo, já com o ritmo do celular. */
        fun parallelProgressPhrase(): String =
            "até ${adaptiveParallelSlots()} em paralelo."

        fun thumbnailProgressDetail(
            done: Int,
            total: Int,
            approximateRemaining: Boolean = false,
        ): String {
            val remaining = (total - done).coerceAtLeast(0)
            val tilde = if (approximateRemaining) "~" else ""
            return "$done/$total · faltam $tilde$remaining · ${parallelProgressPhrase()}"
        }

        private const val THUMB_PREFETCH_RUN_CHUNK = 40
        const val PARALLEL_THUMB_PREFETCH = 8
        const val PARALLEL_THUMBNAILS = 8
        const val CLOUD_VIDEO_THUMB_FETCH_TIMEOUT_MS = 90_000L
        const val THUMB_PREFETCH_LOCAL_VIDEO_TIMEOUT_MS = 75_000L
        const val THUMB_PREFETCH_VIDEO_TIMEOUT_MS = 120_000L
        const val THUMB_PREFETCH_ITEM_TIMEOUT_MS = 30_000L
    }
}

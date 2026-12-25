package com.onegallery.sync.sync

/** @deprecated host alias — use [SyncGalleryThumbnailEngineHost]. */
internal typealias SyncThumbnailOrchestratorHost = SyncGalleryThumbnailEngineHost

internal class SyncThumbnailOrchestrator(
    private val engine: SyncGalleryThumbnailEngine,
    private val host: SyncGalleryThumbnailEngineHost,
) {
    suspend fun runPostSyncThumbnailWork(quietUi: Boolean = false) {
        engine.runPostSyncGalleryThumbnails(quietUi)
        host.notifyGalleryDisplayRefresh()
    }
}

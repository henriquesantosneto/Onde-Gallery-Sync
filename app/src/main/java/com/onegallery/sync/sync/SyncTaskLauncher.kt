package com.onegallery.sync.sync

import com.onegallery.sync.OneGalleryApplication
import com.onegallery.sync.worker.BackgroundSyncScheduler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * A UI só agenda trabalho (WorkManager) ou ações pontuais de índice;
 * sync bidirecional e liberação automática rodam no [com.onegallery.sync.worker.SyncWorker].
 */
class SyncTaskLauncher(
    private val app: OneGalleryApplication,
    private val coordinator: SyncCoordinator,
) {
    private val scope = app.applicationScope

    private fun launchManaged(block: suspend () -> Unit) {
        val job = scope.launch { block() }
        coordinator.registerManagedSyncJob(job)
    }

    fun runBidirectionalSync(userInitiated: Boolean = false) {
        if (coordinator.state.value.isSyncBusy) return
        val prefs = app.syncPreferences
        if (userInitiated && app.appForegroundState.isInForeground()) {
            // WorkManager segura a notificação quando a activity para. O processo
            // começa na hora para a tela Sync não esperar a fila do sistema.
            BackgroundSyncScheduler.enqueueRunningSyncHandoff(app, prefs)
            launchManaged { coordinator.runBidirectionalSync(userInitiated = true) }
            return
        }
        if (userInitiated) {
            BackgroundSyncScheduler.enqueueUserRequestedSync(app, prefs)
        } else {
            BackgroundSyncScheduler.enqueueSyncSoon(app, prefs, delaySeconds = 0L)
        }
    }

    fun connectGraphSyncFolderAndSync(
        itemId: String,
        driveRelativePath: String,
        label: String,
        userInitiated: Boolean = true,
    ) {
        launchManaged {
            coordinator.connectGraphSyncFolder(itemId, driveRelativePath, label)
            startSyncAfterFolderChoice(userInitiated)
        }
    }

    fun connectDropboxSyncFolderAndSync(
        path: String,
        label: String,
        userInitiated: Boolean = true,
    ) {
        launchManaged {
            coordinator.connectDropboxSyncFolder(path, label)
            startSyncAfterFolderChoice(userInitiated)
        }
    }

    private suspend fun startSyncAfterFolderChoice(userInitiated: Boolean) {
        if (userInitiated && app.appForegroundState.isInForeground()) {
            BackgroundSyncScheduler.enqueueRunningSyncHandoff(app, app.syncPreferences)
            coordinator.runBidirectionalSync(userInitiated = true)
        } else if (userInitiated) {
            BackgroundSyncScheduler.enqueueUserRequestedSync(app, app.syncPreferences)
        } else {
            BackgroundSyncScheduler.enqueueSyncSoon(app, app.syncPreferences, delaySeconds = 0L)
        }
    }

    fun indexLocalLibrary(userInitiated: Boolean = false) {
        launchManaged { coordinator.indexLocalLibrary(userInitiated = userInitiated) }
    }

    fun refreshPhotoLocations(userInitiated: Boolean = true) {
        launchManaged { coordinator.refreshPhotoLocations(userInitiated = userInitiated) }
    }

    fun reprocessEntireGallery(userInitiated: Boolean = true) {
        launchManaged { coordinator.reprocessEntireGallery(userInitiated = userInitiated) }
    }

    fun runIndexSanitation(userInitiated: Boolean = true) {
        launchManaged { coordinator.runIndexSanitation(userInitiated = userInitiated) }
    }

    /** Para o que estiver rodando, como o Parar, e só então zera o índice e recomeça pelo aparelho. */
    fun resetSyncIndexAndResync(userInitiated: Boolean = true) {
        coordinator.beginIndexReset()
        coordinator.requestStop()
        launchManaged {
            try {
                coordinator.awaitStoppedSyncJob()
                val reset = coordinator.resetSyncIndexForFreshStart(userInitiated = userInitiated)
                if (reset.isFailure) {
                    coordinator.showResetBlocked(reset.exceptionOrNull()?.message)
                    return@launchManaged
                }
                coordinator.endIndexResetHold()
                startSyncAfterFolderChoice(userInitiated)
            } finally {
                coordinator.endIndexResetHold()
            }
        }
    }

    fun clearStoredItemErrors(onDone: (Int) -> Unit = {}) {
        scope.launch {
            val count = coordinator.clearStoredItemErrors()
            onDone(count)
        }
    }

    companion object {
        fun from(app: OneGalleryApplication): SyncTaskLauncher =
            SyncTaskLauncher(app, app.syncCoordinator)
    }
}

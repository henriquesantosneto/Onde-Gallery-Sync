package com.onegallery.sync.sync

import com.onegallery.sync.OneGalleryApplication
import com.onegallery.sync.worker.BackgroundSyncScheduler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * A UI pede o sync ao [SyncForegroundService]. O WorkManager só espera ou retoma
 * se o processo morrer. Indexação pontual continua no processo.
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
        if (userInitiated) {
            if (coordinator.state.value.isRunning) return
            coordinator.noteUserBidirectionalSyncRequested()
        } else if (coordinator.state.value.isSyncBusy) {
            return
        }
        // A tela sempre pede o mesmo serviço, com o app aberto ou já em segundo plano.
        startSyncOnService(userInitiated)
    }

    /** Sobe o serviço de sync. Se o Android recusar o start, o WorkManager pede o mesmo serviço. */
    private fun startSyncOnService(userInitiated: Boolean) {
        val prefs = app.syncPreferences
        if (userInitiated) coordinator.beginUiSyncHandoff()
        val started = SyncForegroundService.requestSync(
            context = app,
            userInitiated = userInitiated,
            restartAfterStop = userInitiated,
        )
        if (!started) {
            if (userInitiated) coordinator.endUiSyncHandoff()
            if (userInitiated) {
                BackgroundSyncScheduler.enqueueUserRequestedSync(app, prefs)
            } else {
                BackgroundSyncScheduler.enqueueSyncSoon(app, prefs, delaySeconds = 0L)
            }
            return
        }
        if (userInitiated) {
            BackgroundSyncScheduler.enqueueRunningSyncHandoff(app, prefs)
        }
    }

    private suspend fun awaitSyncOnService(userInitiated: Boolean) {
        if (userInitiated) coordinator.beginUiSyncHandoff()
        val started = SyncForegroundService.requestSync(
            context = app,
            userInitiated = userInitiated,
            restartAfterStop = userInitiated,
        )
        if (!started) {
            if (userInitiated) coordinator.endUiSyncHandoff()
            if (userInitiated) {
                BackgroundSyncScheduler.enqueueUserRequestedSync(app, app.syncPreferences)
            } else {
                BackgroundSyncScheduler.enqueueSyncSoon(app, app.syncPreferences, delaySeconds = 0L)
            }
            return
        }
        if (userInitiated) {
            BackgroundSyncScheduler.enqueueRunningSyncHandoff(app, app.syncPreferences)
        }
        SyncForegroundService.awaitSyncFinished(app)
    }

    fun connectGraphSyncFolderAndSync(
        itemId: String,
        driveRelativePath: String,
        label: String,
        userInitiated: Boolean = true,
    ) {
        launchManaged {
            coordinator.connectGraphSyncFolder(itemId, driveRelativePath, label)
            // A primeira configuração começa com o observador parado. Sem isto,
            // foto nova no celular só entra depois de reabrir o app.
            app.rescheduleBackgroundSync()
            SyncForegroundService.awaitSyncFinished(app)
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
            app.rescheduleBackgroundSync()
            SyncForegroundService.awaitSyncFinished(app)
            startSyncAfterFolderChoice(userInitiated)
        }
    }

    /** Para o sync da nuvem e passa a galeria para só o aparelho. */
    fun switchToLocalOnly() {
        launchManaged {
            coordinator.useLocalOnlyMode()
            app.rescheduleBackgroundSync()
            SyncForegroundService.awaitSyncFinished(app)
            coordinator.indexLocalLibrary(userInitiated = true)
        }
    }

    private suspend fun startSyncAfterFolderChoice(userInitiated: Boolean) {
        awaitSyncOnService(userInitiated)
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

    /** Zera o índice local e inicia sync completo (não apaga mídia na galeria nem na nuvem). */
    fun resetSyncIndexAndResync(userInitiated: Boolean = true) {
        launchManaged {
            coordinator.resetSyncIndexForFreshStart(userInitiated = userInitiated).getOrElse {
                return@launchManaged
            }
            SyncForegroundService.awaitSyncFinished(app)
            awaitSyncOnService(userInitiated)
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

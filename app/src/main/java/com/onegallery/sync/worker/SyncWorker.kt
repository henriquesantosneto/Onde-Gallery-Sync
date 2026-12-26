package com.onegallery.sync.worker

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.ForegroundInfo
import androidx.work.WorkerParameters
import com.onegallery.sync.OneGalleryApplication
import com.onegallery.sync.sync.SyncForegroundNotifications
import com.onegallery.sync.sync.syncingMessage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job

class SyncWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val app = applicationContext as OneGalleryApplication
        val prefs = app.syncPreferences
        if (!prefs.hasCompletedSetup) {
            return Result.success()
        }
        if (inputData.getBoolean(KEY_THUMBNAILS_ONLY, false)) {
            return runThumbnailContinuation(app)
        }
        val userInitiated = inputData.getBoolean(KEY_USER_INITIATED, false)
        val handoff = inputData.getBoolean(KEY_HANDOFF, false)
        if (!userInitiated && prefs.syncMode == com.onegallery.sync.sync.SyncMode.LOCAL_ONLY) {
            return Result.success()
        }
        app.syncCoordinator.setWorkerForegroundSession(true)
        app.syncCoordinator.setSyncWorkerSession(true)
        app.syncCoordinator.noteWorkerForegroundJob(coroutineContext[Job])
        app.syncCoordinator.holdForegroundIfBackgrounded(
            prefs.syncMode.syncingMessage(),
        )
        return try {
            doWorkBody(app, userInitiated, handoff)
        } catch (cancelled: CancellationException) {
            // Parar do usuário encerra. Se o sistema soltar o worker e o sync seguir
            // no processo, o WorkManager agenda de novo e este worker volta a esperar.
            if (app.syncCoordinator.syncInterruptedByUser()) {
                Result.success()
            } else if (app.syncCoordinator.isLongSyncActive()) {
                Result.retry()
            } else {
                Result.success()
            }
        } finally {
            app.syncCoordinator.setSyncWorkerSession(false)
            app.syncCoordinator.setWorkerForegroundSession(false)
            app.syncCoordinator.releaseForegroundIfIdle()
        }
    }

    override suspend fun getForegroundInfo(): ForegroundInfo {
        val app = applicationContext as OneGalleryApplication
        val ready = app.isSyncCoordinatorReady()
        val message = if (ready) {
            app.syncCoordinator.syncNotificationStatusText()
        } else {
            applicationContext.getString(com.onegallery.sync.R.string.sync_notification_message)
        }
        val percent = if (ready) app.syncCoordinator.state.value.syncProgressPercent else null
        val indeterminate = if (ready) app.syncCoordinator.syncNotificationIndeterminate() else true
        return SyncForegroundNotifications.foregroundInfo(
            applicationContext,
            message,
            percent = percent,
            indeterminate = indeterminate,
        )
    }

    private suspend fun doWorkBody(
        app: OneGalleryApplication,
        userInitiated: Boolean,
        handoff: Boolean,
    ): Result {
        val prefs = app.syncPreferences
        if (handoff && app.syncCoordinator.shouldWaitForUiSyncHandoff()) {
            app.syncCoordinator.awaitUiSyncHandoff()
            return Result.success()
        }
        if (app.syncCoordinator.isLongSyncActive() &&
            com.onegallery.sync.sync.SyncForegroundService.isProcessSyncActive()
        ) {
            // O mesmo serviço já está com o sync. Esperar evita recomeçar a nuvem.
            app.syncCoordinator.awaitLongSyncIdle()
            return Result.success()
        }
        if (app.syncPreferences.syncServiceRunActive &&
            !com.onegallery.sync.sync.SyncForegroundService.isProcessSyncActive()
        ) {
            // A marca ficou, mas o serviço foi recriado. Pedir o mesmo serviço retoma sem outra fila.
            val resumed = com.onegallery.sync.sync.SyncForegroundService.requestSync(
                context = app,
                userInitiated = app.syncPreferences.syncServiceUserInitiated,
                restartAfterStop = false,
            )
            if (!resumed) return Result.retry()
            com.onegallery.sync.sync.SyncForegroundService.awaitSyncFinished(app)
            return Result.success()
        }
        if (!userInitiated && prefs.syncMode == com.onegallery.sync.sync.SyncMode.LOCAL_ONLY) {
            return Result.success()
        }
        if (!userInitiated && !prefs.backgroundSyncAlwaysEnabled) {
            runAutoReleaseOnly(app)
            return Result.success()
        }
        if (!userInitiated && prefs.isAutoSyncPaused()) {
            runAutoReleaseOnly(app)
            return Result.success()
        }
        if (!userInitiated && app.syncCoordinator.violatesBatteryPolicy()) {
            runAutoReleaseOnly(app)
            return Result.success()
        }
        app.syncCoordinator.refreshPendingTransferCache()
        var syncResult: Result = Result.success()
        if (userInitiated || !app.syncCoordinator.shouldDeferAutomaticBidirectionalSync()) {
            // O serviço em primeiro plano executa o sync. O worker só espera.
            // Se o sistema soltar o worker, o serviço continua.
            val started = com.onegallery.sync.sync.SyncForegroundService.requestSync(
                context = app,
                userInitiated = userInitiated,
                restartAfterStop = userInitiated && !handoff,
            )
            if (!started) {
                syncResult = Result.retry()
            } else {
                com.onegallery.sync.sync.SyncForegroundService.awaitSyncFinished(app)
                syncResult = Result.success()
            }
            // O laço em processo já agenda a continuação durável. Não esperar o laço
            // inteiro aqui: o sistema mata o worker e o processo junto.
            if (app.syncCoordinator.shouldPersistThumbnailContinuation()) {
                BackgroundSyncScheduler.enqueueThumbnailContinuation(app, prefs)
            }
        } else {
            BackgroundSyncScheduler.enqueueDeferredAutoSync(app, prefs)
            continuePendingThumbnails(app, runningSlot = null)
        }
        runAutoReleaseOnly(app)
        return syncResult
    }

    /**
     * Leva curta de miniaturas. Sobrevive à morte do processo porque agenda a próxima
     * antes de terminar — sem passar pelo cooldown do sync completo.
     */
    private suspend fun runThumbnailContinuation(app: OneGalleryApplication): Result {
        val prefs = app.syncPreferences
        val slot = inputData.getString(KEY_CONTINUATION_SLOT)
        if (!app.syncCoordinator.shouldPersistThumbnailContinuation()) {
            return Result.success()
        }
        if (app.syncCoordinator.violatesBatteryPolicy()) {
            return Result.success()
        }
        if (app.syncCoordinator.syncWorkProtected()) {
            BackgroundSyncScheduler.enqueueThumbnailContinuation(
                context = app,
                prefs = prefs,
                delaySeconds = ThumbnailContinuationPolicy.BUSY_DELAY_SECONDS,
                runningSlot = slot,
            )
            return Result.success()
        }
        app.syncCoordinator.setWorkerForegroundSession(true)
        return try {
            continuePendingThumbnails(app, runningSlot = slot)
        } catch (cancelled: CancellationException) {
            if (app.syncCoordinator.shouldPersistThumbnailContinuation()) {
                BackgroundSyncScheduler.enqueueThumbnailContinuation(
                    context = app,
                    prefs = prefs,
                    delaySeconds = ThumbnailContinuationPolicy.BUSY_DELAY_SECONDS,
                    runningSlot = slot,
                )
            }
            Result.success()
        } finally {
            app.syncCoordinator.setWorkerForegroundSession(false)
            app.syncCoordinator.releaseForegroundIfIdle()
        }
    }

    private suspend fun continuePendingThumbnails(
        app: OneGalleryApplication,
        runningSlot: String?,
    ): Result {
        val prefs = app.syncPreferences
        if (!app.syncCoordinator.shouldPersistThumbnailContinuation()) {
            return Result.success()
        }
        val outcome = app.syncCoordinator.runScheduledThumbnailContinuation()
        if (ThumbnailContinuationPolicy.shouldScheduleAnother(
                moreRemain = outcome.moreRemain,
                setupComplete = prefs.hasCompletedSetup,
                backgroundEnabled = prefs.backgroundSyncAlwaysEnabled,
                paused = prefs.isAutoSyncPaused(),
                userCancelled = !app.syncCoordinator.shouldPersistThumbnailContinuation(),
            )
        ) {
            BackgroundSyncScheduler.enqueueThumbnailContinuation(
                context = app,
                prefs = prefs,
                delaySeconds = ThumbnailContinuationPolicy.delaySeconds(
                    stalled = outcome.stalled,
                    busy = outcome.busy,
                ),
                runningSlot = runningSlot,
            )
        }
        return Result.success()
    }

    private suspend fun runAutoReleaseOnly(app: OneGalleryApplication) {
        runCatching { app.syncCoordinator.runAutoReleaseIfNeeded() }
    }

    companion object {
        const val UNIQUE_NAME = "onegallery_bidirectional_sync"
        const val KEY_USER_INITIATED = "user_initiated"
        const val KEY_HANDOFF = "handoff"
        const val KEY_THUMBNAILS_ONLY = "thumbnails_only"
        const val KEY_CONTINUATION_SLOT = "continuation_slot"

        fun input(userInitiated: Boolean, handoff: Boolean = false): Data =
            Data.Builder()
                .putBoolean(KEY_USER_INITIATED, userInitiated)
                .putBoolean(KEY_HANDOFF, handoff)
                .build()

        fun thumbnailContinuationInput(slot: String): Data =
            Data.Builder()
                .putBoolean(KEY_USER_INITIATED, false)
                .putBoolean(KEY_THUMBNAILS_ONLY, true)
                .putString(KEY_CONTINUATION_SLOT, slot)
                .build()
    }
}

package com.onegallery.sync.sync

import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.content.ContextCompat
import com.onegallery.sync.OneGalleryApplication
import com.onegallery.sync.R
import com.onegallery.sync.worker.BackgroundSyncScheduler
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Mantém indexação/sync ativos com o app minimizado (Android não mata o processo tão cedo).
 * Diálogos do MediaStore para excluir arquivos só funcionam com a UI em primeiro plano.
 *
 * startForeground() acontece antes de qualquer parada. Parar o serviço no meio do
 * startForegroundService() fecha o app com ForegroundServiceDidNotStartInTimeException.
 */
class SyncForegroundService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        promote(syncNotificationMessage(null))
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        promote(syncNotificationMessage(intent?.getStringExtra(EXTRA_MESSAGE)))
        if (!foregroundReady.get()) {
            return START_NOT_STICKY
        }
        val commandGeneration = intent?.getIntExtra(EXTRA_GENERATION, 0) ?: 0
        val app = applicationContext as? OneGalleryApplication
        val notificationNeeded = app != null &&
            app.isSyncCoordinatorReady() &&
            app.syncCoordinator.holdsForegroundNotification()
        if (
            !notificationNeeded ||
            shouldShutdownForegroundService(
                commandGeneration = commandGeneration,
                latestGeneration = generation.get(),
                stopAtGeneration = stopAtGeneration.get(),
                actionStop = intent?.action == ACTION_STOP,
            )
        ) {
            val detach = intent?.getBooleanExtra(EXTRA_DETACH, false) == true && notificationNeeded
            shutdown(removeNotification = !detach)
            return START_NOT_STICKY
        }
        return START_NOT_STICKY
    }

    override fun onTimeout(startId: Int) {
        val app = applicationContext as? OneGalleryApplication
        val ui = app?.syncCoordinator?.state?.value
        val running = ui?.isRunning == true ||
            ui?.prefetchingThumbnails == true ||
            ui?.indexingCaptureDate == true
        if (app != null && ui?.isRunning == true) {
            BackgroundSyncScheduler.enqueueRunningSyncHandoff(app, app.syncPreferences)
        }
        shutdown(removeNotification = !running)
    }

    override fun onDestroy() {
        if (foregroundReady.getAndSet(false)) {
            runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
        }
        SyncForegroundNotifications.cancel(this)
        super.onDestroy()
    }

    private fun syncNotificationMessage(requested: String?): String {
        val thumbnails = getString(R.string.sync_notification_thumbnails_message)
        if (requested == thumbnails) return thumbnails
        val app = applicationContext as? OneGalleryApplication
        if (app != null && app.isSyncCoordinatorReady()) {
            val live = app.syncCoordinator.syncNotificationStatusText()
            if (live.isNotBlank()) return live
        }
        return app?.syncPreferencesOrNull()?.syncMode?.syncingMessage()
            ?: requested?.takeIf { it.isNotBlank() }
            ?: getString(R.string.sync_notification_message)
    }

    private fun currentSyncPercent(): Int? {
        val app = applicationContext as? OneGalleryApplication ?: return null
        if (!app.isSyncCoordinatorReady()) return null
        return app.syncCoordinator.state.value.syncProgressPercent
    }

    private fun promote(message: String) {
        SyncForegroundNotifications.ensureChannel(this)
        val immediate = message.ifBlank { getString(R.string.sync_notification_message) }
        if (!postForeground(immediate, percent = null)) {
            foregroundReady.set(false)
            return
        }
        foregroundReady.set(true)
        val live = syncNotificationMessage(message)
        val percent = currentSyncPercent()
        if (live != immediate || percent != null) {
            postForeground(live, percent)
        }
    }

    private fun postForeground(message: String, percent: Int?): Boolean {
        return try {
            val notification = SyncForegroundNotifications.buildNotification(this, message, percent)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(
                    SyncForegroundNotifications.NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
                )
            } else {
                startForeground(SyncForegroundNotifications.NOTIFICATION_ID, notification)
            }
            true
        } catch (error: RuntimeException) {
            Log.e(TAG, "startForeground falhou", error)
            false
        }
    }

    private fun shutdown(removeNotification: Boolean) {
        foregroundReady.set(false)
        if (removeNotification) {
            runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
            SyncForegroundNotifications.cancel(this)
        } else {
            runCatching { stopForeground(STOP_FOREGROUND_DETACH) }
        }
        stopSelf()
    }

    companion object {
        private const val TAG = "SyncForegroundService"
        private const val EXTRA_MESSAGE = "message"
        private const val EXTRA_GENERATION = "generation"
        private const val ACTION_STOP = "com.onegallery.sync.sync.STOP_FOREGROUND"
        private const val EXTRA_DETACH = "detach_notification"

        private val generation = AtomicInteger(0)
        private val stopAtGeneration = AtomicInteger(0)
        private val foregroundReady = AtomicBoolean(false)

        fun start(context: Context, message: String? = null) {
            if (shouldReuseRunningForegroundService(
                    foregroundReady = foregroundReady.get(),
                    latestGeneration = generation.get(),
                    stopAtGeneration = stopAtGeneration.get(),
                )
            ) {
                publishRunningNotification(context, message)
                return
            }
            val gen = generation.incrementAndGet()
            val intent = Intent(context, SyncForegroundService::class.java).apply {
                putExtra(EXTRA_GENERATION, gen)
                if (!message.isNullOrBlank()) putExtra(EXTRA_MESSAGE, message)
            }
            try {
                ContextCompat.startForegroundService(context, intent)
            } catch (error: RuntimeException) {
                Log.w(TAG, "startForegroundService recusado", error)
            }
        }

        private fun publishRunningNotification(context: Context, message: String?) {
            val app = context.applicationContext as? OneGalleryApplication
            val live = if (app != null && app.isSyncCoordinatorReady()) {
                app.syncCoordinator.syncNotificationStatusText()
            } else {
                message
            }
            val text = live?.takeIf { it.isNotBlank() }
                ?: message?.takeIf { it.isNotBlank() }
                ?: context.getString(R.string.sync_notification_message)
            val percent = if (app != null && app.isSyncCoordinatorReady()) {
                app.syncCoordinator.state.value.syncProgressPercent
            } else {
                null
            }
            SyncForegroundNotifications.ensureChannel(context)
            val notification = SyncForegroundNotifications.buildNotification(context, text, percent)
            context.getSystemService(android.app.NotificationManager::class.java)
                ?.notify(SyncForegroundNotifications.NOTIFICATION_ID, notification)
        }

        fun stop(
            context: Context,
            detachNotification: Boolean = false,
            stillIdle: () -> Boolean = { true },
        ) {
            if (!stillIdle()) return
            val gen = generation.get()
            if (gen == 0 || !stillIdle()) return
            stopAtGeneration.updateAndGet { current -> maxOf(current, gen) }
            if (generation.get() != gen || !stillIdle()) return
            if (!foregroundReady.get()) return
            val intent = Intent(context, SyncForegroundService::class.java).apply {
                action = ACTION_STOP
                putExtra(EXTRA_GENERATION, gen)
                putExtra(EXTRA_DETACH, detachNotification)
            }
            try {
                context.startService(intent)
            } catch (error: RuntimeException) {
                if (foregroundReady.get() && stillIdle() && generation.get() == gen) {
                    runCatching { context.stopService(intent) }
                } else {
                    Log.w(TAG, "parada do serviço adiada", error)
                }
            }
        }

        internal fun resetForTest() {
            generation.set(0)
            stopAtGeneration.set(0)
            foregroundReady.set(false)
        }
    }
}

/**
 * O WorkManager promove com [androidx.work.CoroutineWorker.setForeground], e o serviço dele
 * só chama startForeground num post da thread principal. Se a galeria está rolando ou o
 * onStop está gravando o catálogo, o Android mata o processo
 * (ForegroundServiceDidNotStartInTimeException). Com a tela visível o processo já vive;
 * em segundo plano o [SyncForegroundService] promove dentro do onStartCommand.
 */
/** A notificação acompanha o sync, o worker, o preview e a data de captura. */
internal fun shouldHoldSyncNotification(
    syncRunning: Boolean,
    syncWorkerSession: Boolean,
    prefetchingThumbnails: Boolean = false,
    indexingCaptureDate: Boolean = false,
    groupedSyncProcess: Boolean = false,
): Boolean = syncRunning || syncWorkerSession || prefetchingThumbnails ||
    indexingCaptureDate || groupedSyncProcess

internal fun shouldStartForegroundKeepAlive(
    appInForeground: Boolean,
    alreadyTracked: Boolean,
): Boolean = !appInForeground && !alreadyTracked

/** Serviço vivo e sem parada pendente: só atualiza a notificação. */
internal fun shouldReuseRunningForegroundService(
    foregroundReady: Boolean,
    latestGeneration: Int,
    stopAtGeneration: Int,
): Boolean = foregroundReady && latestGeneration > stopAtGeneration

/**
 * A geração nova (um enter que chegou depois) mantém o serviço.
 * Stop antigo, ou start que já foi cancelado antes do primeiro plano, encerra só depois do promote.
 */
internal fun shouldShutdownForegroundService(
    commandGeneration: Int,
    latestGeneration: Int,
    stopAtGeneration: Int,
    actionStop: Boolean,
): Boolean {
    if (latestGeneration > stopAtGeneration) return false
    if (stopAtGeneration <= 0) return false
    if (actionStop) return commandGeneration <= stopAtGeneration
    return commandGeneration in 1..stopAtGeneration && latestGeneration <= stopAtGeneration
}

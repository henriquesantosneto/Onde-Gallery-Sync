package com.onegallery.sync.sync

import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat
import com.onegallery.sync.OneGalleryApplication
import com.onegallery.sync.R
import com.onegallery.sync.worker.BackgroundSyncScheduler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Segura o processo enquanto o sync bidirecional roda. O trabalho fica no processo,
 * então minimizar ou trocar de app não recomeça a nuvem.
 * Diálogos do MediaStore para excluir arquivos só funcionam com a UI em primeiro plano.
 *
 * startForeground() acontece antes de qualquer parada. Parar o serviço no meio do
 * startForegroundService() fecha o app com ForegroundServiceDidNotStartInTimeException.
 */
class SyncForegroundService : Service() {

    private val serviceJob = SupervisorJob()
    private val serviceScope = CoroutineScope(serviceJob + Dispatchers.Default)
    private val mainHandler = Handler(Looper.getMainLooper())
    private var destroying = false
    private var quietForegroundPosted = false
    private val revealVisibleNotification = Runnable {
        if (!foregroundReady.get() || destroying) return@Runnable
        if (!SyncForegroundNotifications.notificationsEnabled(this)) return@Runnable
        SyncForegroundNotifications.visibleNotificationAllowed = true
        promote(syncNotificationMessage(null))
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        liveService = this
        // startForeground antes de ler o coordinator. Zerar o índice ocupa o processo
        // e o Android fecha o app se esta chamada atrasar.
        promoteNow()
        promote(syncNotificationMessage(null))
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        promoteNow()
        promote(syncNotificationMessage(intent?.getStringExtra(EXTRA_MESSAGE)))
        if (!foregroundReady.get()) {
            promoteNow()
        }
        if (!foregroundReady.get()) {
            return START_NOT_STICKY
        }
        val app = applicationContext as? OneGalleryApplication
        val commandGeneration = intent?.getIntExtra(EXTRA_GENERATION, 0) ?: 0
        val stopRequested = shouldShutdownForegroundService(
            commandGeneration = commandGeneration,
            latestGeneration = generation.get(),
            stopAtGeneration = stopAtGeneration.get(),
            actionStop = intent?.action == ACTION_STOP,
        )
        if (intent?.action == ACTION_STOP && stopRequested) {
            val notificationNeeded = app != null &&
                app.isSyncCoordinatorReady() &&
                app.syncCoordinator.holdsForegroundNotification()
            val detach = intent.getBooleanExtra(EXTRA_DETACH, false) && notificationNeeded
            shutdown(removeNotification = !detach)
            return START_NOT_STICKY
        }
        val resumeAfterKill = intent == null &&
            app != null &&
            app.isSyncCoordinatorReady() &&
            app.syncPreferences.syncServiceRunActive
        val runRequested = intent?.action == ACTION_RUN_SYNC ||
            resumeAfterKill ||
            (app != null && app.isSyncCoordinatorReady() && app.syncPreferences.syncServiceRunActive)
        if (runRequested && app != null && app.isSyncCoordinatorReady()) {
            ensureSyncRunning(app)
            return START_STICKY
        }
        if (isProcessSyncActive() || app?.syncPreferences?.syncServiceRunActive == true) {
            return START_STICKY
        }
        val notificationNeeded = app != null &&
            app.isSyncCoordinatorReady() &&
            app.syncCoordinator.holdsForegroundNotification()
        if (!notificationNeeded || stopRequested) {
            val detach = intent?.getBooleanExtra(EXTRA_DETACH, false) == true && notificationNeeded
            shutdown(removeNotification = !detach)
            return START_NOT_STICKY
        }
        return START_NOT_STICKY
    }

    private fun ensureSyncRunning(app: OneGalleryApplication) {
        if (processSyncJob?.isActive == true) return
        val userInitiated = app.syncPreferences.syncServiceUserInitiated
        val restartAfterStop = app.syncPreferences.syncServiceRestartAfterStop
        app.syncPreferences.syncServiceRunActive = true
        // O sync fica no processo, não no ciclo do serviço. Minimizar ou recriar
        // o serviço não cancela a etapa da nuvem nem começa outra.
        processSyncJob = app.applicationScope.launch {
            try {
                app.syncCoordinator.runBidirectionalSync(
                    userInitiated = userInitiated,
                    restartAfterStop = restartAfterStop,
                )
            } finally {
                app.syncPreferences.syncServiceRunActive = false
                app.syncCoordinator.endUiSyncHandoff()
                app.syncCoordinator.clearAbandonedSyncStart()
                app.syncCoordinator.releaseForegroundIfIdle()
            }
        }
    }

    override fun onTimeout(startId: Int) {
        val app = applicationContext as? OneGalleryApplication
        val ui = app?.syncCoordinator?.state?.value
        val running = ui?.isRunning == true ||
            ui?.prefetchingThumbnails == true ||
            ui?.indexingCaptureDate == true
        if (app != null && (ui?.isRunning == true || app.syncPreferences.syncServiceRunActive)) {
            BackgroundSyncScheduler.enqueueRunningSyncHandoff(app, app.syncPreferences)
        }
        // O sync continua no processo. O serviço só solta a notificação se nada mais segura.
        destroying = true
        shutdown(removeNotification = !running, force = true)
    }

    override fun onDestroy() {
        destroying = true
        serviceScope.cancel()
        if (liveService === this) liveService = null
        mainHandler.removeCallbacks(revealVisibleNotification)
        SyncForegroundNotifications.visibleNotificationAllowed = false
        quietForegroundPosted = false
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
            if (app.syncCoordinator.syncNotificationIdleForDisplay()) {
                return ""
            }
            val live = app.syncCoordinator.syncNotificationStatusText()
            if (live.isNotBlank() && !notificationTextIsIdleReady(live)) return live
        }
        val fallback = app?.syncPreferencesOrNull()?.syncMode?.syncingMessage()
            ?: requested?.takeIf { it.isNotBlank() }
            ?: getString(R.string.sync_notification_message)
        return if (notificationTextIsIdleReady(fallback)) {
            getString(R.string.sync_notification_message)
        } else {
            fallback
        }
    }

    private fun currentSyncPercent(): Int? {
        val app = applicationContext as? OneGalleryApplication ?: return null
        if (!app.isSyncCoordinatorReady()) return null
        val state = app.syncCoordinator.state.value
        if (state.galleryUsePaused) return null
        return state.syncProgressPercent
    }

    private fun currentSyncIndeterminate(): Boolean {
        val app = applicationContext as? OneGalleryApplication ?: return true
        if (!app.isSyncCoordinatorReady()) return true
        return app.syncCoordinator.syncNotificationIndeterminate()
    }

    /** Notificação fixa, sem consultar o sync. Cumpre o prazo do startForegroundService. */
    private fun promoteNow() {
        SyncForegroundNotifications.ensureChannel(this)
        val immediate = getString(R.string.sync_notification_message)
        val quiet = !SyncForegroundNotifications.notificationsEnabled(this)
        val posted = if (quiet) {
            postForeground(" ", percent = null, indeterminate = false)
        } else {
            postForeground(immediate, percent = null, indeterminate = true)
        }
        if (posted) {
            foregroundReady.set(true)
            foregroundGate.open()
            quietForegroundPosted = quiet
            scheduleVisibleNotification()
        }
    }

    /** startForeground já aconteceu. O ícone da barra só aparece se o trabalho passar do atraso. */
    private fun scheduleVisibleNotification() {
        if (!SyncForegroundNotifications.notificationsEnabled(this)) return
        if (SyncForegroundNotifications.visibleNotificationAllowed) return
        mainHandler.removeCallbacks(revealVisibleNotification)
        mainHandler.postDelayed(
            revealVisibleNotification,
            SyncForegroundNotifications.VISIBLE_DELAY_MS,
        )
    }

    private fun promote(message: String) {
        if (!foregroundReady.get()) promoteNow()
        if (!foregroundReady.get()) return
        val app = applicationContext as? OneGalleryApplication
        if (app != null && app.isSyncCoordinatorReady() &&
            app.syncCoordinator.syncNotificationIdleForDisplay()
        ) {
            // Parado, pausado ou só esperando: não troca o aviso por “Pronto para sincronizar”.
            // O startForeground inicial continua. Se nada mais segura o processo, a notificação sai.
            if (!app.syncCoordinator.holdsForegroundNotification() &&
                !app.syncPreferences.syncServiceRunActive &&
                !isProcessSyncActive()
            ) {
                app.syncCoordinator.dismissIdleSyncNotification()
            }
            return
        }
        if (!SyncForegroundNotifications.notificationsEnabled(this)) {
            // Serviço já em primeiro plano: não republica o aviso a cada passo.
            if (quietForegroundPosted) return
            if (postForeground(" ", percent = null, indeterminate = false)) {
                quietForegroundPosted = true
            }
            return
        }
        quietForegroundPosted = false
        val live = syncNotificationMessage(message)
        if (live.isBlank() || notificationTextIsIdleReady(live)) return
        postForeground(live, currentSyncPercent(), currentSyncIndeterminate())
    }

    private fun postForeground(
        message: String,
        percent: Int?,
        indeterminate: Boolean = percent == null,
    ): Boolean {
        return try {
            val notification = SyncForegroundNotifications.buildNotification(
                this,
                message,
                percent,
                indeterminate,
            )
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

    private fun shutdown(removeNotification: Boolean, force: Boolean = false) {
        val app = applicationContext as? OneGalleryApplication
        if (!force && app != null && app.isSyncCoordinatorReady() &&
            (app.syncPreferences.syncServiceRunActive || isProcessSyncActive())
        ) {
            return
        }
        foregroundReady.set(false)
        mainHandler.removeCallbacks(revealVisibleNotification)
        SyncForegroundNotifications.visibleNotificationAllowed = false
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
        /** Espera máxima, fora da thread principal, pelo startForeground depois do start. */
        internal const val FOREGROUND_READY_WAIT_MS = 4_000L
        private const val EXTRA_MESSAGE = "message"
        private const val EXTRA_GENERATION = "generation"
        private const val ACTION_STOP = "com.onegallery.sync.sync.STOP_FOREGROUND"
        private const val ACTION_RUN_SYNC = "com.onegallery.sync.sync.RUN_SYNC"
        private const val EXTRA_DETACH = "detach_notification"

        private val generation = AtomicInteger(0)
        private val stopAtGeneration = AtomicInteger(0)
        private val foregroundReady = AtomicBoolean(false)
        private val foregroundGate = ForegroundReadyGate()
        @Volatile
        private var liveService: SyncForegroundService? = null
        @Volatile
        private var processSyncJob: Job? = null

        fun isProcessSyncActive(): Boolean = processSyncJob?.isActive == true

        /**
         * Pede ao serviço para executar o sync. A flag fica gravada antes do start,
         * para o Android retomar se recriar o serviço.
         */
        fun requestSync(
            context: Context,
            userInitiated: Boolean,
            restartAfterStop: Boolean = userInitiated,
        ): Boolean {
            val app = context.applicationContext as? OneGalleryApplication ?: return false
            if (!app.isSyncCoordinatorReady()) return false
            app.syncPreferences.syncServiceUserInitiated = userInitiated
            app.syncPreferences.syncServiceRestartAfterStop = restartAfterStop
            app.syncPreferences.syncServiceRunActive = true
            val gen = generation.incrementAndGet()
            val intent = Intent(context, SyncForegroundService::class.java).apply {
                action = ACTION_RUN_SYNC
                putExtra(EXTRA_GENERATION, gen)
                putExtra(EXTRA_MESSAGE, app.syncPreferences.syncMode.syncingMessage())
            }
            return try {
                ContextCompat.startForegroundService(context, intent)
                awaitForegroundReadyOffMain()
                true
            } catch (error: RuntimeException) {
                Log.w(TAG, "serviço de sync recusado", error)
                if (!isProcessSyncActive()) {
                    app.syncPreferences.syncServiceRunActive = false
                }
                false
            }
        }

        suspend fun awaitSyncFinished(context: Context) {
            val app = context.applicationContext as? OneGalleryApplication ?: return
            val startedAt = System.currentTimeMillis()
            while (
                app.syncPreferences.syncServiceRunActive &&
                !isProcessSyncActive() &&
                !app.syncCoordinator.state.value.isRunning &&
                System.currentTimeMillis() - startedAt < 15_000L
            ) {
                delay(200)
            }
            if (
                !isProcessSyncActive() &&
                !app.syncCoordinator.state.value.isRunning
            ) {
                return
            }
            while (
                isProcessSyncActive() ||
                app.syncCoordinator.state.value.isRunning
            ) {
                delay(300)
            }
        }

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
                awaitForegroundReadyOffMain()
            } catch (error: RuntimeException) {
                Log.w(TAG, "startForegroundService recusado", error)
            }
        }

        /**
         * Fora da thread principal, espera o startForeground antes do trabalho pesado.
         * Zerar o índice começa nessa thread e em seguida limpa a galeria. Sem esta espera
         * a thread principal pode ficar ocupada e o serviço não promove a tempo.
         * Na thread principal não espera: o onCreate precisa dela para chamar startForeground.
         */
        private fun awaitForegroundReadyOffMain() {
            if (Looper.myLooper() == Looper.getMainLooper()) return
            if (foregroundReady.get()) return
            foregroundGate.close()
            val deadline = SystemClock.uptimeMillis() + FOREGROUND_READY_WAIT_MS
            while (!foregroundReady.get() && SystemClock.uptimeMillis() < deadline) {
                val remaining = deadline - SystemClock.uptimeMillis()
                if (remaining <= 0L) break
                foregroundGate.await(remaining)
            }
        }

        private fun publishRunningNotification(context: Context, message: String?) {
            val app = context.applicationContext as? OneGalleryApplication
            if (app != null && app.isSyncCoordinatorReady() &&
                app.syncCoordinator.syncNotificationIdleForDisplay()
            ) {
                if (!app.syncCoordinator.holdsForegroundNotification() &&
                    !app.syncPreferences.syncServiceRunActive &&
                    !isProcessSyncActive()
                ) {
                    SyncForegroundNotifications.cancel(context)
                }
                return
            }
            val live = if (app != null && app.isSyncCoordinatorReady()) {
                app.syncCoordinator.syncNotificationStatusText()
            } else {
                message
            }
            val text = live?.takeIf { it.isNotBlank() && !notificationTextIsIdleReady(it) }
                ?: message?.takeIf { it.isNotBlank() && !notificationTextIsIdleReady(it) }
                ?: context.getString(R.string.sync_notification_message)
            val percent = if (app != null && app.isSyncCoordinatorReady()) {
                app.syncCoordinator.state.value.syncProgressPercent
            } else {
                null
            }
            val indeterminate = if (app != null && app.isSyncCoordinatorReady()) {
                app.syncCoordinator.syncNotificationIndeterminate()
            } else {
                percent == null
            }
            SyncForegroundNotifications.ensureChannel(context)
            val notification = SyncForegroundNotifications.buildNotification(
                context,
                text,
                percent,
                indeterminate,
            )
            // Com a chave desligada, o startForeground já segura o processo. Republicar reabre o aviso.
            if (!SyncForegroundNotifications.notificationsEnabled(context)) return
            context.getSystemService(android.app.NotificationManager::class.java)
                ?.notify(SyncForegroundNotifications.NOTIFICATION_ID, notification)
        }

        /** Aplica a chave de Ajustes na hora. O serviço segue; só o aviso visível muda. */
        fun applyNotificationPreference() {
            val service = liveService ?: return
            service.mainHandler.post {
                if (service.destroying || !foregroundReady.get()) return@post
                if (!SyncForegroundNotifications.notificationsEnabled(service)) {
                    service.mainHandler.removeCallbacks(service.revealVisibleNotification)
                    SyncForegroundNotifications.visibleNotificationAllowed = false
                    service.quietForegroundPosted = false
                    service.promote(service.syncNotificationMessage(null))
                } else {
                    service.quietForegroundPosted = false
                    service.scheduleVisibleNotification()
                }
            }
        }

        fun stop(
            context: Context,
            detachNotification: Boolean = false,
            stillIdle: () -> Boolean = { true },
        ) {
            val app = context.applicationContext as? OneGalleryApplication
            if (app != null && app.isSyncCoordinatorReady() &&
                (app.syncPreferences.syncServiceRunActive || isProcessSyncActive())
            ) {
                return
            }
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
            foregroundGate.open()
            processSyncJob = null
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
/**
 * Miniaturas seguram o mutex depois do sync. Isso não mantém o processo nem a
 * notificação em “Sincronizando” com a fila vazia.
 */
internal fun coreSyncHoldsProcess(
    isRunning: Boolean,
    uiHandoffActive: Boolean,
    serviceRunActive: Boolean,
): Boolean = isRunning || uiHandoffActive || serviceRunActive

/** Barra girando só enquanto há percentual ausente e trabalho de sync em curso. */
/** A tela pode dizer que está pronta. A notificação não repete esse aviso. */
internal fun notificationTextIsIdleReady(text: String): Boolean {
    val normalized = text.trim().lowercase()
    return normalized.startsWith("pronto para sincronizar") ||
        normalized.startsWith("pronto pra sincronizar")
}

internal fun syncNotificationProgressIndeterminate(
    percent: Int?,
    isRunning: Boolean,
    groupedSyncProcess: Boolean,
    prefetchingThumbnails: Boolean,
    thumbnailWorkActive: Boolean,
    indexingCaptureDate: Boolean,
    syncStartPending: Boolean,
    phaseIdle: Boolean,
): Boolean {
    if (percent != null) return false
    return isRunning ||
        groupedSyncProcess ||
        prefetchingThumbnails ||
        thumbnailWorkActive ||
        indexingCaptureDate ||
        syncStartPending ||
        !phaseIdle
}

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

/** Portão para a thread que pediu o serviço seguir só depois do startForeground. */
internal class ForegroundReadyGate {
    private val lock = Object()
    @Volatile
    private var open = false

    fun close() {
        synchronized(lock) { open = false }
    }

    fun open() {
        synchronized(lock) {
            open = true
            lock.notifyAll()
        }
    }

    fun await(timeoutMs: Long) {
        synchronized(lock) {
            if (!open) lock.wait(timeoutMs)
        }
    }
}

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

@file:OptIn(kotlinx.coroutines.FlowPreview::class)

package com.onegallery.sync.sync

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import com.onegallery.sync.data.local.LocalMediaItem
import com.onegallery.sync.data.local.LocalMediaRepository
import com.onegallery.sync.data.local.MediaLocation
import com.onegallery.sync.data.local.MediaCaptureTimeResolver
import com.onegallery.sync.data.local.MediaLocationResolver
import com.onegallery.sync.data.local.MediaCacheRepository
import com.onegallery.sync.data.local.VideoThumbnailHelper
import com.onegallery.sync.ui.gallery.AlbumCoverBucketKeys
import com.onegallery.sync.ui.gallery.AlbumCoverThumbnailPlanner
import com.onegallery.sync.ui.gallery.GalleryMapper
import com.onegallery.sync.ui.gallery.GalleryPreferences
import com.onegallery.sync.data.cloud.CloudSyncBackendRegistry
import com.onegallery.sync.data.cloud.toRemoteCloudFile
import com.onegallery.sync.data.cloud.toRemoteDriveFile
import com.onegallery.sync.data.local.MediaDeleteRequestRouter
import com.onegallery.sync.data.local.MediaDeleteResult
import com.onegallery.sync.data.local.MediaStorageAccess
import com.onegallery.sync.data.local.db.SyncIndexStatsRow
import com.onegallery.sync.data.local.db.RemoteListingSeenDao
import com.onegallery.sync.data.local.db.RemoteListingSeenEntity
import com.onegallery.sync.data.local.db.SyncMetadataDao
import com.onegallery.sync.data.local.db.SyncMetadataEntity
import com.onegallery.sync.data.local.db.forEachPage
import com.onegallery.sync.data.local.db.loadAllPaged
import com.onegallery.sync.data.local.db.UserAlbumDao
import com.onegallery.sync.data.local.db.UserAlbumEntity
import com.onegallery.sync.data.onedrive.CloudThumbnailStaging
import com.onegallery.sync.data.onedrive.CloudVideoThumbnailLoader
import com.onegallery.sync.data.onedrive.GraphRateLimit
import com.onegallery.sync.data.onedrive.OneDriveRepository
import com.onegallery.sync.data.onedrive.RemoteDriveFile
import com.onegallery.sync.data.onedrive.LocalMirrorRepository
import com.onegallery.sync.data.onedrive.SaOneDriveRepository
import com.onegallery.sync.debug.SyncProcessMarker
import com.onegallery.sync.worker.BackgroundSyncScheduler
import com.onegallery.sync.worker.ScheduledThumbnailContinuation
import com.onegallery.sync.worker.ThumbnailContinuationPolicy
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.Executors
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.sample
import kotlinx.coroutines.flow.shareIn
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.update
import java.io.File
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

internal enum class SyncCancelReason {
    NONE,
    USER,
    WIFI_POLICY,
    BATTERY_POLICY,
}

/** Margem para diferença de relógio entre aparelho, MediaStore e Graph. */
private const val SYNC_TIMESTAMP_TOLERANCE_SEC = 2L

private const val WIFI_POLICY_MESSAGE =
    "Sync pausado: apenas Wi‑Fi. Conecte-se ao Wi‑Fi ou desative essa opção nos Ajustes."

private fun batteryPolicyMessage(limitPercent: Int): String =
    "Sync pausado: bateria em $limitPercent% ou menos. Conecte o carregador ou espere a bateria passar de $limitPercent%."

/** Sync automático da nuvem espera a bateria. O toque em Sincronizar segue. */
internal fun automaticCloudPausedByBattery(
    batteryBlocked: Boolean,
    userInitiatedSync: Boolean,
): Boolean = batteryBlocked && !userInitiatedSync

/** Só Wi‑Fi segura o sync automático. O toque em Sincronizar segue nos dados móveis. */
internal fun automaticCloudPausedByWifi(
    wifiBlocked: Boolean,
    userInitiatedSync: Boolean,
): Boolean = wifiBlocked && !userInitiatedSync

/** Pausa por bateria ou Wi‑Fi não reabre miniaturas nem a listagem. */
internal fun shouldResumeWorkAfterSyncInterrupt(
    cancelReason: SyncCancelReason,
    batteryBlocked: Boolean,
    wifiBlocked: Boolean,
): Boolean {
    if (cancelReason == SyncCancelReason.USER) return false
    if (cancelReason == SyncCancelReason.BATTERY_POLICY || cancelReason == SyncCancelReason.WIFI_POLICY) {
        return false
    }
    if (batteryBlocked || wifiBlocked) return false
    return true
}

data class SyncUiState(
    val lastIndexedLocalCount: Int = 0,
    val pendingOperations: Int = 0,
    val lastMessage: String = "Pronto para sincronizar.",
    val isRunning: Boolean = false,
    val isOffline: Boolean = false,
    val progressPhase: SyncProgressPhase = SyncProgressPhase.IDLE,
    /** Linha principal do que está acontecendo agora (spinner). */
    val activityHeadline: String = "",
    /** Detalhes numéricos / sub-etapa (ex.: 1200/2943 itens). */
    val activityDetail: String = "",
    /** Percentual do processo inteiro, de 0 a 99. A notificação usa só este. */
    val syncProgressPercent: Int? = null,
    /** Percentual da operação atual, de 0 a 99. A tela Sync mostra a segunda barra. */
    val operationProgressPercent: Int? = null,
    /** Sync, preview e data de captura ainda no mesmo processo. */
    val groupedSyncProcess: Boolean = false,
    /** Arquivos em transferência agora (upload/download/miniatura), até 3 em paralelo. */
    val activeItems: List<ActiveSyncItem> = emptyList(),
    /** Fila da etapa atual: comparação, envio, registro na nuvem, miniaturas ou GPS. */
    val runQueue: List<SyncQueueDisplayRow> = emptyList(),
    /** Total no índice (miniaturas/GPS); a lista pode estar limitada a 1500 linhas. */
    val runQueueGlobalPending: Int? = null,
    /** Contagem de miniaturas (atualizada após sync / prefetch e ao abrir Sync). */
    val thumbnailStats: ThumbnailCacheStats? = null,
    /** Prefetch de miniaturas (sync ou 2º plano com tela Sync aberta). */
    val prefetchingThumbnails: Boolean = false,
    /** Job ou continuação de miniaturas ainda em curso, mesmo entre uma leva e outra. */
    val thumbnailWorkActive: Boolean = false,
    /** Jobs gerenciados / prefetch em 2º plano ainda sem flag de UI. */
    val extraCancellableWork: Boolean = false,
    /** Leitura de data de captura depois do sync. */
    val indexingCaptureDate: Boolean = false,
    /** Toque em Sincronizar agora, enquanto o serviço ainda pega o mutex. */
    val syncStartPending: Boolean = false,
    /** Sync automático esperando o uso da galeria. A tela mostra Pausado no lugar da barra. */
    val galleryUsePaused: Boolean = false,
) {
    /**
     * Sync, jobs gerenciados, preview ou data de captura em curso.
     * Enquanto isso a tela fica em rodando e **Sincronizar agora** espera.
     */
    val isSyncBusy: Boolean
        get() = isRunning || extraCancellableWork || prefetchingThumbnails ||
            thumbnailWorkActive || indexingCaptureDate || groupedSyncProcess ||
            syncStartPending ||
            progressPhase == SyncProgressPhase.PREFETCH_THUMBNAILS

    /** Passo geral em curso. Operações de cada arquivo ficam só na fila. */
    fun currentSyncOperationName(): String {
        if (galleryUsePaused) return "Pausado"
        if (activityHeadline.isNotBlank()) return activityHeadline
        if (progressPhase != SyncProgressPhase.IDLE) return progressPhase.runningHeadlineFallback()
        return "Sincronizando…"
    }

    /** Linha principal na aba Ajustes → Sync. */
    fun settingsSyncStatusHeadline(): String {
        if (galleryUsePaused) return "Pausado"
        if (!isSyncBusy) {
            return lastMessage.lineSequence().firstOrNull()?.trim().orEmpty()
        }
        if (activityHeadline.isNotBlank()) return activityHeadline
        if (progressPhase != SyncProgressPhase.IDLE) return progressPhase.runningHeadlineFallback()
        val message = lastMessage.lineSequence().firstOrNull()?.trim().orEmpty()
        if (message.isNotBlank() && message != "Pronto para sincronizar.") return message
        return "Sincronizando…"
    }
}

class SyncCoordinator(
    private val appContext: Context,
    private val localMediaRepository: LocalMediaRepository,
    private val oneDriveRepository: OneDriveRepository,
    private val dropboxRepository: com.onegallery.sync.data.dropbox.DropboxRepository,
    private val saOneDriveRepository: SaOneDriveRepository,
    private val localMirrorRepository: LocalMirrorRepository,
    private val syncMetadataDao: SyncMetadataDao,
    private val remoteListingSeenDao: RemoteListingSeenDao,
    private val userAlbumDao: UserAlbumDao,
    private val mediaCacheRepository: MediaCacheRepository,
    private val mediaLocationResolver: MediaLocationResolver,
    private val mediaCaptureTimeResolver: MediaCaptureTimeResolver,
    private val networkMonitor: NetworkMonitor,
    private val batteryMonitor: BatteryMonitor = BatteryMonitor(appContext),
    private val syncPreferences: SyncPreferences,
    private val cloudSyncBackendRegistry: CloudSyncBackendRegistry,
    private val mediaDeleteRequestRouter: MediaDeleteRequestRouter,
    private val appForegroundState: AppForegroundState,
    private val backgroundScope: CoroutineScope? = null,
) {
    suspend fun connectOneDriveFolder(treeUri: Uri): Result<Unit> {
        interruptSyncForConfigurationChange()
        return saOneDriveRepository.connectFolder(treeUri).onSuccess {
            restartAfterConfigurationChange()
            syncPreferences.syncMode = SyncMode.ONEDRIVE_FOLDER
            syncPreferences.hasCompletedSetup = true
        }
    }

    /**
     * Para o sync da nuvem na hora e deixa a galeria só no aparelho.
     * A indexação local seguinte usa a mesma função do sync.
     */
    suspend fun useLocalOnlyMode() {
        interruptSyncForConfigurationChange()
        syncPreferences.syncMode = SyncMode.LOCAL_ONLY
        syncPreferences.hasCompletedSetup = true
        syncPreferences.resumeCloudAfterLocalPrep = false
        restartAfterConfigurationChange()
    }

    fun useGraphMode() {
        syncPreferences.syncMode = SyncMode.ONEDRIVE_GRAPH
        syncPreferences.cloudProvider = com.onegallery.sync.data.cloud.CloudProvider.ONEDRIVE
        syncPreferences.hasCompletedSetup = true
    }

    suspend fun connectGraphSyncFolder(itemId: String, driveRelativePath: String, label: String) {
        interruptSyncForConfigurationChange()
        restartAfterConfigurationChange()
        oneDriveRepository.setSyncRoot(itemId, driveRelativePath, label)
        useGraphMode()
        syncPreferences.forceRemoteFullListingOnce = true
    }

    fun graphSyncRootLabel(): String? = oneDriveRepository.syncRootLabel()

    fun dropboxSyncRootLabel(): String? = dropboxRepository.syncRootLabel()

    suspend fun connectDropboxSyncFolder(path: String, label: String) {
        interruptSyncForConfigurationChange()
        restartAfterConfigurationChange()
        dropboxRepository.setSyncRoot(path, label)
        syncPreferences.syncMode = SyncMode.DROPBOX
        syncPreferences.cloudProvider = com.onegallery.sync.data.cloud.CloudProvider.DROPBOX
        syncPreferences.hasCompletedSetup = true
        syncPreferences.forceRemoteFullListingOnce = true
    }

    private fun usesDropbox(): Boolean = syncPreferences.syncMode == SyncMode.DROPBOX

    private fun usesCloudApi(): Boolean = syncPreferences.syncMode.usesCloudApi()

    fun cloudServiceName(): String = syncPreferences.syncMode.cloudServiceName()

    private fun syncingMessage(): String = syncPreferences.syncMode.syncingMessage()

    private fun preparingAccountDetail(): String =
        if (usesDropbox()) {
            "Conta Dropbox, rede, Wi‑Fi e bateria."
        } else {
            "Conta Microsoft, rede, Wi‑Fi e bateria."
        }

    /** O índice guarda segundos. Valores antigos do Dropbox vieram em milissegundos. */
    private fun remoteEpochSeconds(value: Long?): Long? {
        if (value == null || value <= 0L) return value
        return if (value > 10_000_000_000L) value / 1000L else value
    }

    private fun storedLocalHashFitsMode(hash: String?): Boolean {
        if (hash.isNullOrBlank()) return false
        val dropboxHash = com.onegallery.sync.data.dropbox.DropboxContentHash.looksLikeContentHash(hash)
        return if (usesDropbox()) dropboxHash else !dropboxHash
    }

    private fun localContentHash(file: File): String =
        if (usesDropbox()) {
            com.onegallery.sync.data.dropbox.DropboxContentHash.hex(file)
        } else {
            ContentFingerprint.quickXorHashBase64(file)
        }

    private fun localContentHash(input: java.io.InputStream): String =
        if (usesDropbox()) {
            com.onegallery.sync.data.dropbox.DropboxContentHash.hex(input)
        } else {
            ContentFingerprint.quickXorHashBase64(input)
        }

    fun mapLabelForCoordinates(latitude: Double, longitude: Double): String {
        return mediaLocationResolver.labelForCoordinates(latitude, longitude)
    }

    suspend fun useOneDriveLocalMirrorMode() {
        interruptSyncForConfigurationChange()
        restartAfterConfigurationChange()
        syncPreferences.syncMode = SyncMode.ONEDRIVE_LOCAL_MIRROR
        syncPreferences.hasCompletedSetup = true
    }

    fun localMirrorPathLabel(): String = localMirrorRepository.rootPathLabel()
    private val _state = MutableStateFlow(SyncUiState())
    val state: StateFlow<SyncUiState> = _state.asStateFlow()

    init {
        backgroundScope?.launch {
            _state.collect { ui ->
                if (!ui.isRunning && !ui.prefetchingThumbnails) {
                    SyncProcessMarker.clear(appContext.filesDir)
                }
            }
        }
        backgroundScope?.launch {
            while (true) {
                refreshGalleryUsePausedFromHold()
                kotlinx.coroutines.delay(120)
            }
        }
        refreshFirstSyncPending()
    }

    /** Sem sync concluído, o uso da galeria não segura o primeiro sincronismo. */
    private fun refreshFirstSyncPending() {
        com.onegallery.sync.ui.gallery.GalleryGridScrollGate.firstSyncPending =
            syncPreferences.lastBidirectionalSyncCompletedAtMs <= 0L
    }

    private fun markBidirectionalSyncCompleted() {
        syncPreferences.lastBidirectionalSyncCompletedAtMs = System.currentTimeMillis()
        com.onegallery.sync.ui.gallery.GalleryGridScrollGate.firstSyncPending = false
    }

    private val syncCancelRequested = AtomicBoolean(false)
    private val userInitiatedSyncActive = AtomicBoolean(false)
    private val galleryUsePauseRestart = AtomicBoolean(false)
    private val automaticCloudPhase = AtomicBoolean(false)
    private val syncCancelReason = AtomicReference(SyncCancelReason.NONE)
    private val syncEpoch = AtomicInteger(0)
    private val uiEpoch = AtomicInteger(0)
    private val activeLongTaskJob = AtomicReference<Job?>(null)
    private val managedSyncJobs = ConcurrentHashMap.newKeySet<Job>()
    private val userStopHooks = CopyOnWriteArrayList<() -> Unit>()
    /** Cache da passagem atual de indexação (evita re-varrer MediaStore no backfill). */
    private var indexPassLocalItemsById: Map<Long, LocalMediaItem> = emptyMap()
    /**
     * A última indexação local gravou arquivo novo, alteração de identidade ou exclusão.
     * GPS ausente sozinho não conta: isso não deve forçar a comparação com a nuvem.
     */
    private var lastLocalLibraryMutated: Boolean = true
    private val longTaskMutex = Mutex()
    private val onDemandOriginalMutexes = ConcurrentHashMap<String, Mutex>()
    private val foregroundGuard = SyncForegroundGuard(appContext)
    private val workerForegroundSession = AtomicBoolean(false)
    /** Worker de sync bidirecional. Miniatura em segundo plano não entra aqui. */
    private val syncWorkerSession = AtomicBoolean(false)
    private val uiSyncHandoff = UiSyncHandoffGate()
    private val foregroundWorkerJob = AtomicReference<Job?>(null)
    private var albumCoverRevisionJob: Job? = null
    private var libraryChangeIndexJob: Job? = null
    /** Foto ou vídeo novo no aparelho: a grade relê o índice sem o atraso do prefetch. */
    private val libraryChangeGalleryEpoch = MutableStateFlow(0L)
    private var bulkGalleryDisplayRefreshJob: Job? = null
    private var backgroundThumbPrefetchJob: Job? = null
    private val backgroundThumbPrefetchDeferred = java.util.concurrent.atomic.AtomicBoolean(false)
    /** Tela Sync aberta — prefetch de miniaturas pode rodar em 1º plano (fila visível na UI). */
    private val syncStatusScreenVisibleCount = AtomicInteger(0)
    private val pendingAlbumCoverPaths = ConcurrentHashMap.newKeySet<String>()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val bulkThumbnailPrefetchDepth = AtomicInteger(0)
    /** Índice, miniaturas, data e GPS do aparelho, antes da validação da nuvem. */
    @Volatile
    private var deviceLibraryPrepActive = false
    /** Na abertura do app, o sync automático espera a primeira janela da galeria. */
    private val deferAutoSyncUntilGalleryUsable = java.util.concurrent.atomic.AtomicBoolean(true)
    private val galleryMarkedUsableForAutoSync = java.util.concurrent.atomic.AtomicBoolean(false)
    /** A tela da galeria entrou neste processo. Sem isso, o WorkManager não espera pintura. */
    private val galleryUiStartedForAutoSync = java.util.concurrent.atomic.AtomicBoolean(false)
    private val thumbPrefetchAttemptsThisSession = ConcurrentHashMap<String, Int>()
    private val impossibleThumbRetryStarted = AtomicBoolean(false)
    private val galleryThumbnailService = GalleryThumbnailService(
        appContext = appContext,
        syncMetadataDao = syncMetadataDao,
        mediaCacheRepository = mediaCacheRepository,
        oneDriveRepository = oneDriveRepository,
        dropboxRepository = dropboxRepository,
        localMediaRepository = localMediaRepository,
        syncPreferences = syncPreferences,
        networkMonitor = networkMonitor,
        mediaDeleteRequestRouter = mediaDeleteRequestRouter,
        localIndexPassItems = { indexPassLocalItemsById },
    )
    private val galleryThumbnailIndex = GalleryThumbnailIndex(
        syncMetadataDao = syncMetadataDao,
        syncPreferences = syncPreferences,
        thumbnails = galleryThumbnailService,
        thumbPrefetchAttemptsThisSession = thumbPrefetchAttemptsThisSession,
    )
    private val thumbnailSyncHost = SyncCoordinatorThumbnailSyncHost()
    private val thumbnailSyncPipeline = ThumbnailSyncPipeline(
        syncMetadataDao = syncMetadataDao,
        mediaCacheRepository = mediaCacheRepository,
        thumbnails = galleryThumbnailService,
        host = thumbnailSyncHost,
    )
    private val thumbnailPrefetchRunner = ThumbnailPrefetchRunner(thumbnailSyncHost)
    private val thumbnailPostSyncEngine = ThumbnailPostSyncEngine(thumbnailSyncHost, thumbnailPrefetchRunner)
    private val syncGalleryThumbnailEngine = SyncGalleryThumbnailEngine(
        syncMetadataDao = syncMetadataDao,
        mediaCacheRepository = mediaCacheRepository,
        thumbnails = galleryThumbnailService,
        host = thumbnailSyncHost,
    )
    private val syncThumbnailOrchestrator = SyncThumbnailOrchestrator(
        engine = syncGalleryThumbnailEngine,
        host = thumbnailSyncHost,
    )

    val thumbnailCache: GalleryThumbnailCache
        get() = galleryThumbnailService
    /** Retriever/loadThumbnail bloqueiam. O teto do pool é 16. */
    private val thumbnailPrefetchBlocking =
        Executors.newFixedThreadPool(MAX_THUMBNAIL_PARALLELISM).asCoroutineDispatcher()
    private val lastActiveItemProgressPostMs = ConcurrentHashMap<String, Long>()
    private var lastNotificationRefreshMs = 0L
    private var lastNotificationStatusKey = ""
    /** Sync, preview e data de captura entram no mesmo percentual. */
    private var groupedSyncProcess = false
    private val groupedForegroundHeld = AtomicBoolean(false)
    private var thumbnailOverallTotal = 0
    private val thumbnailOverallDone = AtomicInteger(0)
    private val thumbnailOverallLock = Any()
    /** Caminhos enviados à nuvem nesta execução — só estes entram em “liberar após sync”. */
    private val pathsUploadedThisSync = mutableSetOf<String>()

    /** Exclusão confirmada pelo usuário. O sync em andamento não regrava essas linhas. */
    private val userDeletedPaths = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    /** Caminhos que a listagem incremental marcou como apagados na nuvem. */
    private val remoteRemovedCanonicalPaths = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private val remoteDeleteQueue = Channel<String>(Channel.UNLIMITED)
    private val remoteDeleteWorkerStarted = AtomicBoolean(false)
    private val _userDeleteRestored = MutableSharedFlow<List<String>>(extraBufferCapacity = 16)

    /** A exclusão remota falhou e o item voltou a poder aparecer na galeria. */
    val userDeleteRestored: SharedFlow<List<String>> = _userDeleteRestored.asSharedFlow()
    private val thumbnailStatsRefreshMutex = Mutex()
    private var lastThumbnailStatsRefreshMs = 0L
    private var thumbnailStatsRefreshScheduled = false

    init {
        mediaCacheRepository.onThumbnailCommitted = onThumbnailCommitted@{ canonicalPath ->
            com.onegallery.sync.ui.gallery.GalleryThumbRevisionBus.onThumbnailCommitted(
                canonicalPath,
            )
            scheduleAlbumCoverRevisionForPath(canonicalPath)
            scheduleThumbnailStatsRefresh(debounceMs = 4_000L)
            scheduleGalleryDisplayRefreshCoalesced()
        }
        backgroundScope?.launch(Dispatchers.IO) {
            // A abertura da galeria lê o mesmo Room. As estatísticas esperam a grade.
            delay(INDEX_STATS_OPEN_DEFER_MS)
            refreshIndexUsageStats()
            syncMetadataDao.observeGalleryIndexSignature()
                .distinctUntilChanged()
                .sample(INDEX_STATS_SAMPLE_MS)
                .collect { refreshIndexUsageStats() }
        }
    }

    private suspend fun refreshIndexUsageStats() {
        val row = runCatching {
            syncMetadataDao.queryIndexStats(indexStatsSqlQuery)
        }.getOrNull() ?: return
        _syncIndexStats.value = row
        syncPreferences.saveCachedIndexStats(row)
    }

    fun scheduleThumbnailStatsRefresh(debounceMs: Long = 0L) {
        val scope = backgroundScope ?: return
        if (thumbnailStatsRefreshScheduled) return
        thumbnailStatsRefreshScheduled = true
        scope.launch(Dispatchers.Default) {
            if (debounceMs > 0L) delay(debounceMs)
            thumbnailStatsRefreshScheduled = false
            refreshThumbnailCacheStats(force = false)
        }
    }

    suspend fun refreshThumbnailCacheStats(force: Boolean = true) {
        thumbnailStatsRefreshMutex.withLock {
            val now = System.currentTimeMillis()
            if (!force && now - lastThumbnailStatsRefreshMs < THUMBNAIL_STATS_MIN_REFRESH_MS) return
            lastThumbnailStatsRefreshMs = now
            val stats = computeThumbnailCacheStats()
            _state.update { it.copy(thumbnailStats = stats) }
        }
    }

    private suspend fun computeThumbnailCacheStats(): ThumbnailCacheStats = withContext(Dispatchers.Default) {
        val rows = syncMetadataDao.getAll()
        var eligible = 0
        var withThumb = 0
        for (row in rows) {
            if (!rowCanBuildThumbnail(row)) continue
            eligible++
            if (mediaCacheRepository.thumbnailIfCached(row.canonicalPath, row.oneDriveItemId) != null) {
                withThumb++
            }
        }
        ThumbnailCacheStats(
            indexTotal = rows.size,
            indexedEligible = eligible,
            indexedWithThumbnail = withThumb,
            indexedPending = (eligible - withThumb).coerceAtLeast(0),
            savedOnDisk = mediaCacheRepository.countThumbFilesOnDisk(),
        )
    }

    /** Durante prefetch em massa: atualiza grade/álbuns em lote (sem ANR). */
    private fun scheduleGalleryDisplayRefreshCoalesced() {
        val scope = backgroundScope
        if (scope == null) {
            notifyGalleryDisplayRefresh()
            return
        }
        bulkGalleryDisplayRefreshJob?.cancel()
        bulkGalleryDisplayRefreshJob = scope.launch {
            val waitMs = when {
                deviceLibraryPrepActive -> GALLERY_METADATA_DEBOUNCE_MS
                _state.value.progressPhase == SyncProgressPhase.INDEXING_LOCAL ||
                    _state.value.progressPhase == SyncProgressPhase.REGISTERING_CLOUD_ONLY ->
                    GALLERY_METADATA_DEBOUNCE_MS
                bulkThumbnailPrefetchDepth.get() > 0 -> GALLERY_DISPLAY_REFRESH_DURING_PREFETCH_MS
                else -> GALLERY_DISPLAY_REFRESH_COALESCE_MS
            }
            delay(waitMs)
            notifyGalleryDisplayRefresh()
        }
    }

    private fun setSyncProgress(
        phase: SyncProgressPhase,
        headline: String,
        detail: String = "",
        alsoUpdateLastMessage: Boolean = true,
        done: Int? = null,
        total: Int? = null,
        percentOverride: Int? = null,
        indeterminate: Boolean = false,
    ) {
        if (syncCancelRequested.get()) return
        if (syncEpoch.get() != uiEpoch.get()) return
        if (galleryUseHoldFreezesProgress()) {
            setGalleryUsePaused(true)
            return
        }
        val thumbCounts = if (
            phase == SyncProgressPhase.PREFETCH_THUMBNAILS &&
            (done == null || total == null) &&
            thumbnailOverallTotal > 0
        ) {
            thumbnailOverallDone.get().coerceAtMost(thumbnailOverallTotal) to thumbnailOverallTotal
        } else {
            null
        }
        val countedDone = done ?: thumbCounts?.first
        val countedTotal = total ?: thumbCounts?.second
        val slice = operationSlicePercent(countedDone, countedTotal)
        var statusChanged = false
        _state.update { state ->
            if (syncCancelRequested.get() || syncEpoch.get() != uiEpoch.get()) return@update state
            val captureDuringPreview = groupedSyncProcess &&
                phase == SyncProgressPhase.BACKFILL_CAPTURE_DATE &&
                state.prefetchingThumbnails
            val previewDuringCoreSync = groupedSyncProcess &&
                state.isRunning &&
                (
                    phase == SyncProgressPhase.PREFETCH_THUMBNAILS ||
                        phase == SyncProgressPhase.BACKFILL_CAPTURE_DATE
                    )
            val pipeline = if (indeterminate || captureDuringPreview || previewDuringCoreSync) {
                null
            } else {
                percentOverride ?: syncOverallPercent(phase, countedDone, countedTotal)
            }
            val nextPercent = when {
                indeterminate -> null
                groupedSyncProcess && pipeline != null ->
                    maxOf(state.syncProgressPercent ?: 0, pipeline)
                groupedSyncProcess -> state.syncProgressPercent ?: percentOverride ?: 0
                percentOverride != null -> percentOverride
                slice != null -> slice
                pipeline != null -> maxOf(state.syncProgressPercent ?: 0, pipeline)
                else -> state.syncProgressPercent ?: 0
            }
            val nextSlice = when {
                indeterminate -> null
                slice != null -> slice
                phase != state.progressPhase -> 0
                else -> state.operationProgressPercent ?: 0
            }
            statusChanged = nextPercent != state.syncProgressPercent ||
                nextSlice != state.operationProgressPercent ||
                headline != state.activityHeadline
            state.copy(
                progressPhase = phase,
                activityHeadline = headline,
                activityDetail = detail,
                syncProgressPercent = nextPercent,
                operationProgressPercent = nextSlice,
                lastMessage = if (alsoUpdateLastMessage && detail.isNotBlank()) {
                    "$headline\n$detail"
                } else if (alsoUpdateLastMessage) {
                    headline
                } else {
                    state.lastMessage
                },
            )
        }
        if (statusChanged) noteSyncNotificationStatusChanged(force = true)
        val step = if (detail.isBlank()) headline else "$headline — $detail"
        SyncProcessMarker.note(
            filesDir = appContext.filesDir,
            foreground = appForegroundState.isInForeground(),
            step = step,
        )
    }

    /** Interrompe sync, miniaturas, indexação e outros jobs gerenciados. */
    fun requestStop() {
        cancelActiveSync(
            SyncCancelReason.USER,
            applyUserCooldown = true,
            inProgressMessage = "Parando…",
        )
    }

    fun requestCancelSync() = requestStop()

    /**
     * Para o sync em curso na hora, sem a pausa do **Parar**.
     * Zerar o índice, trocar a pasta e mudar para galeria local chamam isto antes do próximo passo.
     */
    suspend fun interruptSyncForConfigurationChange() {
        val caller = coroutineContext[Job]
        val busy = _state.value.isSyncBusy ||
            activeLongTaskJob.get()?.isActive == true ||
            managedSyncJobs.any { it.isActive && it !== caller } ||
            longTaskMutex.isLocked
        if (busy) {
            cancelActiveSync(
                reason = SyncCancelReason.NONE,
                applyUserCooldown = false,
                inProgressMessage = "Parando…",
                keepJob = caller,
            )
            val startedAt = System.currentTimeMillis()
            while (System.currentTimeMillis() - startedAt < 20_000L) {
                val longActive = activeLongTaskJob.get()?.isActive == true
                val otherJobs = managedSyncJobs.any { it.isActive && it !== caller }
                if (!longActive && !otherJobs && !longTaskMutex.isLocked) break
                delay(40)
            }
        }
        resetSyncCancel()
    }

    fun registerUserStopHook(hook: () -> Unit) {
        userStopHooks.add(hook)
    }

    fun unregisterUserStopHook(hook: () -> Unit) {
        userStopHooks.remove(hook)
    }

    private fun fireUserStopHooks() {
        userStopHooks.forEach { hook -> runCatching(hook) }
    }

    private fun refreshExtraCancellableWork() {
        val extra =
            managedSyncJobs.any { it.isActive } ||
                (
                    activeLongTaskJob.get()?.isActive == true &&
                        !_state.value.isRunning
                    )
        _state.update { state ->
            if (state.extraCancellableWork == extra) state
            else state.copy(extraCancellableWork = extra)
        }
        settleStoppedUiIfIdle()
        if (
            !violatesBatteryPolicy() &&
            _state.value.lastMessage.startsWith("Sync pausado: bateria")
        ) {
            releaseBatteryPauseUiIfIdle()
        }
    }

    /** Quando o trabalho cancelado termina, tira o “Parando…” para o próximo sync começar limpo. */
    private fun settleStoppedUiIfIdle() {
        if (!syncCancelRequested.get()) return
        if (_state.value.isRunning) return
        if (managedSyncJobs.any { it.isActive }) return
        if (activeLongTaskJob.get()?.isActive == true) return
        if (_state.value.activityHeadline != "Parando…") return
        _state.update { state ->
            state.copy(
                progressPhase = SyncProgressPhase.IDLE,
                activityHeadline = "",
                activityDetail = "",
                lastMessage = completedMessageForCancelReason(syncCancelReason.get()),
            )
        }
    }

    /** Jobs de sync/index lançados fora do mutex (fila, galeria, WorkManager). */
    fun registerManagedSyncJob(job: Job) {
        managedSyncJobs.add(job)
        refreshExtraCancellableWork()
        job.invokeOnCompletion {
            managedSyncJobs.remove(job)
            refreshExtraCancellableWork()
        }
    }

    /** Interrompe sync em andamento quando a política “apenas Wi‑Fi” não permite a rede atual. */
    fun cancelSyncForWifiPolicy() {
        cancelActiveSync(
            SyncCancelReason.WIFI_POLICY,
            applyUserCooldown = false,
            inProgressMessage = WIFI_POLICY_MESSAGE,
        )
    }

    /**
     * Chamado ao alterar o toggle “Sync apenas em Wi‑Fi” nos Ajustes.
     * Se ligar sem Wi‑Fi, para sync ativo; se desligar, o caller deve disparar sync.
     */
    fun onWifiOnlyPreferenceChanged(enabled: Boolean) {
        if (userInitiatedSyncActive.get()) return
        if (enabled && syncPreferences.wifiOnly && violatesWifiOnlyPolicy()) {
            cancelSyncForWifiPolicy()
        }
    }

    /** Sync manual em curso não para só porque saiu do Wi‑Fi. */
    fun manualSyncIgnoresWifiPolicy(): Boolean = userInitiatedSyncActive.get()

    fun violatesWifiOnlyPolicy(): Boolean {
        return syncPreferences.wifiOnly && networkMonitor.isOnline() && !networkMonitor.isUnmetered()
    }

    /** Só Wi‑Fi segura o sync automático da nuvem. */
    fun wifiPausesAutomaticCloud(): Boolean =
        automaticCloudPausedByWifi(
            wifiBlocked = violatesWifiOnlyPolicy(),
            userInitiatedSync = userInitiatedSyncActive.get(),
        )

    fun violatesBatteryPolicy(): Boolean = batteryMonitor.blocksSync(syncPreferences)

    /** Bateria baixa segura só o sync automático da nuvem. */
    fun batteryPausesAutomaticCloud(): Boolean =
        automaticCloudPausedByBattery(
            batteryBlocked = violatesBatteryPolicy(),
            userInitiatedSync = userInitiatedSyncActive.get(),
        )

    private fun batteryPolicyMessage(): String =
        batteryPolicyMessage(syncPreferences.pauseSyncBatteryPercent)

    /** Para sync e miniaturas quando a bateria cai ao limite escolhido, sem estar carregando. */
    fun cancelSyncForBatteryPolicy() {
        cancelActiveSync(
            SyncCancelReason.BATTERY_POLICY,
            applyUserCooldown = false,
            inProgressMessage = batteryPolicyMessage(),
        )
    }

    /**
     * Chamado quando a bateria, o carregador ou a regra dos Ajustes mudam.
     * Ao sair do limite, o sync automático pode seguir.
     */
    fun onBatteryChanged(wasBlocked: Boolean) {
        if (violatesBatteryPolicy()) {
            // Sincronizar agora segue, inclusive a nuvem. Índice e miniatura do aparelho também.
            if (userInitiatedSyncActive.get()) return
            if (automaticCloudPhase.get()) {
                oneDriveRepository.cancelInFlightCalls()
                dropboxRepository.cancelInFlightCalls()
            }
            val ui = _state.value
            if (!ui.isRunning && ui.lastMessage != batteryPolicyMessage()) {
                _state.update { it.copy(lastMessage = batteryPolicyMessage()) }
            }
            return
        }
        if (wasBlocked && syncCancelReason.get() == SyncCancelReason.BATTERY_POLICY) {
            resetSyncCancel()
        }
        if (wasBlocked) {
            releaseBatteryPauseUiIfIdle()
        }
    }

    /** Com o carregador, a pausa da bateria solta a tela e o botão se o trabalho já parou. */
    private fun releaseBatteryPauseUiIfIdle() {
        if (_state.value.isRunning) return
        if (managedSyncJobs.any { it.isActive }) return
        if (activeLongTaskJob.get()?.isActive == true) return
        if (backgroundThumbPrefetchJob?.isActive == true) return
        val paused = batteryPolicyMessage()
        _state.update { state ->
            val message = state.lastMessage
            state.copy(
                isRunning = false,
                groupedSyncProcess = false,
                prefetchingThumbnails = false,
                thumbnailWorkActive = false,
                indexingCaptureDate = false,
                extraCancellableWork = false,
                syncStartPending = false,
                progressPhase = SyncProgressPhase.IDLE,
                activityHeadline = "",
                activityDetail = "",
                syncProgressPercent = null,
                operationProgressPercent = null,
                runQueue = emptyList(),
                activeItems = emptyList(),
                lastMessage = if (message == paused || message.startsWith("Sync pausado: bateria")) {
                    "Pronto para sincronizar."
                } else {
                    message
                },
            )
        }
        groupedSyncProcess = false
        releaseGroupedForeground()
        releaseForegroundIfIdle()
        dismissIdleSyncNotification()
    }

    /** Liga, desliga ou muda o percentual. Devolve true se o sync deixou de estar bloqueado. */
    fun onBatteryPausePreferenceChanged(wasBlocked: Boolean): Boolean {
        onBatteryChanged(wasBlocked)
        return wasBlocked && !violatesBatteryPolicy()
    }

    private fun cancelActiveSync(
        reason: SyncCancelReason,
        applyUserCooldown: Boolean,
        inProgressMessage: String,
        keepJob: Job? = null,
    ) {
        fireUserStopHooks()
        syncEpoch.incrementAndGet()
        syncCancelReason.set(reason)
        syncCancelRequested.set(true)
        syncPreferences.syncServiceRunActive = false
        oneDriveRepository.cancelInFlightCalls()
        dropboxRepository.cancelInFlightCalls()
        if (applyUserCooldown) {
            syncPreferences.pauseAutoSyncAfterUserCancel()
        }
        BackgroundSyncScheduler.cancelPendingSyncWork(appContext)
        if (reason == SyncCancelReason.WIFI_POLICY) {
            BackgroundSyncScheduler.enqueueThumbnailContinuation(
                context = appContext,
                prefs = syncPreferences,
                delaySeconds = ThumbnailContinuationPolicy.NORMAL_DELAY_SECONDS,
            )
        }
        stopThumbnailPrefetchForCancel(inProgressMessage)
        setThumbnailWorkActive(false)
        endGroupedSyncProcess()
        _state.update {
            it.copy(
                isRunning = false,
                groupedSyncProcess = false,
                progressPhase = SyncProgressPhase.IDLE,
                activityHeadline = inProgressMessage,
                activityDetail = "",
                syncProgressPercent = null,
                operationProgressPercent = null,
                runQueue = emptyList(),
                activeItems = emptyList(),
                lastMessage = inProgressMessage,
            )
        }
        cancelAllManagedSyncJobs(inProgressMessage, keepJob)
        bulkGalleryDisplayRefreshJob?.cancel()
        val job = activeLongTaskJob.get()
        if (job != null && job !== keepJob) {
            job.cancel(CancellationException(inProgressMessage))
        }
        refreshExtraCancellableWork()
    }

    private fun cancelAllManagedSyncJobs(message: String, keepJob: Job? = null) {
        val cancelError = CancellationException(message)
        managedSyncJobs.toList().forEach { job ->
            if (job.isActive && job !== keepJob) {
                job.cancel(cancelError)
            }
        }
    }

    /** Para prefetch de miniaturas ao cancelar — evita isSyncBusy preso e fila fantasma. */
    private fun stopThumbnailPrefetchForCancel(inProgressMessage: String) {
        backgroundThumbPrefetchJob?.cancel()
        backgroundThumbPrefetchJob = null
        while (bulkThumbnailPrefetchDepth.get() > 0) {
            bulkThumbnailPrefetchDepth.decrementAndGet()
        }
        clearThumbnailOverallProgress()
        clearRunQueueAndActiveTransfers()
        _state.update {
            it.copy(
                prefetchingThumbnails = false,
                progressPhase = SyncProgressPhase.IDLE,
                activityHeadline = inProgressMessage,
                activityDetail = "",
                lastMessage = if (syncCancelReason.get() == SyncCancelReason.USER) {
                    autoSyncPausedMessage("Operação interrompida.")
                } else {
                    "Operação interrompida."
                },
            )
        }
        refreshExtraCancellableWork()
    }

    private fun completedMessageForCancelReason(reason: SyncCancelReason): String {
        return when (reason) {
            SyncCancelReason.WIFI_POLICY -> WIFI_POLICY_MESSAGE
            SyncCancelReason.BATTERY_POLICY -> batteryPolicyMessage()
            SyncCancelReason.USER -> autoSyncPausedMessage("Operação interrompida.")
            SyncCancelReason.NONE -> "Operação interrompida."
        }
    }

    private fun cancellationResultMessage(): String {
        val reason = syncCancelReason.get()
        // Bateria e Wi‑Fi continuam marcados até a regra liberar. Senão a listagem volta a andar.
        if (reason != SyncCancelReason.BATTERY_POLICY && reason != SyncCancelReason.WIFI_POLICY) {
            syncCancelReason.set(SyncCancelReason.NONE)
        }
        return when (reason) {
            SyncCancelReason.WIFI_POLICY -> WIFI_POLICY_MESSAGE
            SyncCancelReason.BATTERY_POLICY -> batteryPolicyMessage()
            SyncCancelReason.USER -> autoSyncPausedMessage("Operação cancelada.")
            SyncCancelReason.NONE -> autoSyncPausedMessage("Operação cancelada.")
        }
    }

    /** Depois de uma pausa por bateria ou Wi‑Fi, miniaturas e a listagem ficam paradas. */
    private fun shouldResumeWorkAfterInterrupt(): Boolean {
        return shouldResumeWorkAfterSyncInterrupt(
            cancelReason = syncCancelReason.get(),
            batteryBlocked = violatesBatteryPolicy(),
            wifiBlocked = violatesWifiOnlyPolicy(),
        )
    }

    private fun finishInterruptedSync(cancelled: Boolean, userCancelled: Boolean) {
        if (!cancelled || userCancelled) return
        if (!shouldResumeWorkAfterInterrupt()) return
        resetSyncCancel()
        scheduleThumbnailPrefetchAfterInterrupt()
    }

    fun autoSyncPausedRemainingMs(): Long = syncPreferences.autoSyncPausedRemainingMs()

    private fun autoSyncPausedMessage(prefix: String): String {
        val minutes = (syncPreferences.autoSyncPausedRemainingMs() / 60_000L).coerceAtLeast(1L)
        return "$prefix Sync automático pausado ~${minutes} min (use Sincronizar agora quando quiser)."
    }

    private fun ensureAutoSyncAllowed(userInitiated: Boolean): Result<Unit>? {
        if (userInitiated || !syncPreferences.isAutoSyncPaused()) return null
        val msg = autoSyncPausedMessage("Sync automático em pausa após cancelamento.")
        _state.value = _state.value.copy(
            isRunning = false,
            activeItems = emptyList(),
            runQueue = emptyList(),
            lastMessage = msg,
        )
        return Result.failure(IllegalStateException(msg))
    }

    private suspend fun bindActiveLongTaskJob() {
        val job = coroutineContext[Job] ?: return
        activeLongTaskJob.set(job)
        registerManagedSyncJob(job)
        job.invokeOnCompletion {
            activeLongTaskJob.compareAndSet(job, null)
            refreshExtraCancellableWork()
        }
        refreshExtraCancellableWork()
    }

    private suspend fun prepareSyncSession(userInitiated: Boolean) {
        if (userInitiated) {
            resetSyncCancel()
        } else {
            ensureNotCancelled()
        }
        syncPreferences.extendMediaLibraryWatchSuppression(
            SyncPreferences.MEDIA_LIBRARY_SUPPRESS_DURING_SYNC_MS,
        )
        thumbPrefetchAttemptsThisSession.clear()
        pathsUploadedThisSync.clear()
    }

    suspend fun refreshPendingTransferCache() {
        val pending = syncMetadataDao.countPendingUploadOperations() +
            syncMetadataDao.countPendingDownloadOperations()
        syncPreferences.cachedPendingTransferCount = pending
    }

    /** Sync automático (WorkManager / rede / MediaStore) sem pendências urgentes. */
    suspend fun shouldDeferAutomaticBidirectionalSync(): Boolean {
        if (syncPreferences.isAutoSyncPaused()) return true
        if (_state.value.isRunning) return true
        if (deviceLibraryPrepActive) return true
        if (automaticSyncDeferredForGalleryStartup()) return true
        refreshPendingTransferCache()
        return syncPreferences.millisUntilBackgroundSyncAllowed() > 0L
    }

    /** A activity ou o ViewModel da galeria existem neste processo. */
    fun noteGalleryUiStarted() {
        galleryUiStartedForAutoSync.set(true)
    }

    /**
     * Sync, prefetch e varredura esperam a janela visível quando a galeria abriu.
     * Sem tela, não segura o processo. Sincronizar agora não passa por aqui.
     */
    suspend fun awaitGalleryVisibleBeforeCompetingWork() {
        val started = android.os.SystemClock.uptimeMillis()
        while (android.os.SystemClock.uptimeMillis() - started < 15_000L) {
            val uiStarted = galleryUiStartedForAutoSync.get()
            if (uiStarted && galleryMarkedUsableForAutoSync.get()) return
            if (!uiStarted && android.os.SystemClock.uptimeMillis() - started >= 2_000L) return
            kotlinx.coroutines.delay(40)
        }
    }

    /** Expõe a trava de cold start para testes. */
    internal fun automaticSyncDeferredForGalleryStartup(): Boolean =
        galleryStartupHoldsAutoSync(
            deferUntilUsable = deferAutoSyncUntilGalleryUsable.get(),
            markedUsable = galleryMarkedUsableForAutoSync.get(),
            galleryUiStarted = galleryUiStartedForAutoSync.get(),
            appInForeground = appForegroundState.isInForeground(),
            processVisibleToUser = processVisibleToUser(),
        )

    private fun processVisibleToUser(): Boolean {
        val info = ActivityManager.RunningAppProcessInfo()
        ActivityManager.getMyMemoryState(info)
        return info.importance <= ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND
    }

    /**
     * Chamado quando a primeira janela visível já foi pintada, ou a grade vazia
     * depois do snapshot. Libera o sync automático após um curto atraso.
     */
    fun markGalleryUsableForAutoSync() {
        if (!galleryMarkedUsableForAutoSync.compareAndSet(false, true)) return
        deferAutoSyncUntilGalleryUsable.set(false)
        kickThumbnailPrefetchIfIdle()
        val scope = backgroundScope ?: return
        scope.launch(Dispatchers.IO) {
            if (!syncPreferences.backgroundSyncAlwaysEnabled || !syncPreferences.hasCompletedSetup) return@launch
            if (syncPreferences.syncMode == SyncMode.LOCAL_ONLY) return@launch
            if (syncPreferences.isAutoSyncPaused()) return@launch
            delay(GALLERY_AUTO_SYNC_DELAY_AFTER_USABLE_MS)
            if (_state.value.isRunning) return@launch
            if (shouldDeferAutomaticBidirectionalSync()) {
                BackgroundSyncScheduler.enqueueDeferredAutoSync(appContext, syncPreferences)
            } else {
                BackgroundSyncScheduler.enqueueSyncSoon(
                    context = appContext,
                    prefs = syncPreferences,
                    delaySeconds = 0L,
                )
            }
        }
    }

    private fun isUserCancellation(): Boolean =
        syncCancelReason.get() == SyncCancelReason.USER

    /**
     * Verifica o índice contra aparelho + pasta na nuvem e remove entradas órfãs.
     * Também aplica recriação pendente após troca de pasta.
     */
    suspend fun runIndexSanitation(userInitiated: Boolean = true): Result<IndexSanitizeResult> {
        ensureAutoSyncAllowed(userInitiated)?.let { denied ->
            return Result.failure(denied.exceptionOrNull() ?: IllegalStateException("Sync pausado"))
        }
        return longTaskMutex.withLock {
            withSyncForeground {
            withContext(Dispatchers.Default) {
                try {
                    prepareSyncSession(userInitiated)
                } catch (cancelled: CancellationException) {
                    return@withContext Result.failure(cancelled)
                }
                runCatching {
                    bindActiveLongTaskJob()
                    uiEpoch.set(syncEpoch.get())
                    _state.value = _state.value.copy(
                        isRunning = true,
                        progressPhase = SyncProgressPhase.SANITIZING_INDEX,
                        activityHeadline = "Verificando índice da galeria…",
                        activityDetail = "Lendo o aparelho e conferindo entradas órfãs.",
                        lastMessage = "Verificando índice da galeria…",
                        syncProgressPercent = 1,
                        runQueue = emptyList(),
                        activeItems = emptyList(),
                    )
                    refreshSyncNotification()
                    awaitGalleryUseBeforeNextSyncFile()
                    val items = localMediaRepository.loadAllMedia()
                    indexPassLocalItemsById = items.associateBy { it.id }
                    val seenLocalIds = items.map { it.id }.toSet()
                    val indexPass = applyLocalIndexPass(items, lightMetadataOnly = true)
                    val seenPaths = indexPass.seenPaths
                    reconcileMissingLocalItems(seenPaths)
                    healAllStaleLocalCopyMetadata()
                    setSyncProgress(
                        SyncProgressPhase.SANITIZING_INDEX,
                        "Verificando índice da galeria…",
                        "Conferindo a pasta na nuvem.",
                        percentOverride = 60,
                    )
                    val remoteListingAvailable: Boolean
                    val remotePaths: Set<String> = when (syncPreferences.syncMode) {
                        SyncMode.LOCAL_ONLY -> {
                            remoteListingAvailable = true
                            emptySet()
                        }
                        else -> if (networkMonitor.isOnline()) {
                            remoteListingAvailable = true
                            val listing = listRemoteFiles(userInitiated = userInitiated).getOrThrow()
                            fullListingSeen = !listing.incremental
                            applyCloudDeletionsToDevice(listing.unresolvedDeltaSkips)
                            remotePathsFromListing()
                        } else {
                            remoteListingAvailable = false
                            emptySet()
                        }
                    }
                    val sanitized = runIndexSanitizePass(
                        seenLocalCanonicalPaths = seenPaths,
                        seenLocalMediaIds = seenLocalIds,
                        remoteCanonicalPaths = remotePaths,
                        remoteListingAvailable = remoteListingAvailable,
                    )
                    indexPassLocalItemsById = emptyMap()
                    _state.value = _state.value.copy(
                        isRunning = false,
                        activeItems = emptyList(),
                        progressPhase = SyncProgressPhase.IDLE,
                        activityHeadline = "",
                        activityDetail = "",
                        syncProgressPercent = null,
                        operationProgressPercent = null,
                        lastMessage = buildSanitizeMessage(rebuilt = false, sanitized),
                    )
                    sanitized.copy(fullRebuild = sanitized.fullRebuild)
                }.onFailure { error ->
                    indexPassLocalItemsById = emptyMap()
                    val cancelled = error is CancellationException || isComposeScopeCancellation(error)
                    val userCancelled = cancelled && isUserCancellation()
                    _state.value = _state.value.copy(
                        isRunning = false,
                        activeItems = emptyList(),
                        progressPhase = SyncProgressPhase.IDLE,
                        activityHeadline = "",
                        activityDetail = "",
                        syncProgressPercent = null,
                        operationProgressPercent = null,
                        lastMessage = when {
                            cancelled -> cancellationResultMessage()
                            else -> {
                                com.onegallery.sync.debug.DebugCrashLog.record("índice", error)
                                error.message ?: "Falha na manutenção do índice."
                            }
                        },
                    )
                    if (cancelled && !userCancelled && shouldResumeWorkAfterInterrupt()) {
                        resetSyncCancel()
                    }
                }
            }
            }
        }
    }

    /**
     * Apaga só o índice local (SQLite + cache de miniaturas/originais do app).
     * Não remove fotos/vídeos da galeria Samsung nem arquivos no OneDrive.
     * O próximo sync reconstrói a partir do aparelho e da pasta na nuvem.
     */
    suspend fun resetSyncIndexForFreshStart(userInitiated: Boolean = true): Result<Unit> {
        interruptSyncForConfigurationChange()
        ensureAutoSyncAllowed(userInitiated)?.let { denied ->
            return Result.failure(denied.exceptionOrNull() ?: IllegalStateException("Sync pausado"))
        }
        _state.value = _state.value.copy(
            isRunning = true,
            progressPhase = SyncProgressPhase.PREPARING,
            activityHeadline = "Zerando índice…",
            activityDetail = "Preparando para apagar o índice e o cache.",
            lastMessage = "Zerando índice…",
            syncProgressPercent = 1,
            runQueue = emptyList(),
            activeItems = emptyList(),
        )
        foregroundGuard.enter(syncNotificationStatusText())
        return try {
            longTaskMutex.withLock {
                withSyncForeground {
                    withContext(Dispatchers.IO) {
                        runCatching {
                            prepareSyncSession(userInitiated)
                            uiEpoch.set(syncEpoch.get())
                            bindActiveLongTaskJob()
                            setSyncProgress(
                                SyncProgressPhase.PREPARING,
                                "Zerando índice…",
                                "Apagando o índice e o cache de miniaturas.",
                                percentOverride = 2,
                            )
                            clearSyncIndex { detail, done, total ->
                                ensureNotCancelled()
                                val percent = 2 + ((done * 5) / total.coerceAtLeast(1))
                                setSyncProgress(
                                    SyncProgressPhase.PREPARING,
                                    "Zerando índice…",
                                    detail,
                                    percentOverride = percent,
                                )
                            }
                            ensureNotCancelled()
                            setSyncProgress(
                                SyncProgressPhase.PREPARING,
                                "Zerando índice…",
                                "O próximo passo indexa os arquivos do aparelho.",
                                percentOverride = 8,
                            )
                            _state.value = _state.value.copy(
                                isRunning = false,
                                runQueue = emptyList(),
                                activeItems = emptyList(),
                                progressPhase = SyncProgressPhase.IDLE,
                                activityHeadline = "",
                                activityDetail = "",
                                syncProgressPercent = null,
                                operationProgressPercent = null,
                                lastMessage = "Índice zerado. Começando o sincronismo para reconstruir.",
                            )
                        }.onFailure { error ->
                            val cancelled = error is CancellationException || isComposeScopeCancellation(error)
                            _state.value = _state.value.copy(
                                isRunning = false,
                                progressPhase = SyncProgressPhase.IDLE,
                                activityHeadline = "",
                                activityDetail = "",
                                syncProgressPercent = null,
                                operationProgressPercent = null,
                                lastMessage = when {
                                    cancelled -> cancellationResultMessage()
                                    else -> {
                                        com.onegallery.sync.debug.DebugCrashLog.record("zerar índice", error)
                                        error.message ?: "Não foi possível zerar o índice."
                                    }
                                },
                            )
                        }
                    }
                }
            }
        } finally {
            foregroundGuard.leave()
            releaseForegroundIfIdle()
        }
    }

    /** Remove mensagens de erro gravadas por item (lista Atenção). Não apaga fotos nem fila de sync. */
    suspend fun clearStoredItemErrors(): Int {
        var cleared = 0
        syncMetadataDao.getAll().forEach { row ->
            if (!shouldShowInAttentionList(row)) return@forEach
            syncMetadataDao.upsert(
                row.copy(
                    cloudState = restoredCloudState(row),
                    lastError = null,
                ),
            )
            cleared++
        }
        _state.value = _state.value.copy(
            lastMessage = if (cleared > 0) {
                "Avisos limpos em $cleared item(ns). Sincronize de novo se ainda faltar envio."
            } else {
                "Nenhum aviso para limpar."
            },
        )
        return cleared
    }

    fun shouldShowAttentionItem(row: SyncMetadataEntity): Boolean = shouldShowInAttentionList(row)

    private fun shouldShowInAttentionList(row: SyncMetadataEntity): Boolean {
        return !row.lastError.isNullOrBlank() ||
            row.cloudState == CloudSyncState.ERROR ||
            row.cloudState == CloudSyncState.CONFLICT
    }

    private fun resetSyncCancel() {
        syncCancelRequested.set(false)
        syncCancelReason.set(SyncCancelReason.NONE)
        dropboxRepository.resumeCalls()
    }

    private fun propagateCancellation(error: Throwable): Nothing? {
        if (error is CancellationException) throw error
        var cause = error.cause
        while (cause != null) {
            if (cause is CancellationException) throw cause
            cause = cause.cause
        }
        return null
    }

    private fun ensureNotCancelled() {
        if (syncCancelRequested.get()) {
            throw CancellationException("Sincronismo cancelado.")
        }
    }

    /** Só interrompe transferências do job de sync longo — recall/visualização não é afetado. */
    private fun shouldCancelActiveSyncTransfer(job: Job?): Boolean {
        if (job == null || !syncCancelRequested.get()) return false
        return activeLongTaskJob.get() == job
    }

    /**
     * Antes do próximo arquivo de envio, download, nuvem, índice em massa, GPS
     * ou prefetch. O arquivo já em curso termina, sem publicar percentual.
     * **Sincronizar agora** também espera enquanto a galeria ou o álbum está em uso.
     * A tela do sincronismo não entra nessa espera.
     * A grade, a janela visível e as capas sob demanda não chamam isto.
     */
    internal suspend fun awaitGalleryUseBeforeNextSyncFile() {
        if (galleryUsePauseRestart.get()) throw GalleryUseSyncPause.Restart()
        if (!com.onegallery.sync.ui.gallery.GalleryGridScrollGate.galleryUseHoldsSync()) return
        if (automaticCloudPhase.get() && syncMetadataDao.countAll() > 0) {
            syncPreferences.resumeCloudAfterLocalPrep = true
        }
        val rowsAtPause = syncMetadataDao.countAll()
        val errorsAtPause = syncMetadataDao.getRowsWithLastError().size
        setGalleryUsePaused(true)
        try {
            var lastPoll = android.os.SystemClock.uptimeMillis()
            while (com.onegallery.sync.ui.gallery.GalleryGridScrollGate.galleryUseHoldsSync()) {
                ensureNotCancelled()
                kotlinx.coroutines.delay(48)
                val now = android.os.SystemClock.uptimeMillis()
                if (now - lastPoll < GalleryUseSyncPause.POLL_MS) continue
                lastPoll = now
                val rowDelta = kotlin.math.abs(syncMetadataDao.countAll() - rowsAtPause)
                val newErrors = syncMetadataDao.getRowsWithLastError().size - errorsAtPause
                if (GalleryUseSyncPause.shouldRestart(rowDelta, newErrors.coerceAtLeast(0))) {
                    galleryUsePauseRestart.set(true)
                    syncPreferences.resumeCloudAfterLocalPrep = false
                    throw GalleryUseSyncPause.Restart()
                }
            }
        } finally {
            setGalleryUsePaused(false)
        }
    }

    /** Só a tela. O passo e o percentual de antes da pausa ficam guardados. */
    private fun setGalleryUsePaused(paused: Boolean) {
        if (_state.value.galleryUsePaused == paused) return
        _state.update { it.copy(galleryUsePaused = paused) }
        noteSyncNotificationStatusChanged(force = true)
    }

    /** Galeria ou álbum em uso: o percentual não anda, mesmo no arquivo já aberto. */
    private fun galleryUseHoldFreezesProgress(): Boolean {
        if (!com.onegallery.sync.ui.gallery.GalleryGridScrollGate.galleryUseHoldsSync()) return false
        val state = _state.value
        return state.isRunning ||
            state.prefetchingThumbnails ||
            state.thumbnailWorkActive ||
            state.indexingCaptureDate ||
            state.syncStartPending
    }

    private fun refreshGalleryUsePausedFromHold() {
        setGalleryUsePaused(galleryUseHoldFreezesProgress())
    }

    private fun ensureSyncMayContinue() {
        ensureNotCancelled()
        if (wifiPausesAutomaticCloud()) {
            syncCancelReason.compareAndSet(SyncCancelReason.NONE, SyncCancelReason.WIFI_POLICY)
            syncCancelRequested.set(true)
            throw CancellationException(WIFI_POLICY_MESSAGE)
        }
        if (automaticCloudPhase.get() && batteryPausesAutomaticCloud()) {
            throw CancellationException(batteryPolicyMessage())
        }
    }

    private val uiBackgroundKeepAlive = AtomicBoolean(false)

    /** WorkManager já promoveu [androidx.work.CoroutineWorker.setForeground] — evita 2º serviço (falha em background). */
    fun setWorkerForegroundSession(active: Boolean) {
        workerForegroundSession.set(active)
        if (!active) {
            foregroundWorkerJob.set(null)
        }
    }

    fun setSyncWorkerSession(active: Boolean) {
        syncWorkerSession.set(active)
    }

    fun beginUiSyncHandoff() {
        uiSyncHandoff.begin()
    }

    fun endUiSyncHandoff() {
        uiSyncHandoff.end()
    }

    fun shouldWaitForUiSyncHandoff(): Boolean = uiSyncHandoff.shouldWaitOrSkipRestart()

    suspend fun awaitUiSyncHandoff() {
        uiSyncHandoff.awaitIdle()
    }

    fun isLongSyncActive(): Boolean =
        coreSyncHoldsProcess(
            isRunning = _state.value.isRunning,
            uiHandoffActive = uiSyncHandoff.isActive(),
            serviceRunActive = syncPreferences.syncServiceRunActive,
        )

    suspend fun awaitLongSyncIdle() {
        while (isLongSyncActive()) {
            kotlinx.coroutines.delay(300)
        }
    }

    fun syncInterruptedByUser(): Boolean =
        syncCancelReason.get() == SyncCancelReason.USER

    fun holdsForegroundNotification(): Boolean = foregroundGuard.holdsForeground()

    /** Status da notificação: o passo geral em curso e o percentual. Parado, não há texto. */
    fun syncNotificationStatusText(): String {
        val state = _state.value
        if (syncNotificationIdle(state)) return ""
        if (state.galleryUsePaused) return "Pausado"
        return syncProgressStatusText(state.currentSyncOperationName(), state.syncProgressPercent)
    }

    /** Sem sync, prefetch ou espera em curso a notificação de “pronto” não aparece. */
    fun syncNotificationIdleForDisplay(): Boolean = syncNotificationIdle(_state.value)

    /** Sem trabalho em curso a notificação não pode ficar com a barra girando. */
    fun syncNotificationIndeterminate(): Boolean {
        val state = _state.value
        if (state.galleryUsePaused) return false
        return com.onegallery.sync.sync.syncNotificationProgressIndeterminate(
            percent = state.syncProgressPercent,
            isRunning = state.isRunning,
            groupedSyncProcess = state.groupedSyncProcess,
            prefetchingThumbnails = state.prefetchingThumbnails,
            thumbnailWorkActive = state.thumbnailWorkActive,
            indexingCaptureDate = state.indexingCaptureDate,
            syncStartPending = state.syncStartPending,
            phaseIdle = state.progressPhase == SyncProgressPhase.IDLE,
        )
    }

    private fun syncNotificationIdle(state: SyncUiState): Boolean =
        !state.isRunning &&
            !state.groupedSyncProcess &&
            !state.prefetchingThumbnails &&
            !state.thumbnailWorkActive &&
            !state.indexingCaptureDate &&
            !state.syncStartPending &&
            state.progressPhase == SyncProgressPhase.IDLE

    fun noteWorkerForegroundJob(job: Job?) {
        foregroundWorkerJob.set(job)
    }

    fun syncWorkProtected(): Boolean =
        _state.value.isRunning ||
            workerForegroundSession.get() ||
            foregroundGuard.holdsForeground()

    /**
     * Segura o processo ao sair da tela ou quando o worker acorda em segundo plano.
     * Não usa o SystemForegroundService do WorkManager: ele adia startForeground e o
     * sistema fecha o app se a thread principal estiver ocupada.
     */
    fun holdForegroundIfBackgrounded(message: String? = null) {
        val ui = _state.value
        if (!shouldHoldSyncNotification(
                ui.isRunning,
                syncWorkerSession.get(),
                ui.prefetchingThumbnails,
                ui.indexingCaptureDate,
                ui.groupedSyncProcess || ui.thumbnailWorkActive,
            )
        ) {
            return
        }
        if (uiBackgroundKeepAlive.get()) {
            if (!appForegroundState.isInForeground()) {
                SyncForegroundService.start(appContext, message ?: syncNotificationStatusText())
            }
            return
        }
        if (!shouldStartForegroundKeepAlive(
                appInForeground = appForegroundState.isInForeground(),
                alreadyTracked = false,
            )
        ) {
            return
        }
        if (!uiBackgroundKeepAlive.compareAndSet(false, true)) return
        foregroundGuard.enter(message ?: syncingMessage())
    }

    fun releaseForegroundIfIdle() {
        if (holdsLongOperationNotification()) return
        releaseUiBackgroundKeepAlive()
        dismissIdleSyncNotification()
    }

    /** Tira notificação que ficou de um processo anterior, se o sync já não está rodando. */
    fun dismissIdleSyncNotification() {
        if (holdsLongOperationNotification() || foregroundGuard.holdsForeground()) return
        SyncForegroundService.stop(appContext) {
            !holdsLongOperationNotification() && !foregroundGuard.holdsForeground()
        }
        SyncForegroundNotifications.cancel(appContext)
    }

    private fun holdsLongOperationNotification(): Boolean {
        val ui = _state.value
        return shouldHoldSyncNotification(
            ui.isRunning,
            syncWorkerSession.get(),
            ui.prefetchingThumbnails,
            ui.indexingCaptureDate,
            ui.groupedSyncProcess || ui.thumbnailWorkActive,
        )
    }

    private fun releaseUiBackgroundKeepAlive() {
        if (uiBackgroundKeepAlive.compareAndSet(true, false)) {
            foregroundGuard.leave()
        }
    }

    private suspend inline fun <T> withSyncForeground(crossinline block: suspend () -> T): T {
        foregroundGuard.enter(syncNotificationStatusText())
        return try {
            block()
        } finally {
            foregroundGuard.leave()
            if (!syncWorkerSession.get()) {
                releaseUiBackgroundKeepAlive()
            }
            dismissIdleSyncNotification()
        }
    }

    /**
     * Um único leitor do índice. Cada coletor da galeria recebia o fluxo frio e
     * relia a biblioteca inteira, e a abertura ficava na bolinha.
     */
    val galleryMetadata: Flow<List<SyncMetadataEntity>> = galleryMetadataFlow()
        .let { upstream ->
            val scope = backgroundScope
            if (scope != null) {
                upstream.shareIn(scope, SharingStarted.Eagerly, replay = 1)
            } else {
                upstream
            }
        }

    private fun galleryMetadataFlow(): Flow<List<SyncMetadataEntity>> = channelFlow {
        val rowCount = withContext(Dispatchers.IO) {
            runCatching { syncMetadataDao.countAll() }.getOrDefault(0)
        }
        val previewThreshold = com.onegallery.sync.ui.gallery.GalleryLargeLibrary.METADATA_PREVIEW_ROW_COUNT
        var lastGood = emptyList<SyncMetadataEntity>()
        if (rowCount <= 0) {
            send(emptyList())
        } else if (rowCount >= previewThreshold) {
            val preview = withContext(Dispatchers.IO) {
                runCatching {
                    syncMetadataDao.getGalleryPreviewRows(
                        com.onegallery.sync.ui.gallery.GalleryLargeLibrary.METADATA_PREVIEW_LIMIT,
                    )
                }.getOrDefault(emptyList())
            }
            if (preview.isNotEmpty()) {
                lastGood = preview
                send(preview)
            }
        }
        suspend fun emitFullIndex() {
            val full = withContext(Dispatchers.IO) {
                try {
                    syncMetadataDao.loadAllPaged()
                } catch (_: OutOfMemoryError) {
                    null
                }
            }
            if (full != null) {
                lastGood = full
                send(full)
            } else if (lastGood.isNotEmpty()) {
                send(lastGood)
            }
        }
        if (rowCount > 0) emitFullIndex()
        val emitLock = Mutex()
        launch {
            libraryChangeGalleryEpoch.drop(1).collect {
                emitLock.withLock { emitFullIndex() }
            }
        }
        syncMetadataDao.observeGalleryIndexSignature()
            .distinctUntilChanged()
            .debounce {
                when {
                    deviceLibraryPrepActive -> GALLERY_METADATA_DEBOUNCE_MS
                    _state.value.progressPhase == SyncProgressPhase.INDEXING_LOCAL ||
                        _state.value.progressPhase == SyncProgressPhase.REGISTERING_CLOUD_ONLY ->
                        GALLERY_METADATA_DEBOUNCE_MS
                    bulkThumbnailPrefetchDepth.get() > 0 -> GALLERY_METADATA_DEBOUNCE_DURING_PREFETCH_MS
                    _state.value.isRunning -> GALLERY_METADATA_DEBOUNCE_DURING_SYNC_MS
                    else -> GALLERY_METADATA_DEBOUNCE_MS
                }
            }
            .collect { emitLock.withLock { emitFullIndex() } }
    }.flowOn(Dispatchers.IO)
    private val indexStatsSqlQuery =
        androidx.sqlite.db.SimpleSQLiteQuery(GalleryMapper.buildSyncIndexStatsSql())
    private val _syncIndexStats = MutableStateFlow<SyncIndexStatsRow?>(
        syncPreferences.cachedIndexStats(),
    )
    val syncIndexStats: StateFlow<SyncIndexStatsRow?> = _syncIndexStats.asStateFlow()
    val syncAttentionItems: Flow<List<SyncMetadataEntity>> = syncMetadataDao.observeAttentionItems()
    val userAlbums: Flow<List<UserAlbumEntity>> = userAlbumDao.observeAll()

    private val _galleryDisplayRefreshEpoch = MutableStateFlow(0L)
    val galleryDisplayRefreshEpoch: StateFlow<Long> = _galleryDisplayRefreshEpoch.asStateFlow()

    /** Original baixado nesta sessão, antes do catálogo da grade reler o Room. */
    private val recalledOriginalByPath = ConcurrentHashMap<String, String>()
    private val _recalledOriginalsEpoch = MutableStateFlow(0L)
    val recalledOriginalsEpoch: StateFlow<Long> = _recalledOriginalsEpoch.asStateFlow()

    fun recalledOriginalFiles(): Map<String, String> = recalledOriginalByPath

    private fun rememberRecalledOriginal(canonicalPath: String, file: File) {
        if (!file.isFile || file.length() <= 0L) return
        val previous = recalledOriginalByPath.put(canonicalPath, file.absolutePath)
        if (previous == file.absolutePath) return
        _recalledOriginalsEpoch.value = System.nanoTime()
    }

    private val _albumCoverRevisions = MutableStateFlow<Map<String, Long>>(emptyMap())
    val albumCoverRevisions: StateFlow<Map<String, Long>> = _albumCoverRevisions.asStateFlow()

    @Volatile
    private var pendingGalleryDisplayRefresh: Boolean = false

    fun notifyGalleryDisplayRefresh() {
        if (com.onegallery.sync.ui.gallery.GalleryGridScrollGate.shouldDeferCatalogThumbnailRefresh()) {
            pendingGalleryDisplayRefresh = true
            return
        }
        pendingGalleryDisplayRefresh = false
        _galleryDisplayRefreshEpoch.value = System.nanoTime()
    }

    fun flushPendingGalleryDisplayRefreshIfAny() {
        if (!pendingGalleryDisplayRefresh) return
        val scope = backgroundScope ?: run {
            pendingGalleryDisplayRefresh = false
            _galleryDisplayRefreshEpoch.value = System.nanoTime()
            return
        }
        scope.launch {
            delay(GALLERY_DISPLAY_REFRESH_AFTER_SCROLL_MS)
            if (!pendingGalleryDisplayRefresh) return@launch
            pendingGalleryDisplayRefresh = false
            _galleryDisplayRefreshEpoch.value = System.nanoTime()
        }
    }

    /**
     * A tela ficou em "sem internet / leitura local" com a rede no ar.
     * Devolve true quando o sync automático deve ser pedido de novo.
     */
    fun onDefaultNetworkChanged(): Boolean {
        if (!networkMonitor.isOnline()) return false
        val state = _state.value
        val stuckOffline = state.isOffline ||
            state.lastMessage.startsWith("Sem conexão.")
        if (!stuckOffline) return false
        _state.value = state.copy(
            isOffline = false,
            lastMessage = if (state.isRunning) {
                state.lastMessage
            } else {
                "Conexão disponível. Retomando sincronismo…"
            },
        )
        return !state.isRunning
    }

    fun setSyncStatusScreenVisible(visible: Boolean) {
        if (visible) {
            syncStatusScreenVisibleCount.incrementAndGet()
            if (onDefaultNetworkChanged()) {
                BackgroundSyncScheduler.enqueueSyncSoon(
                    context = appContext,
                    prefs = syncPreferences,
                    delaySeconds = 2,
                )
            }
            kickThumbnailPrefetchIfIdle()
        } else {
            syncStatusScreenVisibleCount.updateAndGet { current ->
                (current - 1).coerceAtLeast(0)
            }
        }
    }

    /** Retoma miniaturas pendentes (ex.: ao abrir a tela Sync com milhares no índice). */
    fun kickThumbnailPrefetchIfIdle() {
        if (automaticSyncDeferredForGalleryStartup()) return
        if (com.onegallery.sync.ui.gallery.GalleryGridScrollGate.galleryUseHoldsSync()) return
        if (_state.value.isRunning || _state.value.syncStartPending) return
        if (backgroundThumbPrefetchJob?.isActive == true) return
        scheduleBackgroundThumbnailPrefetchIfNeeded()
    }

    private fun galleryPreferences(): GalleryPreferences = GalleryPreferences(appContext)

    /** Na galeria/álbuns, prefetch em massa usa levas menores e não compete com a grade. */
    private fun allowForegroundThumbnailPrefetch(): Boolean =
        !com.onegallery.sync.ui.gallery.GalleryGridScrollGate.galleryInUse

    /**
     * Prefetch pós-sync: com preparar miniaturas ligado, segue até a galeria ficar pronta.
     */
    fun onAppUiVisibilityChanged(inForeground: Boolean) {
        SyncProcessMarker.setForeground(appContext.filesDir, inForeground)
        if (inForeground) {
            dismissIdleSyncNotification()
            kickThumbnailPrefetchIfIdle()
        } else {
            if (_state.value.isRunning || foregroundGuard.holdsForeground() || uiSyncHandoff.isActive()) {
                BackgroundSyncScheduler.enqueueRunningSyncHandoff(appContext, syncPreferences)
            }
            resumeBackgroundThumbnailPrefetchIfNeeded()
            if (!_state.value.isRunning) {
                enqueueDurableThumbnailContinuation()
            }
        }
    }

    private fun resumeBackgroundThumbnailPrefetchIfNeeded() {
        if (appForegroundState.isInForeground() && !allowForegroundThumbnailPrefetch()) return
        if (_state.value.isRunning) return
        scheduleBackgroundThumbnailPrefetchIfNeeded()
    }

    /**
     * Preenche o Room a partir do MediaStore sem sync na nuvem — mesma base do início do sync,
     * para a galeria montar spill/sessão antes do usuário tocar em Sincronizar.
     */
    fun warmLocalIndexIfEmpty() {
        val scope = backgroundScope ?: return
        scope.launch(Dispatchers.IO) {
            if (!syncPreferences.hasCompletedSetup) return@launch
            if (_state.value.isRunning) return@launch
            if (syncMetadataDao.countAll() > 0) return@launch
            delay(com.onegallery.sync.ui.gallery.GalleryLargeLibrary.WARM_LOCAL_INDEX_DEFER_MS)
            if (syncMetadataDao.countAll() > 0) return@launch
            if (!longTaskMutex.tryLock()) return@launch
            try {
                indexLocalLibrary(manageRunningState = false, userInitiated = false)
            } finally {
                longTaskMutex.unlock()
            }
        }
    }

    /**
     * Foto nova no MediaStore entra no Room sem esperar o sync da nuvem.
     * A grade já pode pintar a miniatura do sistema.
     */
    fun refreshLocalIndexAfterLibraryChange() {
        val scope = backgroundScope ?: return
        libraryChangeIndexJob?.cancel()
        libraryChangeIndexJob = scope.launch(Dispatchers.IO) {
            delay(LIBRARY_CHANGE_INDEX_DEBOUNCE_MS)
            if (!syncPreferences.hasCompletedSetup) return@launch
            // Sync ou miniatura pode segurar o mutex. A foto nova entra mesmo assim.
            // A conferência do que sumiu espera o mutex e tenta de novo, sem desistir.
            while (isActive) {
                if (longTaskMutex.tryLock()) {
                    try {
                        localMediaRepository.invalidateLocalGallerySnapshot()
                        val items = localMediaRepository.loadLocalGallerySnapshot()
                        if (items.isNotEmpty()) {
                            val pass = applyLocalIndexPass(items, lightMetadataOnly = true)
                            reconcileMissingLocalItems(pass.seenPaths)
                        }
                        noteLibraryChangeForGallery()
                    } finally {
                        longTaskMutex.unlock()
                    }
                    return@launch
                }
                indexNewLocalMediaWithoutWaitingForSync()
                noteLibraryChangeForGallery()
                delay(LIBRARY_CHANGE_INDEX_RETRY_MS)
            }
        }
    }

    private fun noteLibraryChangeForGallery() {
        libraryChangeGalleryEpoch.value = System.nanoTime()
        notifyGalleryDisplayRefresh()
    }

    /**
     * Grava só arquivo do aparelho que ainda não está no índice.
     * Não apaga linha e não espera o sync da nuvem nem a leva de miniaturas.
     */
    private suspend fun indexNewLocalMediaWithoutWaitingForSync() {
        awaitGalleryUseBeforeNextSyncFile()
        localMediaRepository.invalidateLocalGallerySnapshot()
        val items = localMediaRepository.loadLocalGallerySnapshot()
        if (items.isEmpty()) return
        val existing = syncMetadataDao.getAll()
        val knownPaths = existing.mapTo(HashSet()) { it.canonicalPath }
        val knownIds = existing.mapNotNullTo(HashSet()) { it.localMediaId }
        val fresh = ArrayList<SyncMetadataEntity>()
        for (item in items) {
            val canonical = SyncPaths.canonicalFromLocal(item)
            if (!localMediaIsNewToIndex(canonical, item.id, knownPaths, knownIds, userDeletedPaths)) {
                continue
            }
            fresh.add(
                mergeLocalIntoEntity(
                    item = item,
                    canonical = canonical,
                    existing = null,
                    lightMetadataOnly = true,
                ),
            )
            knownPaths.add(canonical)
            knownIds.add(item.id)
        }
        if (fresh.isNotEmpty()) upsertMetadataRows(fresh)
    }

    /** Estilo galeria: só os álbuns afetados, após miniatura local gravada (lote curto). */
    private fun scheduleAlbumCoverRevisionForPath(canonicalPath: String) {
        pendingAlbumCoverPaths.add(canonicalPath)
        val scope = backgroundScope ?: return
        albumCoverRevisionJob?.cancel()
        albumCoverRevisionJob = scope.launch(Dispatchers.IO) {
            delay(ALBUM_COVER_REVISION_COALESCE_MS)
            val paths = pendingAlbumCoverPaths.toList()
            pendingAlbumCoverPaths.removeAll(paths.toSet())
            bumpAlbumCoverRevisionsForPaths(paths)
        }
    }

    /** Índice ganhou item novo ou ordem mudou — capas dos álbuns afetados. */
    fun bumpAlbumCoverRevisionsForBucketIds(bucketIds: Collection<String>) {
        if (bucketIds.isEmpty()) return
        val stamp = System.nanoTime()
        _albumCoverRevisions.update { current ->
            val next = current.toMutableMap()
            bucketIds.forEach { next[it] = stamp }
            next
        }
    }

    private suspend fun bumpAlbumCoverRevisionsForPaths(paths: List<String>) {
        if (paths.isEmpty()) return
        val keys = linkedSetOf<String>()
        paths.forEach { path ->
            val row = syncMetadataDao.getByCanonicalPath(path) ?: return@forEach
            keys.addAll(AlbumCoverBucketKeys.forEntity(row))
        }
        if (keys.isEmpty()) return
        val stamp = System.nanoTime()
        _albumCoverRevisions.update { current ->
            val next = current.toMutableMap()
            keys.forEach { next[it] = stamp }
            next
        }
    }

    private suspend fun flushPendingAlbumCoverRevisions() {
        albumCoverRevisionJob?.cancel()
        albumCoverRevisionJob = null
        val paths = pendingAlbumCoverPaths.toList()
        pendingAlbumCoverPaths.clear()
        bumpAlbumCoverRevisionsForPaths(paths)
    }
    val pendingDeleteItems: Flow<List<SyncMetadataEntity>> = syncMetadataDao.observePendingDeletes()
    val pendingOperationCount: Flow<Int> = syncMetadataDao.observePendingCount()
    val syncQueue: Flow<List<SyncMetadataEntity>> = syncMetadataDao.observePendingQueue()

    private val activeSyncItemsLock = Any()
    private val activeSyncItemsBacking = ArrayList<ActiveSyncItem>()
    private val publishActiveItemsRunnable = Runnable {
        val snapshot = synchronized(activeSyncItemsLock) {
            activeSyncItemsBacking.toList()
        }
        _state.update { it.copy(activeItems = snapshot) }
    }

    private fun scheduleActiveItemsPublish() {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            publishActiveItemsRunnable.run()
        } else {
            mainHandler.removeCallbacks(publishActiveItemsRunnable)
            mainHandler.post(publishActiveItemsRunnable)
        }
    }

    private fun upsertActiveSyncItem(item: ActiveSyncItem, force: Boolean = false) {
        synchronized(activeSyncItemsLock) {
            val index = activeSyncItemsBacking.indexOfFirst { it.canonicalPath == item.canonicalPath }
            if (index >= 0) {
                val current = activeSyncItemsBacking[index]
                val sameOnScreen = current.displayName == item.displayName &&
                    current.operationLabel == item.operationLabel &&
                    current.showTransferProgress == item.showTransferProgress &&
                    (
                        !item.showTransferProgress ||
                            (current.bytesCompleted == item.bytesCompleted && current.totalBytes == item.totalBytes)
                        )
                if (sameOnScreen) return
                if (!force && item.showTransferProgress && item.bytesCompleted > 0L) {
                    val now = System.currentTimeMillis()
                    val last = lastActiveItemProgressPostMs[item.canonicalPath] ?: 0L
                    if (now - last < ACTIVE_ITEM_PROGRESS_MIN_INTERVAL_MS) return
                    lastActiveItemProgressPostMs[item.canonicalPath] = now
                }
                activeSyncItemsBacking[index] = item
            } else {
                activeSyncItemsBacking.add(item)
            }
            scheduleActiveItemsPublish()
        }
        noteSyncNotificationStatusChanged()
    }

    private fun removeActiveSyncItem(canonicalPath: String) {
        lastActiveItemProgressPostMs.remove(canonicalPath)
        val removed = synchronized(activeSyncItemsLock) {
            val gone = activeSyncItemsBacking.removeAll { it.canonicalPath == canonicalPath }
            if (gone) {
                scheduleActiveItemsPublish()
            }
            gone
        }
        if (removed) noteSyncNotificationStatusChanged()
    }

    private fun clearActiveSyncItems() {
        val cleared = synchronized(activeSyncItemsLock) {
            if (activeSyncItemsBacking.isEmpty()) {
                false
            } else {
                activeSyncItemsBacking.clear()
                scheduleActiveItemsPublish()
                true
            }
        }
        if (cleared) noteSyncNotificationStatusChanged()
    }

    private fun shouldPublishSyncActivityUi(): Boolean =
        _state.value.isRunning ||
            _state.value.prefetchingThumbnails ||
            _state.value.thumbnailWorkActive ||
            _state.value.indexingCaptureDate ||
            _state.value.groupedSyncProcess

    private fun refreshThumbnailPrefetchUiFlag() {
        val active = bulkThumbnailPrefetchDepth.get() > 0
        val current = _state.value
        if (current.prefetchingThumbnails == active &&
            (!active || current.isRunning || current.progressPhase != SyncProgressPhase.IDLE ||
                current.activityHeadline.isNotBlank())
        ) {
            return
        }
        _state.update { state ->
            if (!active) {
                val keepBusy = state.isRunning || state.groupedSyncProcess || state.thumbnailWorkActive
                state.copy(
                    prefetchingThumbnails = false,
                    progressPhase = if (keepBusy) state.progressPhase else SyncProgressPhase.IDLE,
                    activityHeadline = if (keepBusy) state.activityHeadline else "",
                    activityDetail = if (keepBusy) state.activityDetail else "",
                )
            } else {
                state.copy(
                    prefetchingThumbnails = true,
                    progressPhase = if (state.isRunning) {
                        state.progressPhase
                    } else {
                        SyncProgressPhase.PREFETCH_THUMBNAILS
                    },
                    activityHeadline = state.activityHeadline.ifBlank {
                        if (state.isRunning) "" else "Completando miniaturas no cache…"
                    },
                )
            }
        }
    }

    private suspend inline fun <T> withThumbnailPrefetchUi(block: suspend () -> T): T {
        val outermost = bulkThumbnailPrefetchDepth.getAndIncrement() == 0
        refreshThumbnailPrefetchUiFlag()
        if (outermost) foregroundGuard.enter(syncNotificationStatusText())
        try {
            return block()
        } finally {
            bulkThumbnailPrefetchDepth.decrementAndGet()
            refreshThumbnailPrefetchUiFlag()
            if (outermost) {
                foregroundGuard.leave()
                releaseForegroundIfIdle()
            }
        }
    }

    private val queueUiGeneration = AtomicInteger(0)
    private val queueRemovals = java.util.concurrent.ConcurrentLinkedQueue<Pair<Int, String>>()
    private val queueRemovedInGeneration = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    /** Uma publicação já marcada. O próximo item concluído não reinicia a espera. */
    private val queueRemovalPublishPosted = AtomicBoolean(false)
    private val publishQueueRemovals = Runnable {
        queueRemovalPublishPosted.set(false)
        val generation = queueUiGeneration.get()
        val drop = HashSet<String>()
        while (true) {
            val item = queueRemovals.poll() ?: break
            if (item.first == generation) drop.add(item.second)
        }
        if (drop.isNotEmpty()) {
            _state.update { state ->
                if (queueUiGeneration.get() != generation) return@update state
                val next = state.runQueue.filter { it.canonicalPath !in drop }
                val global = state.runQueueGlobalPending?.let { pending ->
                    (pending - drop.size).coerceAtLeast(0)
                }
                if (next.size == state.runQueue.size && global == state.runQueueGlobalPending) {
                    state
                } else {
                    state.copy(runQueue = next, runQueueGlobalPending = global)
                }
            }
        }
        if (queueRemovals.isNotEmpty()) {
            scheduleQueueRemovalPublish()
        }
    }

    private fun scheduleQueueRemovalPublish() {
        if (queueRemovalPublishPosted.compareAndSet(false, true)) {
            mainHandler.postDelayed(publishQueueRemovals, RUN_QUEUE_UI_COALESCE_MS)
        }
    }

    /** Aplica na hora as saídas já pedidas, antes de reler a fila. */
    private suspend fun flushRunQueueRemovals() {
        withContext(Dispatchers.Main.immediate) {
            mainHandler.removeCallbacks(publishQueueRemovals)
            queueRemovalPublishPosted.set(false)
            publishQueueRemovals.run()
        }
    }

    private fun bumpRunQueueGeneration() {
        queueUiGeneration.incrementAndGet()
        queueRemovals.clear()
        queueRemovedInGeneration.clear()
        queueRemovalPublishPosted.set(false)
        mainHandler.removeCallbacks(publishQueueRemovals)
    }

    private fun visibleRunQueueRows(
        rows: List<SyncQueueDisplayRow>,
        generation: Int,
    ): List<SyncQueueDisplayRow> {
        if (queueUiGeneration.get() != generation) return rows
        if (queueRemovedInGeneration.isEmpty()) return rows
        return rows.filter { it.canonicalPath !in queueRemovedInGeneration }
    }

    private fun setRunQueueFromEntities(
        entities: List<SyncMetadataEntity>,
        thumbnailQueue: Boolean = false,
        gpsQueue: Boolean = false,
        runQueueGlobalPending: Int? = null,
    ) {
        if (!shouldPublishSyncActivityUi()) return
        bumpRunQueueGeneration()
        val generation = queueUiGeneration.get()
        val rows = entities.map { entity ->
            when {
                thumbnailQueue -> SyncQueueDisplayRow(
                    canonicalPath = entity.canonicalPath,
                    displayName = entity.displayName,
                    statusLabel = GalleryThumbnailLabels.operationLabel(entity, cloudServiceName()),
                )
                gpsQueue -> SyncQueueDisplayRow(
                    canonicalPath = entity.canonicalPath,
                    displayName = entity.displayName,
                    statusLabel = gpsQueueStatusLabel(entity),
                )
                else -> SyncQueueDisplayRow.fromEntity(entity)
            }
        }
        val apply = {
            if (queueUiGeneration.get() == generation) {
                _state.update { state ->
                    state.copy(
                        runQueue = visibleRunQueueRows(rows, generation),
                        runQueueGlobalPending = runQueueGlobalPending ?: state.runQueueGlobalPending,
                    )
                }
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) apply() else mainHandler.post(apply)
    }

    private fun removeFromRunQueue(canonicalPath: String) {
        val generation = queueUiGeneration.get()
        queueRemovedInGeneration.add(canonicalPath)
        queueRemovals.add(generation to canonicalPath)
        if (Looper.myLooper() == Looper.getMainLooper()) {
            mainHandler.removeCallbacks(publishQueueRemovals)
            queueRemovalPublishPosted.set(false)
            publishQueueRemovals.run()
        } else {
            scheduleQueueRemovalPublish()
        }
    }

    private fun setRunQueueDisplayRows(
        rows: List<SyncQueueDisplayRow>,
        runQueueGlobalPending: Int?,
    ) {
        if (!shouldPublishSyncActivityUi()) return
        bumpRunQueueGeneration()
        val generation = queueUiGeneration.get()
        _state.update { state ->
            state.copy(
                runQueue = visibleRunQueueRows(rows, generation),
                runQueueGlobalPending = runQueueGlobalPending ?: state.runQueueGlobalPending,
            )
        }
    }

    /** Acrescenta nomes sem zerar o contador. Itens já concluídos não voltam para a fila. */
    private fun appendRunQueueDisplayRows(
        rows: List<SyncQueueDisplayRow>,
        skipPaths: Set<String>,
    ) {
        if (rows.isEmpty() || !shouldPublishSyncActivityUi()) return
        _state.update { state ->
            val existing = state.runQueue.mapTo(HashSet(state.runQueue.size)) { it.canonicalPath }
            val extra = rows.filter { it.canonicalPath !in existing && it.canonicalPath !in skipPaths }
            if (extra.isEmpty()) state else state.copy(runQueue = state.runQueue + extra)
        }
    }

    private fun clearRunQueueOnly() {
        bumpRunQueueGeneration()
        val apply = {
            _state.update { it.copy(runQueue = emptyList(), runQueueGlobalPending = null) }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) apply() else mainHandler.post(apply)
    }

    /** Evita UI presa com 1–2 miniaturas após timeout ou ao seguir para GPS. */
    private fun clearRunQueueAndActiveTransfers() {
        clearActiveSyncItems()
        clearRunQueueOnly()
    }

    private fun markSyncProcessingItem(
        row: SyncMetadataEntity,
        operationLabel: String,
        showTransferProgress: Boolean = false,
    ) {
        markSyncProcessingPath(
            canonicalPath = row.canonicalPath,
            displayName = row.displayName,
            operationLabel = operationLabel,
            showTransferProgress = showTransferProgress,
        )
    }

    private fun markSyncProcessingPath(
        canonicalPath: String,
        displayName: String,
        operationLabel: String,
        showTransferProgress: Boolean = false,
    ) {
        if (!shouldPublishSyncActivityUi()) return
        upsertActiveSyncItem(
            ActiveSyncItem(
                canonicalPath = canonicalPath,
                displayName = displayName,
                operationLabel = operationLabel,
                showTransferProgress = showTransferProgress,
            ),
            force = true,
        )
    }

    private fun publishProcessingQueue(
        rows: List<SyncQueueDisplayRow>,
        total: Int,
    ) {
        setRunQueueDisplayRows(rows, total)
    }

    private suspend fun planUploadsForSync(
        localRows: List<SyncMetadataEntity>,
    ): List<SyncMetadataEntity> {
        val planned = mutableListOf<SyncMetadataEntity>()
        for (row in localRows) {
            if (row.pendingDeleteTarget != PendingDeleteTarget.NONE) continue
            val remote = indexedRemoteFile(row.canonicalPath)
            when {
                remote == null -> planned.add(row)
                else -> {
                    val merged = reconcileWithRemote(row, remote)
                    if (merged.cloudState == CloudSyncState.PENDING_UPLOAD) {
                        planned.add(merged)
                    }
                }
            }
        }
        return planned
    }

    private fun buildSyncRunQueueEntities(
        plannedUploads: List<SyncMetadataEntity>,
        allRows: List<SyncMetadataEntity>,
    ): List<SyncMetadataEntity> {
        val uploadPaths = plannedUploads.map { it.canonicalPath }.toSet()
        val rest = allRows.filter { row ->
            row.canonicalPath !in uploadPaths &&
                (
                    row.pendingDeleteTarget != PendingDeleteTarget.NONE ||
                        row.cloudState == CloudSyncState.PENDING_UPLOAD
                    )
        }
        return plannedUploads.sortedWith(syncQueueEntityComparator) +
            rest.sortedWith(syncQueueEntityComparator)
    }

    suspend fun getMetadata(canonicalPath: String): SyncMetadataEntity? {
        return syncMetadataDao.getByCanonicalPath(canonicalPath)
    }

    /** Remove linhas duplicadas no SQLite (mesmo id local, nuvem ou content URI). */
    suspend fun compactDuplicateIndexRows(): Int =
        removeDuplicateMetadataRows(syncMetadataDao, mediaCacheRepository)

    suspend fun indexLocalLibrary(
        manageRunningState: Boolean = true,
        userInitiated: Boolean = false,
    ): Result<Int> {
        if (manageRunningState) {
            ensureAutoSyncAllowed(userInitiated)?.let { return Result.failure(it.exceptionOrNull()!!) }
            return longTaskMutex.withLock {
                withSyncForeground {
                    try {
                        prepareSyncSession(userInitiated)
                    } catch (cancelled: CancellationException) {
                        return@withSyncForeground Result.failure(cancelled)
                    }
                    indexLocalLibraryBody(manageRunningState)
                }
            }
        }
        return indexLocalLibraryBody(manageRunningState)
    }

    private suspend fun indexLocalLibraryBody(manageRunningState: Boolean): Result<Int> {
        if (manageRunningState) {
            bindActiveLongTaskJob()
            _state.value = _state.value.copy(
                isRunning = true,
                progressPhase = SyncProgressPhase.INDEXING_LOCAL,
                activityHeadline = "Indexando arquivos do aparelho…",
                activityDetail = "Lendo fotos e vídeos do aparelho.",
                lastMessage = "Indexando arquivos do aparelho…",
                syncProgressPercent = 0,
                operationProgressPercent = 0,
            )
        }
        val previousGalleryPace = deviceLibraryPrepActive
        deviceLibraryPrepActive = true
        return withContext(Dispatchers.Default) {
            runCatching {
            ensureNotCancelled()
            coroutineContext.ensureActive()
            awaitGalleryUseBeforeNextSyncFile()
            val items = localMediaRepository.loadAllMedia()
            if (_state.value.isRunning) {
                setSyncProgress(
                    SyncProgressPhase.INDEXING_LOCAL,
                    "Indexando arquivos do aparelho…",
                    "0/${items.size} arquivos do aparelho.",
                    alsoUpdateLastMessage = false,
                    done = 0,
                    total = items.size.coerceAtLeast(1),
                )
            }
            indexPassLocalItemsById = items.associateBy { it.id }
            val seenLocalIds = items.map { it.id }.toSet()
            ensureNotCancelled()
            lastLocalLibraryMutated = true
            val indexPass = applyLocalIndexPass(items, lightMetadataOnly = false)
            val seenPaths = indexPass.seenPaths
            ensureNotCancelled()
            val removedLocal = reconcileMissingLocalItems(seenPaths)
            val healedLocal = healAllStaleLocalCopyMetadata()
            lastLocalLibraryMutated = indexPass.libraryMutated || removedLocal || healedLocal
            if (syncPreferences.syncMode == SyncMode.LOCAL_ONLY) {
                val sanitized = runIndexSanitizePass(
                    seenLocalCanonicalPaths = seenPaths,
                    seenLocalMediaIds = seenLocalIds,
                    remoteCanonicalPaths = emptySet(),
                    remoteListingAvailable = true,
                )
                if (sanitized.removedRows > 0 && manageRunningState) {
                    _state.value = _state.value.copy(
                        lastMessage = "Indexação local: ${items.size} itens. " +
                            "Manutenção: ${sanitized.removedRows} entrada(s) obsoleta(s) removida(s).",
                    )
                }
            }
            if (manageRunningState) {
                _state.value = _state.value.copy(
                    lastIndexedLocalCount = items.size,
                    isRunning = false,
                    activeItems = emptyList(),
                    runQueue = emptyList(),
                    progressPhase = SyncProgressPhase.IDLE,
                    activityHeadline = "",
                    activityDetail = "",
                    syncProgressPercent = null,
                    operationProgressPercent = null,
                    lastMessage = "Indexação local: ${items.size} itens. GPS/data extra no sync ou em Sync → indexar GPS.",
                )
            } else {
                _state.value = _state.value.copy(lastIndexedLocalCount = items.size)
            }
            items.size
        }.onFailure { error ->
            val cancelled = error is CancellationException
            val userCancelled = cancelled && syncCancelReason.get() == SyncCancelReason.USER
            if (manageRunningState) {
                _state.value = _state.value.copy(
                    isRunning = false,
                    activeItems = emptyList(),
                    runQueue = emptyList(),
                    progressPhase = SyncProgressPhase.IDLE,
                    activityHeadline = "",
                    activityDetail = "",
                    syncProgressPercent = null,
                    operationProgressPercent = null,
                    lastMessage = if (cancelled) {
                        autoSyncPausedMessage("Indexação cancelada.")
                    } else {
                        run {
                            com.onegallery.sync.debug.DebugCrashLog.record("indexação local", error)
                            error.message ?: "Falha ao indexar mídia local."
                        }
                    },
                )
                if (cancelled && !userCancelled) {
                    finishInterruptedSync(cancelled = true, userCancelled = false)
                }
            } else if (cancelled) {
                throw error
            }
        }.also {
            deviceLibraryPrepActive = previousGalleryPace
            if (manageRunningState) {
                indexPassLocalItemsById = emptyMap()
            }
            notifyGalleryDisplayRefresh()
        }
        }
    }

    /** Item já refletido no índice — evita upsert em todo sync quando nada mudou no aparelho. */
    private fun isLocalIndexRowUnchanged(
        existing: SyncMetadataEntity?,
        item: LocalMediaItem,
        canonical: String,
    ): Boolean {
        if (existing == null) return false
        if (existing.localMediaId != item.id) return false
        if (existing.canonicalPath != canonical) return false
        if (existing.localModifiedAt != item.dateModifiedSeconds) return false
        if (existing.localSizeBytes != item.sizeBytes) return false
        if (existing.localContentUri != item.uri.toString()) return false
        if (existing.displayName != item.displayName) return false
        if (existing.pendingDeleteTarget != PendingDeleteTarget.NONE) return false
        if (item.kind == com.onegallery.sync.data.local.MediaKind.VIDEO &&
            existing.videoDurationMs != item.durationMs
        ) {
            return false
        }
        return true
    }

    private data class LocalIndexPassResult(
        val seenPaths: Set<String>,
        val libraryMutated: Boolean,
    )

    /** Atualiza SQLite a partir do MediaStore; retorna caminhos canônicos vistos no aparelho. */
    private suspend fun applyLocalIndexPass(
        items: List<LocalMediaItem>,
        lightMetadataOnly: Boolean,
    ): LocalIndexPassResult {
        awaitGalleryUseBeforeNextSyncFile()
        val existingRows = syncMetadataDao.getAll()
        val existingByCanonical = existingRows.associateBy { it.canonicalPath }
        val existingByLocalId = existingRows.mapNotNull { row ->
            row.localMediaId?.let { id -> id to row }
        }.toMap()
        val seenPaths = ConcurrentHashMap.newKeySet<String>()
        val pathsToDelete = CopyOnWriteArrayList<String>()
        val mutated = AtomicBoolean(false)
        val publishQueue = shouldPublishSyncActivityUi() &&
            items.isNotEmpty() &&
            _state.value.progressPhase != SyncProgressPhase.PREFETCH_THUMBNAILS
        if (publishQueue && lightMetadataOnly) {
            publishProcessingQueue(
                items.map { item ->
                    SyncQueueDisplayRow(
                        canonicalPath = SyncPaths.canonicalFromLocal(item),
                        displayName = item.displayName,
                        statusLabel = "No aparelho…",
                    )
                },
                items.size,
            )
        }
        try {
            if (lightMetadataOnly) {
                val pendingUpserts = ArrayList<SyncMetadataEntity>(ROOM_UPSERT_CHUNK)
                suspend fun flushLightUpserts() {
                    if (pendingUpserts.isEmpty()) return
                    upsertMetadataRows(pendingUpserts.toList())
                    pendingUpserts.clear()
                    mutated.set(true)
                    scheduleGalleryDisplayRefreshCoalesced()
                }
                items.forEachIndexed { index, item ->
                    if (index % 64 == 0) {
                        ensureNotCancelled()
                        coroutineContext.ensureActive()
                        awaitGalleryUseBeforeNextSyncFile()
                        yield()
                    }
                    val canonical = SyncPaths.canonicalFromLocal(item)
                    try {
                        if (canonical in userDeletedPaths) {
                            seenPaths.add(canonical)
                            return@forEachIndexed
                        }
                        seenPaths.add(canonical)
                        val existing = existingByCanonical[canonical] ?: existingByLocalId[item.id]
                        val existingByLocal = existingByLocalId[item.id]
                        if (existingByLocal != null && existingByLocal.canonicalPath != canonical) {
                            seenPaths.add(existingByLocal.canonicalPath)
                            pathsToDelete.add(existingByLocal.canonicalPath)
                        } else if (!isLocalIndexRowUnchanged(existing, item, canonical)) {
                            pendingUpserts.add(
                                mergeLocalIntoEntity(
                                    item = item,
                                    canonical = canonical,
                                    existing = existing,
                                    lightMetadataOnly = true,
                                ),
                            )
                        }
                        if (pendingUpserts.size >= ROOM_UPSERT_CHUNK) flushLightUpserts()
                    } finally {
                        if (publishQueue) {
                            removeActiveSyncItem(canonical)
                            removeFromRunQueue(canonical)
                        }
                    }
                }
                flushLightUpserts()
            } else {
                val finished = AtomicInteger(0)
                if (publishQueue) {
                    val pendingWork = items.filter { item ->
                        localDeviceItemNeedsIndexWork(
                            item = item,
                            existingByCanonical = existingByCanonical,
                            existingByLocalId = existingByLocalId,
                        )
                    }
                    if (pendingWork.isNotEmpty()) {
                        publishProcessingQueue(
                            pendingWork.map { item ->
                                SyncQueueDisplayRow(
                                    canonicalPath = SyncPaths.canonicalFromLocal(item),
                                    displayName = item.displayName,
                                    statusLabel = "No aparelho…",
                                )
                            },
                            pendingWork.size,
                        )
                    }
                }
                withContext(Dispatchers.IO) {
                    supervisorScope {
                        items.map { item ->
                            async {
                                ThumbnailPace.withPermit {
                                    ensureNotCancelled()
                                    coroutineContext.ensureActive()
                                    awaitGalleryUseBeforeNextSyncFile()
                                    val canonical = SyncPaths.canonicalFromLocal(item)
                                    try {
                                        if (canonical in userDeletedPaths) {
                                            seenPaths.add(canonical)
                                            return@withPermit
                                        }
                                        seenPaths.add(canonical)
                                        val existingByLocal = existingByLocalId[item.id]
                                        val existing = existingByCanonical[canonical] ?: existingByLocal
                                        if (existingByLocal != null &&
                                            existingByLocal.canonicalPath != canonical
                                        ) {
                                            seenPaths.add(existingByLocal.canonicalPath)
                                            pathsToDelete.add(existingByLocal.canonicalPath)
                                        }
                                        val unchanged = isLocalIndexRowUnchanged(existing, item, canonical)
                                        val metadataPrepared = existing != null && localMetadataAlreadyPrepared(
                                            capturedAtSeconds = existing.capturedAtSeconds,
                                            localCaptureTimeProbed = existing.localCaptureTimeProbed,
                                        )
                                        val needsThumbnail = existing != null &&
                                            rowNeedsThumbnailPrefetch(existing) &&
                                            rowCanBuildThumbnail(existing) &&
                                            hasLocalThumbnailSource(existing)
                                        if (canSkipPreparedLocalDeviceItem(
                                                unchanged = unchanged,
                                                metadataPrepared = metadataPrepared,
                                                needsThumbnail = needsThumbnail,
                                            )
                                        ) {
                                            return@withPermit
                                        }
                                        if (publishQueue) {
                                            markSyncProcessingPath(
                                                canonical,
                                                item.displayName,
                                                "No aparelho…",
                                            )
                                        }
                                        if (unchanged && metadataPrepared && existing != null) {
                                            generateLocalThumbnailForItem(canonical)
                                            scheduleGalleryDisplayRefreshCoalesced()
                                            return@withPermit
                                        }
                                        val base = if (unchanged) {
                                            existing!!
                                        } else {
                                            mergeLocalIntoEntity(
                                                item = item,
                                                canonical = canonical,
                                                existing = existing,
                                                lightMetadataOnly = false,
                                            )
                                        }
                                        val indexed = completeLocalItemMetadata(base, item)
                                        if (indexed != existing ||
                                            syncMetadataDao.getByCanonicalPath(canonical) == null
                                        ) {
                                            upsertMetadataRows(listOf(indexed))
                                            mutated.set(true)
                                        }
                                        generateLocalThumbnailForItem(canonical)
                                        scheduleGalleryDisplayRefreshCoalesced()
                                    } finally {
                                        val done = finished.incrementAndGet()
                                        if (_state.value.isRunning &&
                                            (done == 1 || done % 8 == 0 || done == items.size)
                                        ) {
                                            setSyncProgress(
                                                SyncProgressPhase.INDEXING_LOCAL,
                                                "Indexando arquivos do aparelho…",
                                                "$done/${items.size} arquivos do aparelho.",
                                                alsoUpdateLastMessage = false,
                                                done = done,
                                                total = items.size,
                                            )
                                        }
                                        if (publishQueue) {
                                            removeActiveSyncItem(canonical)
                                            removeFromRunQueue(canonical)
                                        }
                                    }
                                }
                            }
                        }.awaitAll()
                    }
                }
            }
            pathsToDelete.forEach { syncMetadataDao.deleteByCanonicalPath(it) }
            if (pathsToDelete.isNotEmpty()) {
                mutated.set(true)
                scheduleGalleryDisplayRefreshCoalesced()
            }
        } finally {
            if (publishQueue) clearRunQueueAndActiveTransfers()
        }
        return LocalIndexPassResult(
            seenPaths = seenPaths,
            libraryMutated = mutated.get() || pathsToDelete.isNotEmpty(),
        )
    }

    /** O toque em Sincronizar agora aparece na hora e as miniaturas soltam o mutex. */
    fun noteUserBidirectionalSyncRequested() {
        if (_state.value.isRunning) return
        if (longTaskMutex.isLocked) {
            groupedSyncProcess = true
            _state.update {
                it.copy(
                    syncStartPending = true,
                    groupedSyncProcess = true,
                )
            }
            refreshSyncNotification()
        } else {
            publishSyncStartingStatus(
                headline = "Iniciando sincronismo…",
                detail = "O sincronismo começa assim que a etapa atual soltar.",
            )
        }
        backgroundThumbPrefetchJob?.cancel()
    }

    private fun clearSyncStartPending() {
        if (!_state.value.syncStartPending) return
        _state.update { state ->
            if (!state.syncStartPending) state
            else state.copy(syncStartPending = false)
        }
    }

    /** Serviço terminou sem o sync entrar em rodando: solta o botão. */
    fun clearAbandonedSyncStart() {
        if (_state.value.isRunning || !_state.value.syncStartPending) return
        clearSyncStartPending()
        val message = _state.value.lastMessage
        val idle = message.startsWith("Iniciando sincronismo") ||
            message.startsWith("Aguardando as miniaturas")
        clearSyncStartingStatus(
            if (idle || message.isBlank()) "Pronto para sincronizar." else message,
        )
    }

    private fun publishSyncStartingStatus(headline: String, detail: String) {
        if (_state.value.isRunning || syncCancelRequested.get()) return
        _state.update {
            it.copy(
                syncStartPending = true,
                progressPhase = SyncProgressPhase.PREPARING,
                activityHeadline = headline,
                activityDetail = detail,
                lastMessage = headline,
                syncProgressPercent = null,
                operationProgressPercent = null,
            )
        }
        refreshSyncNotification()
    }

    private fun refreshSyncNotification() {
        if (!foregroundGuard.holdsForeground()) return
        lastNotificationRefreshMs = System.currentTimeMillis()
        lastNotificationStatusKey = syncNotificationStatusText()
        SyncForegroundService.start(appContext, syncingMessage())
    }

    private val notificationStatusRunnable = Runnable {
        refreshSyncNotification()
    }

    /**
     * A notificação acompanha a operação genérica em curso.
     * O intervalo evita reiniciar o serviço a cada byte.
     */
    private fun noteSyncNotificationStatusChanged(force: Boolean = false) {
        if (!foregroundGuard.holdsForeground()) return
        val key = syncNotificationStatusText()
        if (!force && key == lastNotificationStatusKey) return
        lastNotificationStatusKey = key
        val now = System.currentTimeMillis()
        val wait = NOTIFICATION_STATUS_MIN_INTERVAL_MS - (now - lastNotificationRefreshMs)
        mainHandler.removeCallbacks(notificationStatusRunnable)
        if (force || wait <= 0L) {
            refreshSyncNotification()
        } else {
            mainHandler.postDelayed(notificationStatusRunnable, wait)
        }
    }

    private fun clearSyncStartingStatus(message: String) {
        val waitOnly = _state.value.syncStartPending && !_state.value.isRunning
        if (!waitOnly &&
            (
                _state.value.isRunning ||
                    _state.value.prefetchingThumbnails ||
                    _state.value.thumbnailWorkActive ||
                    _state.value.indexingCaptureDate
                )
        ) {
            return
        }
        groupedSyncProcess = false
        _state.update {
            it.copy(
                syncStartPending = false,
                groupedSyncProcess = false,
                prefetchingThumbnails = false,
                progressPhase = SyncProgressPhase.IDLE,
                activityHeadline = "",
                activityDetail = "",
                syncProgressPercent = null,
                operationProgressPercent = null,
                lastMessage = message,
            )
        }
    }

    /** Enquanto o sync espera a vez, a tela fica no passo e no progresso do trabalho atual. */
    private fun longTaskWaitPublishesUi(): Boolean =
        groupedSyncProcess && _state.value.syncStartPending && !_state.value.isRunning

    private suspend fun publishCurrentLongTaskStatusForSyncWait() {
        if (_state.value.isRunning || syncCancelRequested.get()) return
        val indexedCount = syncMetadataDao.countAll()
        val missingThumbnails = countIndexedMissingThumbnails()
        if (missingThumbnails > 0 && !deviceLibraryPrepActive && indexedCount > 0) {
            ensureThumbnailOverallProgress()
        }
        val state = _state.value
        val status = syncLongTaskWaitStatus(
            localIndexRunning = deviceLibraryPrepActive || indexedCount == 0,
            indexedCount = indexedCount,
            thumbnailWork = state.prefetchingThumbnails ||
                state.thumbnailWorkActive ||
                backgroundThumbPrefetchJob?.isActive == true ||
                state.progressPhase == SyncProgressPhase.PREFETCH_THUMBNAILS,
            missingThumbnails = missingThumbnails,
            thumbnailDone = thumbnailOverallDone.get(),
            thumbnailTotal = thumbnailOverallTotal,
            indexingCaptureDate = state.indexingCaptureDate,
            currentHeadline = state.activityHeadline,
            currentDetail = state.activityDetail,
            currentPhase = state.progressPhase,
        )
        groupedSyncProcess = true
        _state.update {
            it.copy(
                syncStartPending = true,
                groupedSyncProcess = true,
                prefetchingThumbnails = status.phase == SyncProgressPhase.PREFETCH_THUMBNAILS ||
                    it.prefetchingThumbnails,
            )
        }
        if (status.phase == SyncProgressPhase.PREFETCH_THUMBNAILS) {
            publishFullPendingThumbnailQueueToUi()
        }
        setSyncProgress(
            phase = status.phase,
            headline = status.headline,
            detail = status.detail,
            alsoUpdateLastMessage = true,
            done = status.done,
            total = status.total,
        )
        refreshSyncNotification()
    }

    /** Conta, pasta, rede, Wi‑Fi e bateria. Sem percentual: a tela só gira a barra. */
    private suspend fun validateCloudSyncReady(): Result<Unit> {
        when (syncPreferences.syncMode) {
            SyncMode.LOCAL_ONLY -> {
                return Result.failure(IllegalStateException("Modo só galeria local. Conecte uma nuvem em Ajustes."))
            }
            SyncMode.ONEDRIVE_FOLDER -> if (!saOneDriveRepository.isConnected()) {
                return Result.failure(IllegalStateException("Escolha a pasta local que o OneDrive sincroniza (Ajustes)."))
            }
            SyncMode.ONEDRIVE_LOCAL_MIRROR -> {
                localMirrorRepository.ensureMirrorRootReady().getOrElse {
                    return Result.failure(IllegalStateException(it.message ?: "Não foi possível criar Pictures/OneGallerySync."))
                }
            }
            SyncMode.ONEDRIVE_GRAPH -> {
                if (!oneDriveRepository.isSyncRootConfigured()) {
                    return Result.failure(IllegalStateException("Escolha uma pasta no OneDrive (explorador na nuvem) em Ajustes."))
                }
                ensureCloudSession().getOrElse {
                    val message = if (com.onegallery.sync.auth.MsalAuthInteraction.needsInteractiveSignIn(it)) {
                        "Login Microsoft necessário — abrindo tela de entrada… " +
                            "Se não abrir, use Ajustes → Entrar com Microsoft."
                    } else {
                        it.message ?: "Não foi possível renovar a sessão Microsoft."
                    }
                    return Result.failure(IllegalStateException(message))
                }
            }
            SyncMode.DROPBOX -> {
                if (!dropboxRepository.isSyncRootConfigured()) {
                    return Result.failure(IllegalStateException("Escolha uma pasta no Dropbox em Ajustes."))
                }
                dropboxRepository.ensureSession().getOrElse {
                    return Result.failure(IllegalStateException(it.message ?: "Entre no Dropbox para sincronizar."))
                }
            }
        }
        if (!networkMonitor.isOnline()) {
            _state.value = _state.value.copy(isOffline = true)
            return Result.failure(IllegalStateException("Sem conexão. Miniaturas locais e cache offline continuam visíveis."))
        }
        if (_state.value.isOffline) {
            _state.value = _state.value.copy(isOffline = false)
        }
        if (wifiPausesAutomaticCloud()) {
            return Result.failure(IllegalStateException(WIFI_POLICY_MESSAGE))
        }
        if (batteryPausesAutomaticCloud()) {
            return Result.failure(IllegalStateException(batteryPolicyMessage()))
        }
        return Result.success(Unit)
    }

    suspend fun runBidirectionalSync(
        userInitiated: Boolean = false,
        restartAfterStop: Boolean = userInitiated,
    ): Result<SyncSummary> {
        if (restartAfterStop && userInitiated) {
            resetSyncCancel()
        } else if (syncCancelReason.get() == SyncCancelReason.BATTERY_POLICY && !violatesBatteryPolicy()) {
            resetSyncCancel()
        } else if (syncCancelRequested.get()) {
            clearAbandonedSyncStart()
            return Result.failure(CancellationException("Sincronismo cancelado."))
        }
        val epoch = syncEpoch.get()
        uiEpoch.set(epoch)
        ensureAutoSyncAllowed(userInitiated)?.let {
            clearAbandonedSyncStart()
            return Result.failure(it.exceptionOrNull()!!)
        }
        if (!userInitiated && shouldDeferAutomaticBidirectionalSync()) {
            BackgroundSyncScheduler.enqueueDeferredAutoSync(appContext, syncPreferences)
            return Result.success(SyncSummary(0, 0, 0))
        }
        if (!SyncCapability.bidirectionalSyncEnabled) {
            clearAbandonedSyncStart()
            return Result.failure(UnsupportedOperationException(SyncCapability.NOT_ENABLED_MESSAGE))
        }
        if (syncPreferences.syncMode == SyncMode.LOCAL_ONLY) {
            // Sem nuvem: não entra no sync que falha e relança. O índice do aparelho
            // segue pelo observador da galeria, ou por um pedido explícito.
            syncPreferences.resumeCloudAfterLocalPrep = false
            if (userInitiated) {
                indexLocalLibrary(userInitiated = true)
            }
            markBidirectionalSyncCompleted()
            clearAbandonedSyncStart()
            return Result.success(SyncSummary(0, 0, 0))
        }

        if (!longTaskMutex.tryLock()) {
            if (syncEpoch.get() != epoch || syncCancelRequested.get() || _state.value.isRunning) {
                // Outro sync, ou um Parar, ainda segura o mutex. Esperar sem recomeçar.
                longTaskMutex.withLock { }
                clearAbandonedSyncStart()
                return Result.success(SyncSummary(0, 0, 0))
            }
            // Outro trabalho longo ainda segura o mutex. O status mostra esse passo até soltar.
            coroutineScope {
                val statusJob = launch {
                    while (isActive) {
                        publishCurrentLongTaskStatusForSyncWait()
                        delay(SYNC_WAIT_STATUS_REFRESH_MS)
                    }
                }
                try {
                    longTaskMutex.lock()
                } finally {
                    statusJob.cancel()
                }
            }
            if (syncEpoch.get() != epoch || syncCancelRequested.get()) {
                longTaskMutex.unlock()
                clearAbandonedSyncStart()
                return Result.failure(CancellationException("Sincronismo cancelado."))
            }
            if (!userInitiated && shouldDeferAutomaticBidirectionalSync()) {
                longTaskMutex.unlock()
                clearSyncStartingStatus(_state.value.lastMessage)
                BackgroundSyncScheduler.enqueueDeferredAutoSync(appContext, syncPreferences)
                return Result.success(SyncSummary(0, 0, 0))
            }
        }
        try {
            if (syncEpoch.get() != epoch || syncCancelRequested.get()) {
                clearSyncStartPending()
                return Result.failure(CancellationException("Sincronismo cancelado."))
            }
            return withSyncForeground {
                try {
                    prepareSyncSession(userInitiated)
                } catch (cancelled: CancellationException) {
                    return@withSyncForeground Result.failure(cancelled)
                }
                bindActiveLongTaskJob()
                refreshFirstSyncPending()
                userInitiatedSyncActive.set(userInitiated)
                automaticCloudPhase.set(false)
                if (!userInitiated) {
                    retryParkedVideoThumbnailsOnScheduledSync()
                }
                clearThumbnailOverallProgress()
                groupedSyncProcess = true
                val resumeCloudAtStart = syncPreferences.resumeCloudAfterLocalPrep &&
                    syncMetadataDao.countAll() > 0
                _state.value = _state.value.copy(
                    isRunning = true,
                    syncStartPending = false,
                    groupedSyncProcess = true,
                    prefetchingThumbnails = false,
                    runQueue = emptyList(),
                    activeItems = emptyList(),
                    lastMessage = syncingMessage(),
                    progressPhase = if (resumeCloudAtStart) {
                        SyncProgressPhase.LISTING_REMOTE
                    } else {
                        SyncProgressPhase.INDEXING_LOCAL
                    },
                    activityHeadline = if (resumeCloudAtStart) {
                        "Continuando a etapa da nuvem…"
                    } else {
                        "Indexando arquivos do aparelho…"
                    },
                    activityDetail = if (resumeCloudAtStart) {
                        "O serviço segue a nuvem de onde parou."
                    } else {
                        "Lendo MediaStore (fotos, vídeos, pastas)."
                    },
                    syncProgressPercent = if (resumeCloudAtStart) 14 else 0,
                    operationProgressPercent = null,
                )
                refreshSyncNotification()
                runCatching {
                    var resumeCloud = syncPreferences.resumeCloudAfterLocalPrep &&
                        syncMetadataDao.countAll() > 0
                    if (!resumeCloud) {
                        syncPreferences.resumeCloudAfterLocalPrep = false
                    }
                    var summary: SyncSummary? = null
                    galleryUsePauseRestart.set(false)
                    while (summary == null) {
                    try {
                    ensureNotCancelled()
                    val localLibraryMutated = if (resumeCloud) {
                        setSyncProgress(
                            SyncProgressPhase.LISTING_REMOTE,
                            "Continuando a etapa da nuvem…",
                            "O aparelho já foi conferido. A nuvem segue de onde parou.",
                            percentOverride = 14,
                        )
                        warmLocalItemsForThumbnailPass()
                        syncPreferences.resumeLocalLibraryMutated
                    } else {
                        syncPreferences.resumeCloudAfterLocalPrep = false
                        val mutated = prepareDeviceLibraryBeforeCloudValidation()
                        syncPreferences.resumeCloudAfterLocalPrep = true
                        syncPreferences.resumeLocalLibraryMutated = mutated
                        mutated
                    }
                    clearRunQueueAndActiveTransfers()
                    setSyncProgress(
                        SyncProgressPhase.PREPARING,
                        "Preparando sincronismo…",
                        preparingAccountDetail(),
                        indeterminate = true,
                    )
                    if (!userInitiated && violatesBatteryPolicy()) {
                        syncPreferences.resumeCloudAfterLocalPrep = false
                        finishBidirectionalSyncAndRelease(batteryPolicyMessage())
                        summary = SyncSummary(0, 0, 0)
                        continue
                    }
                    automaticCloudPhase.set(true)
                    validateCloudSyncReady().getOrThrow()
                    setSyncProgress(
                        SyncProgressPhase.PREPARING,
                        "Verificando pendências antigas…",
                        "Exclusões legadas, se necessário.",
                        percentOverride = syncOverallPercent(
                            SyncProgressPhase.INDEXING_LOCAL,
                            done = 1,
                            total = 1,
                        ) ?: 14,
                    )
                    flushLegacyPendingDeletes()
                    awaitGalleryUseBeforeNextSyncFile()
                    ensureSyncMayContinue()
                    val indexBeforeRemote = syncMetadataDao.countAll()
                    clearRunQueueAndActiveTransfers()
                    setSyncProgress(
                        SyncProgressPhase.LISTING_REMOTE,
                        "Listando pasta no ${cloudServiceName()}…",
                        (if (usesDropbox()) dropboxRepository.syncRootLabel() else oneDriveRepository.syncRootLabel())
                            ?.let { "Pasta: $it" }
                            ?: "Aguarde — pode demorar com bibliotecas grandes.",
                        done = 0,
                        total = indexBeforeRemote.coerceAtLeast(1),
                    )
                    awaitGalleryUseBeforeNextSyncFile()
                    ensureSyncMayContinue()
                    val remoteListing = listRemoteFiles(
                        userInitiated = userInitiated,
                        estimatedTotal = indexBeforeRemote,
                        publishListingProgress = true,
                    ).getOrThrow()
                    ensureNotCancelled()
                    val remoteFileCount = remoteListing.fileCount
                    if (syncPreferences.forceRemoteFullListingOnce &&
                        (
                            remoteFileCount > indexBeforeRemote + 32 ||
                                remoteListing.supplementalFromRecursive > 0
                            )
                    ) {
                        syncPreferences.forceRemoteFullListingOnce = false
                    }
                    fullListingSeen = !remoteListing.incremental
                    applyCloudDeletionsToDevice(remoteListing.unresolvedDeltaSkips)
                    setSyncProgress(
                        SyncProgressPhase.LISTING_REMOTE,
                        if (remoteListing.incremental) "Nuvem atualizada (delta)" else "Listagem na nuvem concluída",
                        buildString {
                            if (usesDropbox() && !remoteListing.incremental) {
                                syncPreferences.forceRemoteFullListingOnce = false
                            }
                            if (remoteListing.incremental) {
                                append("${remoteListing.changedCount} alteração(ões) · ")
                            }
                            append("$remoteFileCount arquivo(s) na pasta de sync.")
                            if (remoteListing.supplementalFromRecursive > 0) {
                                append(
                                    " (+${remoteListing.supplementalFromRecursive} via varredura completa " +
                                        "que o delta não listou)",
                                )
                            }
                            if (remoteListing.unresolvedDeltaSkips > 0) {
                                append(" · ${remoteListing.unresolvedDeltaSkips} ignorado(s) no delta (sem caminho)")
                            }
                        },
                        done = remoteFileCount.coerceAtLeast(1),
                        total = remoteFileCount.coerceAtLeast(1),
                    )

                    var uploaded = 0
                    var pendingDownloadPlaceholders = 0
                    var cloudOnly = 0
                    val skipUnchangedReconcile = shouldSkipUnchangedLibraryReconcile(
                        IdleReconcileSignals(
                            localLibraryMutated = localLibraryMutated,
                            incrementalRemote = remoteListing.incremental,
                            remoteChangedCount = remoteListing.changedCount,
                            supplementalFromRecursive = remoteListing.supplementalFromRecursive,
                            unresolvedDeltaSkips = remoteListing.unresolvedDeltaSkips,
                            pendingUploads = syncMetadataDao.countPendingUploadOperations() +
                                syncMetadataDao.countLocalRowsAwaitingCloud(),
                            pendingDeletes = syncMetadataDao.countPendingDeleteOperations(),
                        ),
                    )
                    if (skipUnchangedReconcile) {
                        setSyncProgress(
                            SyncProgressPhase.RECONCILING_LOCAL,
                            "Biblioteca e nuvem sem alterações",
                            "Nada novo no aparelho nem no delta. A comparação item a item foi pulada.",
                        )
                        healStalePendingDownloads()
                        pendingDownloadPlaceholders = syncMetadataDao.countPendingDownloadStates()
                    } else {
                    val allRows = syncMetadataDao.getAll()
                    val rows = syncMetadataDao.getRowsWithLocalCopy()
                    setSyncProgress(
                        SyncProgressPhase.RECONCILING_LOCAL,
                        "Montando fila de sincronismo…",
                            "${allRows.size} no índice · ${rows.size} com cópia local · " +
                            "${remoteFileCount} na nuvem.",
                    )
                    val plannedUploads = planUploadsForSync(rows)
                    val priorityRows = buildSyncRunQueueEntities(plannedUploads, allRows)
                    val queuePathOrder = priorityRows.mapIndexed { index, entity ->
                        entity.canonicalPath to index
                    }.toMap()
                    val rowsProcessingOrder = rows.sortedWith(
                        compareBy(
                            { queuePathOrder[it.canonicalPath] ?: Int.MAX_VALUE },
                            { it.canonicalPath },
                        ),
                    )
                    // A fila da comparação é cada cópia local ainda por comparar.
                    // Envio e exclusão pendente entram primeiro; o restante sobe conforme cada item termina.
                    setRunQueueDisplayRows(
                        rowsProcessingOrder.map { entity ->
                            SyncQueueDisplayRow(
                                canonicalPath = entity.canonicalPath,
                                displayName = entity.displayName,
                                statusLabel = "Aguardando comparação",
                            )
                        },
                        rowsProcessingOrder.size,
                    )
                    setSyncProgress(
                        SyncProgressPhase.RECONCILING_LOCAL,
                        "Fila pronta",
                        "${rowsProcessingOrder.size} item(ns) para comparar · " +
                            "${plannedUploads.size} envio(s) planejado(s).",
                    )

                    val knownPaths = mutableSetOf<String>()
                    var localPassIndex = 0
                    val localPassTotal = rows.size
                    val uploadQueue = mutableListOf<SyncMetadataEntity>()
                    val upsertBatch = mutableListOf<SyncMetadataEntity>()
                    suspend fun flushReconcileUpserts() {
                        if (upsertBatch.isEmpty()) return
                        upsertBatch.chunked(ROOM_UPSERT_CHUNK).forEach { chunk ->
                            upsertMetadataRows(chunk)
                        }
                        upsertBatch.clear()
                    }

                    for (incoming in rowsProcessingOrder) {
                        awaitGalleryUseBeforeNextSyncFile()
                        ensureSyncMayContinue()
                        if (incoming.canonicalPath in userDeletedPaths) {
                            removeFromRunQueue(incoming.canonicalPath)
                            continue
                        }
                        // A comparação não lê GPS. Isso fica na ação de indexar GPS.
                        val row = incoming
                        localPassIndex++
                        markSyncProcessingItem(row, "Comparando com a nuvem…")
                        try {
                        if (localPassIndex == 1 || localPassIndex % 96 == 0 || localPassIndex == localPassTotal) {
                            setSyncProgress(
                                SyncProgressPhase.RECONCILING_LOCAL,
                                "Comparando itens locais com a nuvem…",
                                "Progresso $localPassIndex/$localPassTotal · " +
                                    "fila de envio ${uploadQueue.size} · " +
                                    "$pendingDownloadPlaceholders download(s) de miniatura.",
                                alsoUpdateLastMessage = false,
                                percentOverride = reconcileComparePercent(localPassIndex, localPassTotal),
                                done = localPassIndex,
                                total = localPassTotal,
                            )
                        }
                        knownPaths.add(row.canonicalPath)
                        if (row.pendingDeleteTarget != PendingDeleteTarget.NONE) continue
                        var remote = indexedRemoteFile(row.canonicalPath)
                            ?: resolveRemoteForUploadCandidate(row)
                        when {
                            remote == null -> {
                                var workRow = ensureLocalContentFingerprint(row)
                                val contentKey = workRow.localQuickXorHash?.let { hash ->
                                    workRow.localSizeBytes?.let { size ->
                                        ContentFingerprint.key(hash, size)
                                    }
                                }
                                val contentRemote = contentKey?.let { key ->
                                    val hash = workRow.localQuickXorHash
                                    val size = workRow.localSizeBytes
                                    if (hash == null || size == null) null
                                    else syncMetadataDao.getByRemoteContent(hash, size)
                                        ?.let { indexedRemoteFile(it.canonicalPath) }
                                }?.takeIf { it.canonicalPath == row.canonicalPath }
                                val syncedByHash = contentRemote?.let {
                                    markSyncedIfContentMatchesRemote(workRow, it)
                                }
                                if (syncedByHash == null) {
                                    uploadQueue.add(workRow)
                                }
                            }
                            else -> {
                                val workRow = ensureLocalContentFingerprint(row)
                                val merged = reconcileWithRemote(workRow, remote)
                                upsertBatch.add(merged)
                                when (merged.cloudState) {
                                    CloudSyncState.PENDING_UPLOAD -> {
                                        val skip = markSyncedIfContentMatchesRemote(merged, remote)
                                        if (skip == null) {
                                            uploadQueue.add(merged)
                                        }
                                    }
                                    CloudSyncState.PENDING_DOWNLOAD -> pendingDownloadPlaceholders++
                                    else -> Unit
                                }
                            }
                        }
                        if (upsertBatch.size >= ROOM_UPSERT_CHUNK) {
                            flushReconcileUpserts()
                        }
                        } finally {
                            removeActiveSyncItem(row.canonicalPath)
                            removeFromRunQueue(row.canonicalPath)
                        }
                    }
                    flushReconcileUpserts()
                    healStalePendingDownloads()
                    healAllStaleLocalCopyMetadata()
                    pendingDownloadPlaceholders = syncMetadataDao.countPendingDownloadStates()

                    val uploadBatchSize = uploadQueue.size
                    if (uploadBatchSize > 0) {
                        setSyncProgress(
                            SyncProgressPhase.RECONCILING_LOCAL,
                            "Enviando arquivos para a nuvem…",
                            "$uploadBatchSize envio(s) · até ${ThumbnailPace.stageCap(PARALLEL_UPLOADS)} em paralelo.",
                            alsoUpdateLastMessage = false,
                        )
                        setRunQueueFromEntities(
                            uploadQueue.sortedWith(syncQueueEntityComparator),
                            runQueueGlobalPending = uploadBatchSize,
                        )
                    } else {
                        clearRunQueueOnly()
                    }
                    uploaded += runParallelUploads(uploadQueue)
                    uploaded += applyPendingUploadRetries()
                    healStalePendingUploads()
                    clearRunQueueAndActiveTransfers()
                    val uploadStillPending = syncMetadataDao.countPendingUploadOperations()
                    if (uploadBatchSize > 0 || uploaded > 0 || uploadStillPending > 0) {
                        setSyncProgress(
                            SyncProgressPhase.RECONCILING_LOCAL,
                            if (uploadStillPending == 0) "Envio concluído" else "Ainda há envios pendentes",
                            buildString {
                                append("$uploaded de $uploadBatchSize enviado(s) nesta execução")
                                if (uploadStillPending > 0) {
                                    append(" · $uploadStillPending ainda aguardando (próximo sync ou rede)")
                                }
                            },
                            alsoUpdateLastMessage = false,
                        )
                    }
                    }

                    // A conferência da nuvem não deixa o status parado em "Envio concluído".
                    // O título só entra quando a galeria não segura o primeiro arquivo.
                    awaitGalleryUseBeforeNextSyncFile()
                    setSyncProgress(
                        SyncProgressPhase.REGISTERING_CLOUD_ONLY,
                        "Indexando arquivos da nuvem…",
                        "Conferindo o que ainda falta na nuvem.",
                        alsoUpdateLastMessage = false,
                    )
                    val onDevicePaths = localCopyPathsFromIndex()
                    val cloudOnlyCandidates = countCloudOnlyWork(onDevicePaths)
                    val cloudOnlyProcessed = AtomicInteger(0)
                    val cloudOnlyDone = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
                    val cloudOnlyCounted = AtomicInteger(0)
                    val cloudOnlyQueueMutex = Mutex()
                    val cloudOnlyQueueLabel = "Na nuvem…"
                    val cloudOnlyFeed = CloudOnlyWorkFeed(onDevicePaths)
                    var cloudOnlyDisplayAfter = ""
                    if (cloudOnlyCandidates > 0) {
                        awaitGalleryUseBeforeNextSyncFile()
                        setRunQueueDisplayRows(emptyList(), cloudOnlyCandidates)
                        setSyncProgress(
                            SyncProgressPhase.REGISTERING_CLOUD_ONLY,
                            "Indexando arquivos da nuvem…",
                            "0 / $cloudOnlyCandidates na nuvem · até ${ThumbnailPace.stageCap(PARALLEL_CLOUD_ONLY_REGISTER)} em paralelo.",
                            alsoUpdateLastMessage = false,
                            done = 0,
                            total = cloudOnlyCandidates.coerceAtLeast(1),
                        )
                    }
                    suspend fun topUpCloudOnlyQueue() {
                        cloudOnlyQueueMutex.withLock {
                            val queued = _state.value.runQueue.size
                            if (queued >= 80) return
                            val room = (CLOUD_ONLY_RUN_QUEUE_UI_CAP - queued).coerceAtMost(80 - queued)
                            if (room <= 0) return
                            val more = ArrayList<SyncQueueDisplayRow>(room)
                            while (more.size < room) {
                                val page = syncMetadataDao.getCloudOnlyPageAfter(
                                    cloudOnlyDisplayAfter,
                                    ROOM_UPSERT_CHUNK,
                                )
                                if (page.isEmpty()) break
                                for (row in page) {
                                    cloudOnlyDisplayAfter = row.canonicalPath
                                    if (row.canonicalPath in cloudOnlyDone) continue
                                    val remote = cloudOnlyRemoteIfNeeded(row, onDevicePaths) ?: continue
                                    more.add(
                                        SyncQueueDisplayRow(
                                            canonicalPath = row.canonicalPath,
                                            displayName = remote.name,
                                            statusLabel = cloudOnlyQueueLabel,
                                        ),
                                    )
                                    if (more.size >= room) break
                                }
                                if (page.size < ROOM_UPSERT_CHUNK) break
                            }
                            appendRunQueueDisplayRows(more, cloudOnlyDone)
                        }
                    }
                    if (cloudOnlyCandidates > 0) {
                        topUpCloudOnlyQueue()
                        withContext(Dispatchers.IO) {
                            supervisorScope {
                                List(ThumbnailPace.SYNC_SCREEN) {
                                    async {
                                        while (true) {
                                            awaitGalleryUseBeforeNextSyncFile()
                                            val next = cloudOnlyFeed.next() ?: break
                                            val (path, remote) = next
                                            ThumbnailPace.withPermit(ThumbnailPace.stageCap(PARALLEL_CLOUD_ONLY_REGISTER)) {
                                                ensureSyncMayContinue()
                                                coroutineContext.ensureActive()
                                                if (_state.value.isRunning) {
                                                    upsertActiveSyncItem(
                                                        ActiveSyncItem(
                                                            canonicalPath = path,
                                                            displayName = remote.name,
                                                            operationLabel = "Na nuvem…",
                                                        ),
                                                        force = true,
                                                    )
                                                }
                                                try {
                                                    if (completeCloudOnlyItem(path, remote)) {
                                                        cloudOnlyCounted.incrementAndGet()
                                                    }
                                                    scheduleGalleryDisplayRefreshCoalesced()
                                                } finally {
                                                    cloudOnlyDone.add(path)
                                                    val index = cloudOnlyProcessed.incrementAndGet()
                                                    if (index == 1 ||
                                                        index % 8 == 0 ||
                                                        index == cloudOnlyCandidates
                                                    ) {
                                                        setSyncProgress(
                                                            SyncProgressPhase.REGISTERING_CLOUD_ONLY,
                                                            "Indexando arquivos da nuvem…",
                                                            "$index / $cloudOnlyCandidates na nuvem · " +
                                                                "${cloudOnlyCounted.get()} já gravados nesta passagem · " +
                                                                "até ${ThumbnailPace.stageCap(PARALLEL_CLOUD_ONLY_REGISTER)} em paralelo.",
                                                            alsoUpdateLastMessage = false,
                                                            done = index,
                                                            total = cloudOnlyCandidates,
                                                        )
                                                    }
                                                    removeFromRunQueue(path)
                                                    removeActiveSyncItem(path)
                                                    topUpCloudOnlyQueue()
                                                }
                                            }
                                        }
                                    }
                                }.awaitAll()
                            }
                        }
                        cloudOnly += cloudOnlyCounted.get()
                        clearRunQueueOnly()
                        finishMissingCloudThumbnailsDuringCloudIndex()
                    }

                    val pendingCount = syncMetadataDao.countPendingOperations()
                    var freedLocal = 0
                    val allowDialog = appForegroundState.isInForeground()
                    if (syncPreferences.autoFreeLocalSpaceWhenSynced) {
                        freedLocal += autoReleaseSyncedLocalCopies(
                            allowSystemDialog = allowDialog,
                            scope = AutoReleaseSyncedScope.UPLOADED_THIS_SESSION,
                        )
                    }
                    if (syncPreferences.autoFreeLocalSpaceWhenIdle) {
                        freedLocal += autoReleaseIdleLocalCopies(allowSystemDialog = allowDialog)
                    }
                    val freeMsg = if (freedLocal > 0) ", $freedLocal liberados (placeholder na nuvem)" else ""
                    val seenLocalIds = indexPassLocalItemsById.keys
                    val seenLocalPaths = indexPassLocalItemsById.values.map {
                        SyncPaths.canonicalFromLocal(it)
                    }.toSet()
                    indexPassLocalItemsById = emptyMap()
                    setSyncProgress(
                        SyncProgressPhase.SANITIZING_INDEX,
                        "Verificando consistência do índice…",
                        "Remove entradas obsoletas e alinha com aparelho/nuvem.",
                    )
                    healAllStaleLocalCopyMetadata()
                    val sanitized = runIndexSanitizePass(
                        seenLocalCanonicalPaths = seenLocalPaths,
                        seenLocalMediaIds = seenLocalIds,
                        remoteCanonicalPaths = remotePathsFromListing(),
                        remoteListingAvailable = true,
                    )
                    if (!resumeCloud) {
                        runFinalGpsIndex()
                    }
                    setSyncProgress(
                        SyncProgressPhase.FINISHING,
                        "Finalizando sincronismo…",
                        "",
                        alsoUpdateLastMessage = false,
                    )
                    val coreSyncMessage = buildString {
                        append(
                            "Sync: $uploaded enviados, $pendingDownloadPlaceholders download(s) " +
                                "só miniatura (nuvem), $cloudOnly só na nuvem$freeMsg.",
                        )
                        if (sanitized.removedRows > 0) {
                            append("\nManutenção: ${sanitized.removedRows} entrada(s) obsoleta(s) removida(s).")
                        }
                        append(
                            "\nMiniaturas que faltam continuam em 2º plano.",
                        )
                    }
                    _state.value = _state.value.copy(
                        isOffline = false,
                        pendingOperations = pendingCount,
                        lastMessage = coreSyncMessage,
                    )
                    sweepTransientErrorsAfterSuccessfulSync()
                    if (freedLocal > 0) {
                        syncPreferences.extendMediaLibraryWatchSuppression(
                            SyncPreferences.MEDIA_LIBRARY_SUPPRESS_AFTER_LOCAL_RELEASE_MS,
                        )
                    }
                    ensureNotCancelled()
                    if (resumeCloud) {
                        // A etapa da nuvem fechou. Em seguida o sync recomeça pelo aparelho.
                        resumeCloud = false
                        syncPreferences.resumeCloudAfterLocalPrep = false
                        _state.value = _state.value.copy(
                            isRunning = true,
                            progressPhase = SyncProgressPhase.INDEXING_LOCAL,
                            activityHeadline = "Indexando arquivos do aparelho…",
                            activityDetail = "A nuvem terminou. O sync recomeça pelo aparelho.",
                            syncProgressPercent = 0,
                            operationProgressPercent = 0,
                        )
                        continue
                    }
                    syncPreferences.resumeCloudAfterLocalPrep = false
                    // Envios e índice já fecharam. O status solta aqui; miniaturas e a contagem seguem depois.
                    finishBidirectionalSyncAndRelease(coreSyncMessage)
                    summary = SyncSummary(uploaded, pendingDownloadPlaceholders, cloudOnly)
                    } catch (restart: GalleryUseSyncPause.Restart) {
                        galleryUsePauseRestart.set(false)
                        resumeCloud = false
                        syncPreferences.resumeCloudAfterLocalPrep = false
                        automaticCloudPhase.set(false)
                        setSyncProgress(
                            SyncProgressPhase.INDEXING_LOCAL,
                            "Indexando arquivos do aparelho…",
                            "A galeria mudou além do limite. O sync recomeça pelo aparelho.",
                        )
                        continue
                    }
                    }
                    summary ?: error("Sync sem resultado")
                }.onFailure { error ->
                    if (syncEpoch.get() != epoch) return@onFailure
                    val cancelled = error is CancellationException
                    val userCancelled = cancelled && syncCancelReason.get() == SyncCancelReason.USER
                    endGroupedSyncProcess()
                    _state.value = _state.value.copy(
                        isRunning = false,
                        syncStartPending = false,
                        groupedSyncProcess = false,
                        activeItems = emptyList(),
                        runQueue = emptyList(),
                        progressPhase = SyncProgressPhase.IDLE,
                        activityHeadline = "",
                        activityDetail = "",
                        syncProgressPercent = null,
                        operationProgressPercent = null,
                        lastMessage = when {
                            cancelled -> cancellationResultMessage()
                            GraphRateLimit.isRateLimit(error) -> {
                                deferCloudRateLimitUntilInterval()
                                rateLimitWaitMessage()
                            }
                            else -> {
                                com.onegallery.sync.debug.DebugCrashLog.record("sincronismo", error)
                                error.message ?: "Erro na sincronização."
                            }
                        },
                    )
                    if (cancelled && !userCancelled) {
                        finishInterruptedSync(cancelled = true, userCancelled = false)
                    }
                }
            }
        } catch (cancelled: CancellationException) {
            if (syncEpoch.get() == epoch) {
                settleStoppedUiIfIdle()
            }
            throw cancelled
        } finally {
            automaticCloudPhase.set(false)
            userInitiatedSyncActive.set(false)
            clearSyncStartPending()
            longTaskMutex.unlock()
        }
    }

    /** Reindexa EXIF/GPS local + trechos na nuvem (mapa de locais). */
    suspend fun refreshPhotoLocations(userInitiated: Boolean = true): Result<Int> {
        ensureAutoSyncAllowed(userInitiated)?.let { denied ->
            return Result.failure(denied.exceptionOrNull() ?: IllegalStateException("Sync pausado"))
        }
        return longTaskMutex.withLock {
            withSyncForeground {
                try {
                    prepareSyncSession(userInitiated)
                } catch (cancelled: CancellationException) {
                    return@withSyncForeground Result.failure(cancelled)
                }
                bindActiveLongTaskJob()
                _state.value = _state.value.copy(
                    isRunning = true,
                    progressPhase = SyncProgressPhase.BACKFILL_GPS,
                    activityHeadline = "Indexando localização (GPS)…",
                    activityDetail = "Preparando fila…",
                    lastMessage = "Indexando localização das fotos…",
                    syncProgressPercent = 0,
                    operationProgressPercent = 0,
                    runQueue = emptyList(),
                    activeItems = emptyList(),
                )
                val result = runCatching {
                    ensureNotCancelled()
                    indexLocalLibrary(manageRunningState = false, userInitiated = userInitiated).getOrThrow()
                    backfillMissingGpsLocations(
                        maxRounds = GPS_BACKFILL_MANUAL_ROUNDS,
                        resetCursor = true,
                    )
                    try {
                        backfillMissingCaptureTimes()
                    } finally {
                        clearRunQueueAndActiveTransfers()
                    }
                    indexPassLocalItemsById = emptyMap()
                    syncMetadataDao.countRowsWithGps()
                }
                result.onSuccess { withGps ->
                    val stillMissing = countIndexedMissingGps()
                    _state.value = _state.value.copy(
                        isRunning = false,
                        activeItems = emptyList(),
                        runQueue = emptyList(),
                        progressPhase = SyncProgressPhase.IDLE,
                        activityHeadline = "",
                        activityDetail = "",
                        syncProgressPercent = null,
                        operationProgressPercent = null,
                        lastMessage = when {
                            withGps == 0 ->
                                "Nenhuma foto com GPS encontrada. Conceda “Localização das mídias” " +
                                    "e confira se a câmera grava localização."
                            stillMissing > 0 ->
                                "Mapa: $withGps com GPS · $stillMissing ainda sem coordenadas " +
                                    "(sem EXIF, só na nuvem ou sync interrompido — sincronize de novo)."
                            else -> "Mapa: $withGps mídia(s) com GPS no índice."
                        },
                    )
                }.onFailure { error ->
                    val cancelled = error is CancellationException
                    val userCancelled = cancelled && isUserCancellation()
                    _state.value = _state.value.copy(
                        isRunning = false,
                        activeItems = emptyList(),
                        syncProgressPercent = null,
                        operationProgressPercent = null,
                        lastMessage = if (cancelled) {
                            cancellationResultMessage()
                        } else {
                            run {
                                com.onegallery.sync.debug.DebugCrashLog.record("GPS", error)
                                error.message ?: "Erro ao indexar GPS."
                            }
                        },
                    )
                    if (cancelled && !userCancelled && shouldResumeWorkAfterInterrupt()) {
                        resetSyncCancel()
                    }
                }
                result
            }
        }
    }

    /**
     * Checagem manual da galeria inteira. Percorre todos os arquivos e só completa
     * o que ainda falta. Foto já conferida, inclusive sem GPS, não é reaberta.
     */
    suspend fun reprocessEntireGallery(userInitiated: Boolean = true): Result<Int> {
        ensureAutoSyncAllowed(userInitiated)?.let { denied ->
            return Result.failure(denied.exceptionOrNull() ?: IllegalStateException("Sync pausado"))
        }
        return longTaskMutex.withLock {
            withSyncForeground {
                try {
                    prepareSyncSession(userInitiated)
                } catch (cancelled: CancellationException) {
                    return@withSyncForeground Result.failure(cancelled)
                }
                bindActiveLongTaskJob()
                _state.value = _state.value.copy(
                    isRunning = true,
                    progressPhase = SyncProgressPhase.INDEXING_LOCAL,
                    activityHeadline = "Conferindo a galeria…",
                    activityDetail = "Checagem completa. Só o que ainda falta é lido.",
                    lastMessage = "Conferindo a galeria…",
                    syncProgressPercent = 0,
                    operationProgressPercent = 0,
                    runQueue = emptyList(),
                    activeItems = emptyList(),
                )
                val result = runCatching {
                    ensureNotCancelled()
                    reopenVideoThumbnailsForFullCheck()
                    val localCount = indexLocalLibraryBody(manageRunningState = false).getOrThrow()
                    finishMissingLocalThumbnailsBeforeCloud()
                    checkCloudOnlyGaps()
                    refreshThumbnailCacheStats(force = true)
                    indexPassLocalItemsById = emptyMap()
                    localCount
                }
                result.onSuccess { localCount ->
                    _state.value = _state.value.copy(
                        isRunning = false,
                        activeItems = emptyList(),
                        runQueue = emptyList(),
                        progressPhase = SyncProgressPhase.IDLE,
                        activityHeadline = "",
                        activityDetail = "",
                        syncProgressPercent = null,
                        operationProgressPercent = null,
                        lastMessage = "Checagem concluída: $localCount arquivo(s) do aparelho conferidos.",
                    )
                }.onFailure { error ->
                    val cancelled = error is CancellationException
                    val userCancelled = cancelled && isUserCancellation()
                    _state.value = _state.value.copy(
                        isRunning = false,
                        activeItems = emptyList(),
                        runQueue = emptyList(),
                        progressPhase = SyncProgressPhase.IDLE,
                        activityHeadline = "",
                        activityDetail = "",
                        syncProgressPercent = null,
                        operationProgressPercent = null,
                        lastMessage = if (cancelled) {
                            cancellationResultMessage()
                        } else {
                            run {
                                com.onegallery.sync.debug.DebugCrashLog.record("checagem", error)
                                error.message ?: "Erro na checagem da galeria."
                            }
                        },
                    )
                    if (cancelled && !userCancelled && shouldResumeWorkAfterInterrupt()) {
                        resetSyncCancel()
                    }
                }
                result
            }
        }
    }

    /**
     * Sync agendado seguinte ao completo: tenta de novo o vídeo que ficou sem miniatura.
     * Se as tentativas acabarem, grava o ícone de sem miniatura.
     */
    private suspend fun retryParkedVideoThumbnailsOnScheduledSync() {
        val parked = syncPreferences.videoThumbsAwaitingScheduledRetry()
        if (parked.isEmpty()) return
        var changed = false
        for (path in parked) {
            ensureNotCancelled()
            var recovered = false
            repeat(THUMB_VIDEO_SCHEDULED_RETRY_ATTEMPTS) {
                if (recovered) return@repeat
                if (galleryThumbnailService.retryScheduledVideoThumbnail(path)) {
                    recovered = true
                }
            }
            if (!recovered) {
                val row = syncMetadataDao.getByCanonicalPath(path)
                if (row != null) {
                    galleryThumbnailService.persistMinimalPlaceholderThumbnail(row)
                }
            }
            syncPreferences.clearVideoThumbScheduledRetry(path)
            syncPreferences.clearThumbnailFailure(path)
            changed = true
        }
        if (changed) notifyGalleryDisplayRefresh()
    }

    private suspend fun reopenVideoThumbnailsForFullCheck() {
        var changed = false
        syncMetadataDao.getAll().forEach { row ->
            ensureNotCancelled()
            val waiting = syncPreferences.isVideoThumbAwaitingScheduledRetry(row.canonicalPath)
            val gaveUp = galleryThumbnailService.hasGiveUpThumbnail(row)
            if (!waiting && !gaveUp) return@forEach
            if (!GalleryMapper.isVideoFileName(row.displayName)) return@forEach
            galleryThumbnailService.reopenVideoThumbnailForFullCheck(row)
            changed = true
        }
        if (changed) notifyGalleryDisplayRefresh()
    }

    private suspend fun checkCloudOnlyGaps() {
        val cloudOnly = syncMetadataDao.getAll().filter { row ->
            row.localMediaId == null && !row.oneDriveItemId.isNullOrBlank()
        }
        if (cloudOnly.isEmpty()) return
        cloudOnly.forEach { row ->
            ensureNotCancelled()
            val metadataReady = localMetadataAlreadyPrepared(
                capturedAtSeconds = row.capturedAtSeconds,
                localCaptureTimeProbed = row.localCaptureTimeProbed,
            )
            val needsThumbnail = rowNeedsThumbnailPrefetch(row) && rowCanBuildThumbnail(row)
            if (metadataReady && !needsThumbnail) return@forEach
            val completed = if (metadataReady) {
                row
            } else {
                rowWithCaptureTime(row)
            }
            if (completed != row) {
                syncMetadataDao.upsert(completed)
            }
            if (needsThumbnail) {
                generateThumbnailsAlongsideIndex(
                    paths = listOf(row.canonicalPath),
                    localSourcesOnly = false,
                    cloudSourcesOnly = true,
                )
            }
        }
    }

    suspend fun ensureThumbnailCached(
        canonicalPath: String,
        onProgress: ((bytesCompleted: Long, totalBytes: Long?) -> Unit)? = null,
        preferCloudFirst: Boolean = false,
        lightweightPrefetch: Boolean = false,
        localSourcesOnly: Boolean = false,
        cloudSourcesOnly: Boolean = false,
        /** Grade / detalhe: amostras maiores do MP4 na nuvem. */
        cloudVideoAggressive: Boolean = false,
    ): Result<File?> = galleryThumbnailService.ensureThumbnailCached(
        canonicalPath,
        onProgress,
        preferCloudFirst,
        lightweightPrefetch,
        localSourcesOnly,
        cloudSourcesOnly,
        cloudVideoAggressive,
    )

    /**
     * Uma vez por processo, ao abrir a galeria: encerra quem já falhou 5 vezes
     * e tenta capturar de novo. A falha mantém o cinza e fora da fila.
     */
    suspend fun retryImpossibleThumbnailsAfterGalleryOpen() {
        if (!impossibleThumbRetryStarted.compareAndSet(false, true)) return
        awaitGalleryVisibleBeforeCompetingWork()
        withContext(Dispatchers.IO) {
            var waits = 0
            while (_state.value.isRunning && waits < 40) {
                delay(3_000)
                waits++
            }
            if (_state.value.isRunning) return@withContext
            giveUpStubbornThumbnailsBatch(ThumbnailPostSyncEngine.THUMB_STUBBORN_PLACEHOLDER_CAP)
            val rows = syncMetadataDao.getAll().filter { row ->
                galleryThumbnailService.hasGiveUpThumbnail(row)
            }
            if (rows.isEmpty()) return@withContext
            var recovered = 0
            for (row in rows) {
                while (com.onegallery.sync.ui.gallery.GalleryGridScrollGate.isUserScrollingGrid) {
                    delay(48)
                }
                if (_state.value.isRunning) break
                if (galleryThumbnailService.retryGiveUpThumbnail(row.canonicalPath)) {
                    recovered++
                }
            }
            if (recovered > 0) notifyGalleryDisplayRefresh()
        }
    }

    private fun activeSyncProgressCallback(
        row: SyncMetadataEntity,
        operationLabel: String,
    ): ((Long, Long?) -> Unit)? {
        if (!shouldPublishSyncActivityUi()) return null
        return { done, total ->
            upsertActiveSyncItem(
                ActiveSyncItem(
                    canonicalPath = row.canonicalPath,
                    displayName = row.displayName,
                    operationLabel = operationLabel,
                    bytesCompleted = done,
                    totalBytes = total,
                    showTransferProgress = false,
                ),
                force = done == 0L || (total != null && done >= total),
            )
        }
    }


    /** Sessão da nuvem fora da thread principal, para o preparando não ficar preso. */
    private suspend fun ensureCloudSession(): Result<Unit> {
        if (usesDropbox()) return dropboxRepository.ensureSession()
        if (syncPreferences.syncMode != SyncMode.ONEDRIVE_GRAPH) return Result.success(Unit)
        return withContext(Dispatchers.IO) {
            oneDriveRepository.ensureGraphSession()
        }
    }

    suspend fun needsOriginalRecall(canonicalPath: String): Boolean {
        val row = syncMetadataDao.getByCanonicalPath(canonicalPath) ?: return false
        if (row.oneDriveItemId.isNullOrBlank()) return false
        resolveViewableOriginalFile(row)?.let { cached ->
            persistCachedOriginalPath(row, cached)
            return false
        }
        if (hasLocalOriginalOnDevice(row)) return false
        return true
    }

    /** Original completo já no aparelho (Galeria ou pasta de cache do app). */
    private fun resolveViewableOriginalFile(row: SyncMetadataEntity): File? {
        fun acceptOriginal(file: File): File? {
            if (!file.isFile || file.length() <= 0L) return null
            val remoteBytes = row.remoteSizeBytes
            if (remoteBytes != null && remoteBytes > 48_000L &&
                file.length() < (remoteBytes * 0.85).toLong()
            ) {
                return null
            }
            return file
        }
        row.cachedFilePath?.let { path ->
            acceptOriginal(File(path))?.let { return it }
        }
        mediaCacheRepository.originalIfCached(row.canonicalPath)?.let { acceptOriginal(it)?.let { return it } }
        return null
    }

    private suspend fun persistCachedOriginalPath(row: SyncMetadataEntity, file: File) {
        if (!file.isFile || file.length() <= 0L) return
        rememberRecalledOriginal(row.canonicalPath, file)
        val captureFromFile = row.capturedAtSeconds?.takeIf { it > 0L }
            ?: mediaCaptureTimeResolver.resolveFromFile(file)?.takeIf { it > 0L }
        val nextCloudState = cloudStateAfterVerifiedLocal(row, file)
        val nextRow = row.copy(
            cachedFilePath = file.absolutePath,
            lastError = null,
            cloudState = nextCloudState,
            localReleasedForSpace = false,
            capturedAtSeconds = captureFromFile ?: row.capturedAtSeconds,
        )
        if (nextRow.cachedFilePath == row.cachedFilePath &&
            nextRow.cloudState == row.cloudState &&
            nextRow.capturedAtSeconds == row.capturedAtSeconds
        ) {
            notifyGalleryDisplayRefresh()
            return
        }
        syncMetadataDao.upsert(nextRow)
        notifyGalleryDisplayRefresh()
    }

    /** Baixa da nuvem (se preciso); importação na galeria roda em segundo plano. */
    suspend fun recallOriginalToDevice(canonicalPath: String): Result<File> {
        return withContext(Dispatchers.IO) {
            ensureCloudSession().getOrElse { return@withContext Result.failure(it) }
            val mutex = onDemandOriginalMutexes.getOrPut(canonicalPath) { Mutex() }
            mutex.withLock {
                try {
                    downloadOriginalOnDemandLocked(canonicalPath)
                } catch (cancelled: CancellationException) {
                    Result.failure(IllegalStateException("Recuperação cancelada."))
                } catch (unexpected: Throwable) {
                    Result.failure(unexpected)
                }
            }
        }
    }

    suspend fun downloadOriginalOnDemand(canonicalPath: String): Result<File> =
        recallOriginalToDevice(canonicalPath)

    private suspend fun downloadOriginalOnDemandLocked(canonicalPath: String): Result<File> {
        val row = syncMetadataDao.getByCanonicalPath(canonicalPath)
            ?: return Result.failure(IllegalArgumentException("Item não encontrado"))

        if (hasLocalOriginalOnDevice(row)) {
            resolveViewableOriginalFile(row)?.let { return Result.success(it) }
            return Result.failure(IllegalStateException("Original já está no dispositivo"))
        }

        if (!networkMonitor.isOnline()) {
            val offlineRemote = remoteFingerprintFromIndexedRow(row)
            val cached = resolveViewableOriginalFile(row)
                ?: mediaCacheRepository.originalIfCached(canonicalPath)
            if (offlineRemote != null && cached != null &&
                localFileMatchesRemote(cached, row, offlineRemote)
            ) {
                return finalizeRecallReuse(row, cached, offlineRemote)
            }
            return Result.failure(IllegalStateException("Offline — conecte-se para baixar o original"))
        }

        val remoteFingerprint = fetchRemoteFingerprintForRecall(row)

        resolveViewableOriginalFile(row)?.let { existing ->
            if (remoteFingerprint != null && !localFileMatchesRemote(existing, row, remoteFingerprint)) {
                dropStaleRecallCache(row)
            } else {
                return finalizeRecallReuse(row, existing, remoteFingerprint)
            }
        }

        val itemId = row.oneDriveItemId
            ?: return Result.failure(IllegalStateException("Sem referência na ${cloudServiceName()}"))

        val target = mediaCacheRepository.originalFile(canonicalPath)
        if (target.isFile && target.length() > 0L) {
            if (remoteFingerprint != null && localFileMatchesRemote(target, row, remoteFingerprint)) {
                return finalizeRecallReuse(row, target, remoteFingerprint)
            }
            target.delete()
        }

        downloadRemoteFile(
            remoteId = itemId,
            target = target,
            canonicalPath = row.canonicalPath,
            displayName = row.displayName,
            operationLabel = "Recuperando da nuvem…",
            honorSyncCancel = false,
            updateSyncUi = false,
            useSimpleStreamDownload = true,
        ).getOrElse { error ->
            return Result.failure(
                error.takeUnless { it is CancellationException }
                    ?: IllegalStateException("Download cancelado."),
            )
        }
        if (!target.isFile || target.length() <= 0L) {
            return Result.failure(IllegalStateException("Não foi possível obter o arquivo da nuvem."))
        }

        val verifyRemote = fetchRemoteFingerprintForRecall(row) ?: remoteFingerprint
        if (verifyRemote != null && !localFileMatchesRemote(target, row, verifyRemote)) {
            target.delete()
            return Result.failure(
                IllegalStateException("Arquivo baixado não confere com a nuvem (hash/tamanho)."),
            )
        }
        return finalizeRecallReuse(row, target, verifyRemote)
    }

    private suspend fun fetchRemoteFingerprintForRecall(row: SyncMetadataEntity): RemoteDriveFile? {
        if (row.oneDriveItemId.isNullOrBlank()) return null
        return when (syncPreferences.syncMode) {
            SyncMode.ONEDRIVE_GRAPH -> {
                oneDriveRepository.lookupRemoteFileAtCanonicalPath(row.canonicalPath).getOrNull()
                    ?: oneDriveRepository.getRemoteDriveFileByItemId(
                        row.oneDriveItemId!!,
                        row.canonicalPath,
                    ).getOrNull()
            }
            SyncMode.DROPBOX -> {
                dropboxRepository.lookupRemoteFile(row.canonicalPath).getOrNull()
                    ?: dropboxRepository.getRemoteFileById(
                        row.oneDriveItemId!!,
                        row.canonicalPath,
                    ).getOrNull()
            }
            SyncMode.ONEDRIVE_FOLDER, SyncMode.ONEDRIVE_LOCAL_MIRROR ->
                remoteFingerprintFromIndexedRow(row)
            SyncMode.LOCAL_ONLY -> null
        }
    }

    private fun remoteFingerprintFromIndexedRow(row: SyncMetadataEntity): RemoteDriveFile? {
        val hash = row.remoteQuickXorHash?.takeIf { it.isNotBlank() } ?: return null
        val size = row.remoteSizeBytes ?: return null
        val itemId = row.oneDriveItemId ?: return null
        return RemoteDriveFile(
            itemId = itemId,
            name = row.displayName,
            canonicalPath = row.canonicalPath,
            modifiedAtEpoch = row.remoteModifiedAt,
            sizeBytes = size,
            quickXorHash = hash,
        )
    }

    private suspend fun localFileMatchesRemote(
        file: File,
        row: SyncMetadataEntity,
        remote: RemoteDriveFile,
    ): Boolean {
        if (!file.isFile || file.length() <= 0L) return false
        val size = file.length()
        if (!ContentFingerprint.sizesEqual(size, remote.sizeBytes)) return false
        val hash = if (
            ContentFingerprint.hashesEqual(row.localQuickXorHash, remote.quickXorHash) &&
            row.localSizeBytes == size
        ) {
            row.localQuickXorHash!!
        } else {
            withContext(Dispatchers.IO) {
                localContentHash(file)
            }
        }
        return ContentFingerprint.matchesRemote(hash, size, remote)
    }

    private suspend fun dropStaleRecallCache(row: SyncMetadataEntity) {
        mediaCacheRepository.deleteOriginalOnly(row.canonicalPath)
        if (!row.cachedFilePath.isNullOrBlank()) {
            syncMetadataDao.upsert(row.copy(cachedFilePath = null))
        }
    }

    private suspend fun finalizeRecallReuse(
        row: SyncMetadataEntity,
        file: File,
        remote: RemoteDriveFile?,
    ): Result<File> {
        val localHash = withContext(Dispatchers.IO) {
            localContentHash(file)
        }
        val localSize = file.length()
        if (!file.isFile || file.length() <= 0L) {
            return Result.failure(IllegalStateException("Não foi possível obter o arquivo da nuvem."))
        }
        rememberRecalledOriginal(row.canonicalPath, file)
        val synced = row.copy(
            cachedFilePath = file.absolutePath,
            localQuickXorHash = localHash,
            localSizeBytes = localSize,
            remoteQuickXorHash = remote?.quickXorHash ?: row.remoteQuickXorHash,
            remoteSizeBytes = remote?.sizeBytes ?: row.remoteSizeBytes,
            remoteModifiedAt = remoteEpochSeconds(remote?.modifiedAtEpoch) ?: row.remoteModifiedAt,
            oneDriveItemId = remote?.itemId ?: row.oneDriveItemId,
            cloudState = cloudStateAfterVerifiedLocal(row, file),
            localReleasedForSpace = false,
            lastError = null,
        )
        syncMetadataDao.upsert(synced)
        notifyGalleryDisplayRefresh()
        if (!hasLocalOriginalOnDevice(synced)) {
            scheduleRecalledGalleryImport(row.canonicalPath, file)
        }
        return Result.success(file)
    }

    private fun scheduleRecalledGalleryImport(canonicalPath: String, sourceFile: File) {
        val scope = backgroundScope ?: return
        scope.launch(Dispatchers.IO) {
            val mutex = onDemandOriginalMutexes.getOrPut(canonicalPath) { Mutex() }
            mutex.withLock {
                val row = syncMetadataDao.getByCanonicalPath(canonicalPath) ?: return@launch
                if (hasLocalOriginalOnDevice(row)) return@launch
                importRecalledOriginalToGallery(row, sourceFile)
            }
        }
    }

    private fun localOriginalPresent(row: SyncMetadataEntity): Boolean {
        if (row.localReleasedForSpace) return false
        row.localMediaId?.let { id ->
            val kind = if (GalleryMapper.isVideoFileName(row.displayName)) {
                com.onegallery.sync.data.local.MediaKind.VIDEO
            } else {
                com.onegallery.sync.data.local.MediaKind.IMAGE
            }
            if (localMediaRepository.contentUriForMediaId(id, kind) != null) return true
        }
        row.localContentUri?.let { parsed ->
            val uri = Uri.parse(parsed)
            if (mediaDeleteRequestRouter.uriExists(appContext, uri)) return true
        }
        return false
    }

    private fun hasLocalOriginalOnDevice(row: SyncMetadataEntity): Boolean {
        if (row.cloudState == CloudSyncState.CLOUD_ONLY) return false
        return localOriginalPresent(row)
    }

    private suspend fun importRecalledOriginalToGallery(
        row: SyncMetadataEntity,
        sourceFile: File,
    ): Result<File> {
        val kind = if (GalleryMapper.isVideoFileName(row.displayName)) {
            com.onegallery.sync.data.local.MediaKind.VIDEO
        } else {
            com.onegallery.sync.data.local.MediaKind.IMAGE
        }
        var updated = row.copy(
            cachedFilePath = sourceFile.absolutePath,
            lastError = null,
        )
        if (!hasLocalOriginalOnDevice(updated)) {
            val captureSeconds = row.capturedAtSeconds?.takeIf { it > 0L }
                ?: mediaCaptureTimeResolver.resolveFromFile(sourceFile)
                ?: row.remoteModifiedAt?.takeIf { it > 0L }
            val imported = localMediaRepository.importIntoMediaStore(
                canonicalPath = row.canonicalPath,
                displayName = row.displayName,
                kind = kind,
                sourceFile = sourceFile,
                takenAtEpochSeconds = captureSeconds,
                storedGalleryFolder = row.localGalleryRelativePath,
            ).getOrElse { error ->
                val message = error.message?.takeIf { it.isNotBlank() }
                    ?: "Não foi possível copiar para a galeria do aparelho."
                syncMetadataDao.upsert(
                    updated.copy(
                        lastError = message,
                        cloudState = if (resolveViewableOriginalFile(updated) != null) {
                            updated.cloudState
                        } else {
                            CloudSyncState.CLOUD_ONLY
                        },
                    ),
                )
                notifyGalleryDisplayRefresh()
                return Result.failure(
                    error.takeUnless { it is CancellationException }
                        ?: IllegalStateException("Importação cancelada."),
                )
            }
            val stableModified = captureSeconds ?: imported.dateModifiedSeconds
            updated = updated.copy(
                localMediaId = imported.id,
                localContentUri = imported.uri.toString(),
                localGalleryRelativePath = imported.relativePath ?: row.localGalleryRelativePath,
                localModifiedAt = stableModified,
                capturedAtSeconds = captureSeconds ?: row.capturedAtSeconds,
                localReleasedForSpace = false,
                cloudState = CloudSyncState.SYNCED,
            )
        } else {
            val captureFromFile = row.capturedAtSeconds?.takeIf { it > 0L }
                ?: mediaCaptureTimeResolver.resolveFromFile(sourceFile)?.takeIf { it > 0L }
            updated = updated.copy(
                capturedAtSeconds = captureFromFile ?: row.capturedAtSeconds,
                cloudState = when (updated.cloudState) {
                    CloudSyncState.CLOUD_ONLY, CloudSyncState.PENDING_DOWNLOAD -> CloudSyncState.SYNCED
                    else -> updated.cloudState
                },
            )
        }
        syncMetadataDao.upsert(updated)
        notifyGalleryDisplayRefresh()
        runCatching { galleryThumbnailService.ensureThumbnailCached(row.canonicalPath) }
        return Result.success(sourceFile)
    }

    suspend fun resolvePendingDelete(
        canonicalPath: String,
        confirmed: Boolean,
        skipLocalMediaStoreDelete: Boolean = false,
    ): Result<Unit> {
        val row = syncMetadataDao.getByCanonicalPath(canonicalPath)
            ?: return Result.failure(IllegalArgumentException("Item não encontrado"))
        if (row.pendingDeleteTarget == PendingDeleteTarget.NONE) return Result.success(Unit)

        if (!confirmed) {
            syncMetadataDao.upsert(
                row.copy(
                    pendingDeleteTarget = PendingDeleteTarget.NONE,
                    cloudState = restoredCloudState(row),
                    lastError = null,
                ),
            )
            return Result.success(Unit)
        }

        return runCatching {
            executeDeleteTarget(row, row.pendingDeleteTarget, skipLocalMediaStoreDelete)
        }
    }

    private suspend fun executeDeleteTarget(
        row: SyncMetadataEntity,
        target: PendingDeleteTarget,
        skipLocalMediaStoreDelete: Boolean,
    ) {
        val canonicalPath = row.canonicalPath
        when (target) {
            PendingDeleteTarget.LOCAL -> {
                if (!skipLocalMediaStoreDelete) {
                    deleteLocalMediaStoreCopy(row).getOrThrow()
                }
                mediaCacheRepository.deleteCached(canonicalPath)
                if (row.oneDriveItemId != null) {
                    syncMetadataDao.upsert(
                        row.copy(
                            localMediaId = null,
                            localContentUri = null,
                            pendingDeleteTarget = PendingDeleteTarget.NONE,
                            cloudState = CloudSyncState.CLOUD_ONLY,
                        ),
                    )
                } else {
                    syncMetadataDao.deleteByCanonicalPath(canonicalPath)
                }
            }
            PendingDeleteTarget.REMOTE -> {
                row.oneDriveItemId?.let { deleteRemoteFile(it).getOrThrow() }
                if (row.localMediaId != null) {
                    syncMetadataDao.upsert(
                        row.copy(
                            oneDriveItemId = null,
                            pendingDeleteTarget = PendingDeleteTarget.NONE,
                            cloudState = CloudSyncState.LOCAL_ONLY,
                        ),
                    )
                } else {
                    syncMetadataDao.deleteByCanonicalPath(canonicalPath)
                }
            }
            PendingDeleteTarget.BOTH -> {
                row.oneDriveItemId?.let { deleteRemoteFile(it).getOrThrow() }
                if (!skipLocalMediaStoreDelete) {
                    deleteLocalMediaStoreCopy(row).getOrThrow()
                }
                mediaCacheRepository.deleteCached(canonicalPath)
                syncMetadataDao.deleteByCanonicalPath(canonicalPath)
            }
            PendingDeleteTarget.NONE -> Unit
        }
    }

    suspend fun requestDelete(canonicalPath: String, target: PendingDeleteTarget): Result<Unit> {
        val row = syncMetadataDao.getByCanonicalPath(canonicalPath)
            ?: return Result.failure(IllegalArgumentException("Item não encontrado"))
        syncMetadataDao.upsert(row.copy(pendingDeleteTarget = target))
        return Result.success(Unit)
    }

    suspend fun createUserAlbum(title: String): Result<UserAlbumEntity> {
        val trimmed = title.trim()
        if (trimmed.isBlank()) {
            return Result.failure(IllegalArgumentException("Informe um nome para o álbum."))
        }
        val entity = UserAlbumEntity(
            id = java.util.UUID.randomUUID().toString(),
            title = trimmed,
            createdAtEpoch = System.currentTimeMillis() / 1000,
        )
        userAlbumDao.upsert(entity)
        return Result.success(entity)
    }

    suspend fun moveItemsToUserAlbum(canonicalPaths: List<String>, albumTitle: String?): Result<Int> {
        if (canonicalPaths.isEmpty()) return Result.success(0)
        val normalized = albumTitle?.trim()?.takeIf { it.isNotBlank() }
        canonicalPaths.forEach { path ->
            syncMetadataDao.updateUserAlbum(path, normalized)
        }
        return Result.success(canonicalPaths.size)
    }

    suspend fun renameUserAlbum(oldTitle: String, newTitle: String): Result<Unit> {
        val from = oldTitle.trim()
        val to = newTitle.trim()
        if (from.isBlank() || to.isBlank()) {
            return Result.failure(IllegalArgumentException("Informe um nome válido."))
        }
        if (from.equals(to, ignoreCase = true)) return Result.success(Unit)
        val entity = userAlbumDao.getByTitle(from)
            ?: return Result.failure(IllegalArgumentException("Só álbuns personalizados podem ser renomeados."))
        if (userAlbumDao.getByTitle(to) != null) {
            return Result.failure(IllegalArgumentException("Já existe um álbum com esse nome."))
        }
        syncMetadataDao.getAll()
            .filter { it.userAlbumName == from }
            .forEach { row -> syncMetadataDao.updateUserAlbum(row.canonicalPath, to) }
        userAlbumDao.upsert(entity.copy(title = to))
        return Result.success(Unit)
    }

    /** Remove álbuns personalizados; as fotos permanecem (voltam à pasta original na galeria). */
    suspend fun deleteUserAlbums(titles: List<String>): Result<Int> {
        if (titles.isEmpty()) return Result.success(0)
        var removed = 0
        titles.distinct().forEach { rawTitle ->
            val title = rawTitle.trim()
            if (title.isBlank()) return@forEach
            val entity = userAlbumDao.getByTitle(title) ?: return@forEach
            syncMetadataDao.getAll()
                .filter { it.userAlbumName == title }
                .forEach { row -> syncMetadataDao.updateUserAlbum(row.canonicalPath, null) }
            userAlbumDao.delete(entity.id)
            removed++
        }
        return Result.success(removed)
    }

    suspend fun releaseLocalSpace(canonicalPaths: List<String>): Result<Int> {
        if (canonicalPaths.isEmpty()) return Result.success(0)
        return runCatching {
            if (!canRemoveLocalCopiesWithoutPrompt()) {
                error(localSpaceReleaseFailureMessage())
            }
            val rows = canonicalPaths.mapNotNull { syncMetadataDao.getByCanonicalPath(it) }
            val withoutCloud = rows.filter { it.oneDriveItemId == null }
            if (withoutCloud.isNotEmpty()) {
                error(
                    "Só é possível liberar espaço de itens já no ${cloudServiceName()}. " +
                        "Sincronize antes ou escolha outro item.",
                )
            }
            val healedRows = rows.map { healAndPersistStaleLocalCopyMetadata(it) }
            if (healedRows.none { rowHasReleasableLocalCopy(it) }) {
                error(localSpaceReleaseFailureMessage(noLocalCopyOnDevice = true))
            }
            val freed = releaseLocalSpaceForRows(
                healedRows,
                allowSystemDialog = allowSystemDeleteDialogForLocalRemoval(),
            )
            if (healedRows.isNotEmpty() && freed == 0) {
                error(localSpaceReleaseFailureMessage())
            }
            freed
        }
    }

    /** Chamado pelo [com.onegallery.sync.worker.SyncWorker] — não pelo ciclo de vida da UI. */
    suspend fun runAutoReleaseIfNeeded(): Int {
        if (syncPreferences.syncMode == SyncMode.LOCAL_ONLY) return 0
        if (!syncPreferences.autoFreeLocalSpaceWhenSynced &&
            !syncPreferences.autoFreeLocalSpaceWhenIdle
        ) {
            return 0
        }
        val allowDialog = appForegroundState.isInForeground() &&
            allowSystemDeleteDialogForLocalRemoval()
        var freed = 0
        if (syncPreferences.autoFreeLocalSpaceWhenSynced) {
            freed += autoReleaseSyncedLocalCopies(
                allowSystemDialog = allowDialog,
                scope = AutoReleaseSyncedScope.ALL_ELIGIBLE,
            )
        }
        if (syncPreferences.autoFreeLocalSpaceWhenIdle) {
            freed += autoReleaseIdleLocalCopies(allowSystemDialog = allowDialog)
        }
        if (freed > 0) {
            syncPreferences.extendMediaLibraryWatchSuppression(
                SyncPreferences.MEDIA_LIBRARY_SUPPRESS_AFTER_LOCAL_RELEASE_MS,
            )
        }
        return freed
    }

    /** Registra abertura da foto/vídeo no detalhe (base para dias sem acesso). */
    suspend fun recordLocalMediaAccess(canonicalPath: String) {
        val row = syncMetadataDao.getByCanonicalPath(canonicalPath) ?: return
        val now = System.currentTimeMillis()
        val previous = row.localLastAccessedAtMs
        if (previous != null && now - previous < LOCAL_ACCESS_WRITE_THROTTLE_MS) return
        syncMetadataDao.upsert(row.copy(localLastAccessedAtMs = now))
    }

    private enum class AutoReleaseSyncedScope {
        /** Fim do sync: reforço só nos enviados nesta execução (cada upload já tenta liberar na hora). */
        UPLOADED_THIS_SESSION,
        /** Abertura do app / manutenção: qualquer item já na nuvem com cópia local ainda no aparelho. */
        ALL_ELIGIBLE,
    }

    private suspend fun autoReleaseSyncedLocalCopies(
        allowSystemDialog: Boolean,
        scope: AutoReleaseSyncedScope,
    ): Int {
        if (syncPreferences.syncMode == SyncMode.LOCAL_ONLY) return 0
        val sessionPaths = when (scope) {
            AutoReleaseSyncedScope.UPLOADED_THIS_SESSION -> pathsUploadedThisSync.toSet()
            AutoReleaseSyncedScope.ALL_ELIGIBLE -> null
        }
        if (scope == AutoReleaseSyncedScope.UPLOADED_THIS_SESSION && sessionPaths.isNullOrEmpty()) {
            return 0
        }
        if (scope == AutoReleaseSyncedScope.UPLOADED_THIS_SESSION) {
            awaitGalleryUseBeforeNextSyncFile()
            ensureSyncMayContinue()
        }
        val rows = syncMetadataDao.getAll().filter { row ->
            (sessionPaths == null || row.canonicalPath in sessionPaths) &&
                rowHasReleasableLocalCopy(row) &&
                isEligibleForSyncedAutoRelease(row) &&
                row.pendingDeleteTarget == PendingDeleteTarget.NONE &&
                !row.localReleasedForSpace
        }
        if (rows.isEmpty()) return 0
        return releaseLocalSpaceForRows(rows, allowSystemDialog = allowSystemDialog)
    }

    private fun isEligibleForSyncedAutoRelease(row: SyncMetadataEntity): Boolean {
        if (row.oneDriveItemId.isNullOrBlank()) return false
        return when (row.cloudState) {
            CloudSyncState.SYNCED,
            CloudSyncState.CLOUD_ONLY,
            -> true
            CloudSyncState.PENDING_UPLOAD,
            CloudSyncState.PENDING_DOWNLOAD,
            CloudSyncState.ERROR,
            CloudSyncState.CONFLICT,
            CloudSyncState.LOCAL_ONLY,
            -> false
        }
    }

    private suspend fun autoReleaseIdleLocalCopies(allowSystemDialog: Boolean): Int {
        awaitGalleryUseBeforeNextSyncFile()
        ensureSyncMayContinue()
        if (syncPreferences.syncMode == SyncMode.LOCAL_ONLY) return 0
        val idleDays = syncPreferences.localCopyIdleReleaseDays
        val rows = syncMetadataDao.getAll().filter { row ->
            row.oneDriveItemId != null &&
                row.pendingDeleteTarget == PendingDeleteTarget.NONE &&
                !row.localReleasedForSpace &&
                rowHasReleasableLocalCopy(row) &&
                row.cloudState != CloudSyncState.PENDING_UPLOAD &&
                isLocalCopyIdleBeyondPolicy(row, idleDays)
        }
        if (rows.isEmpty()) return 0
        return releaseLocalSpaceForRows(rows, allowSystemDialog = allowSystemDialog)
    }

    private fun rowHasReleasableLocalCopy(row: SyncMetadataEntity): Boolean {
        if (row.localReleasedForSpace) return false
        if (localOriginalPresent(row)) return true
        return resolveViewableOriginalFile(row) != null
    }

    /**
     * Referência para “por inatividade”: abertura no app; senão captura/alteração local (como no MediaStore).
     * Assim, após reindexar sem [localLastAccessedAtMs], não libera antes do prazo desde a foto.
     */
    private fun baselineMsForIdleRelease(row: SyncMetadataEntity): Long? {
        row.localLastAccessedAtMs?.let { return it }
        row.capturedAtSeconds?.takeIf { it > 0L }?.let { return it * 1000L }
        row.localModifiedAt?.takeIf { it > 0L }?.let { return it * 1000L }
        row.remoteModifiedAt?.takeIf { it > 0L }?.let { return it * 1000L }
        return null
    }

    private fun isLocalCopyIdleBeyondPolicy(row: SyncMetadataEntity, idleDays: Int): Boolean {
        val baseline = baselineMsForIdleRelease(row) ?: return false
        val idleMs = idleDays.toLong() * 24L * 60L * 60L * 1000L
        return System.currentTimeMillis() - baseline >= idleMs
    }

    private fun canRemoveLocalCopiesWithoutPrompt(): Boolean {
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.R ||
            MediaStorageAccess.hasAllFilesAccess(appContext)
    }

    /** Liberar espaço não usa diálogo do Android — só acesso amplo ou remoção silenciosa. */
    private fun allowSystemDeleteDialogForLocalRemoval(): Boolean {
        return canRemoveLocalCopiesWithoutPrompt()
    }

    private fun localSpaceReleaseFailureMessage(noLocalCopyOnDevice: Boolean = false): String {
        if (noLocalCopyOnDevice) {
            return "Não há cópia local deste item — só miniatura ou nuvem. " +
                "Abra a foto para baixar o original, se precisar."
        }
        return if (!canRemoveLocalCopiesWithoutPrompt()) {
            "Para liberar espaço: Ajustes → Remover cópias no aparelho → Conceder " +
                "(acesso a todos os arquivos)."
        } else {
            "Não foi possível remover a cópia local. Tente de novo ou verifique se o arquivo " +
                "ainda está na galeria do aparelho."
        }
    }

    private suspend fun releaseLocalSpaceForRows(
        rows: List<SyncMetadataEntity>,
        allowSystemDialog: Boolean,
    ): Int {
        if (rows.isEmpty()) return 0
        val preparedRows = rows.map { healAndPersistStaleLocalCopyMetadata(it) }
        val priorReleasedFlag = preparedRows.associate { it.canonicalPath to it.localReleasedForSpace }
        preparedRows.forEach { row ->
            ensureThumbnailCached(row.canonicalPath).getOrNull()
            markLocalSpaceReleasePending(row)
        }

        val pairs = preparedRows.mapNotNull { row -> localContentUri(row)?.let { uri -> uri to row } }
        val uriToRow = pairs.associate { it.first to it.second }
        val uris = uriToRow.keys.toList()

        var deleted = mediaDeleteRequestRouter.deleteSilent(appContext, uris)
        var pending = uris.filter { it !in deleted }
        if (pending.isNotEmpty()) {
            deleted = deleted + mediaDeleteRequestRouter.deleteWithAllFilesAccessIfGranted(
                appContext,
                pending,
            )
            pending = uris.filter { it !in deleted }
        }
        if (pending.isNotEmpty() && allowSystemDialog) {
            when (val outcome = mediaDeleteRequestRouter.requestDelete(appContext, pending)) {
                is MediaDeleteResult.Success, MediaDeleteResult.NothingToDelete -> {
                    deleted = deleted + mediaDeleteRequestRouter.deleteSilent(appContext, pending)
                }
                MediaDeleteResult.UserDenied -> Unit
                is MediaDeleteResult.Failed -> Unit
            }
        }

        var freed = 0
        val freedPaths = mutableSetOf<String>()
        for ((uri, row) in uriToRow) {
            if (uri !in deleted) continue
            finalizeLocalSpaceReleased(row)
            freedPaths.add(row.canonicalPath)
            freed++
        }
        val handled = uriToRow.values.map { it.canonicalPath }.toSet()
        for (row in preparedRows) {
            if (row.canonicalPath in handled) continue
            if (row.localContentUri != null || row.localMediaId != null) continue
            if (resolveViewableOriginalFile(row) == null) continue
            finalizeLocalSpaceReleased(row)
            freedPaths.add(row.canonicalPath)
            freed++
        }
        for (path in preparedRows.map { it.canonicalPath }) {
            if (path in freedPaths) continue
            val current = syncMetadataDao.getByCanonicalPath(path) ?: continue
            syncMetadataDao.upsert(
                current.copy(localReleasedForSpace = priorReleasedFlag[path] ?: false),
            )
        }
        return freed
    }

    /** Antes de apagar no MediaStore: evita que o sync interprete como exclusão na nuvem. */
    private suspend fun markLocalSpaceReleasePending(row: SyncMetadataEntity) {
        syncMetadataDao.upsert(row.copy(localReleasedForSpace = true))
    }

    private suspend fun finalizeLocalSpaceReleased(row: SyncMetadataEntity) {
        val path = row.canonicalPath
        mediaCacheRepository.deleteOriginalOnly(path)
        ensureThumbnailCached(path).getOrNull()
        syncMetadataDao.upsert(
            row.copy(
                localMediaId = null,
                localContentUri = null,
                cachedFilePath = null,
                pendingDeleteTarget = PendingDeleteTarget.NONE,
                cloudState = CloudSyncState.CLOUD_ONLY,
                localReleasedForSpace = true,
                lastError = null,
            ),
        )
    }

    private suspend fun upsertMetadataRows(rows: List<SyncMetadataEntity>) {
        val kept = if (userDeletedPaths.isEmpty()) {
            rows
        } else {
            rows.filter { it.canonicalPath !in userDeletedPaths }
        }
        if (kept.isEmpty()) return
        syncMetadataDao.upsertAll(kept)
    }

    suspend fun deleteItemsImmediately(
        canonicalPaths: List<String>,
        target: PendingDeleteTarget = PendingDeleteTarget.BOTH,
    ): Result<Int> {
        if (canonicalPaths.isEmpty()) return Result.success(0)
        canonicalPaths.forEach { userDeletedPaths.add(it) }
        return runCatching {
            val rows = canonicalPaths.mapNotNull { syncMetadataDao.getByCanonicalPath(it) }
            for (row in rows) {
                if (row.pendingDeleteTarget != target) {
                    syncMetadataDao.upsert(row.copy(pendingDeleteTarget = target))
                }
            }
            if (rows.isNotEmpty()) {
                notifyGalleryDisplayRefresh()
            }
            val needsLocalDelete = target == PendingDeleteTarget.LOCAL || target == PendingDeleteTarget.BOTH

            var localSkipped = false
            if (needsLocalDelete) {
                when (val outcome = deleteLocalMediaForRows(rows)) {
                    MediaDeleteResult.Success, MediaDeleteResult.NothingToDelete -> Unit
                    MediaDeleteResult.UserDenied -> {
                        undoUserDelete(canonicalPaths)
                        throw DeleteCancelledException(
                            "Exclusão cancelada. Em Ajustes, ative “Excluir sem confirmar toda vez” " +
                                "ou confirme no diálogo do Android.",
                        )
                    }
                    is MediaDeleteResult.Failed -> {
                        if (target == PendingDeleteTarget.BOTH) {
                            localSkipped = true
                        } else {
                            undoUserDelete(canonicalPaths)
                            throw DeleteCancelledException(
                                "Não foi possível excluir no aparelho. Em Ajustes, conceda " +
                                    "“Excluir sem confirmar toda vez” ou aceite o diálogo do Android.",
                            )
                        }
                    }
                }
            }

            var deleted = 0
            for (path in canonicalPaths) {
                val row = syncMetadataDao.getByCanonicalPath(path) ?: continue
                queueConfirmedRemoteDelete(
                    row = row,
                    target = target,
                    localAlreadyRemoved = needsLocalDelete && !localSkipped,
                )
                deleted++
            }
            if (localSkipped) {
                error(
                    "Sumiu da galeria, mas a cópia no aparelho ainda está lá. " +
                        "Confirme a exclusão no diálogo do Android ou apague na galeria Samsung.",
                )
            }
            deleted
        }
    }

    /**
     * A galeria já escondeu o item. A nuvem sai numa fila à parte: se falhar,
     * [userDeleteRestored] devolve o caminho para a grade.
     */
    private suspend fun queueConfirmedRemoteDelete(
        row: SyncMetadataEntity,
        target: PendingDeleteTarget,
        localAlreadyRemoved: Boolean,
    ) {
        val remoteId = row.oneDriveItemId
        val needsRemote = target == PendingDeleteTarget.REMOTE || target == PendingDeleteTarget.BOTH
        if (!needsRemote || remoteId.isNullOrBlank()) {
            finishDeleteWithoutRemote(row, target, localAlreadyRemoved)
            return
        }
        val queuedTarget = if (localAlreadyRemoved && target == PendingDeleteTarget.BOTH) {
            PendingDeleteTarget.REMOTE
        } else {
            target
        }
        syncMetadataDao.upsert(
            row.copy(
                localMediaId = if (localAlreadyRemoved) null else row.localMediaId,
                localContentUri = if (localAlreadyRemoved) null else row.localContentUri,
                pendingDeleteTarget = queuedTarget,
                cloudState = if (localAlreadyRemoved) CloudSyncState.CLOUD_ONLY else row.cloudState,
                lastError = null,
            ),
        )
        if (backgroundScope == null) {
            completeQueuedRemoteDelete(row.canonicalPath)
            return
        }
        ensureRemoteDeleteWorker()
        remoteDeleteQueue.trySend(row.canonicalPath)
    }

    private fun ensureRemoteDeleteWorker() {
        val scope = backgroundScope ?: return
        if (!remoteDeleteWorkerStarted.compareAndSet(false, true)) return
        scope.launch(Dispatchers.IO) {
            for (path in remoteDeleteQueue) {
                runCatching { completeQueuedRemoteDelete(path) }
            }
        }
    }

    private suspend fun completeQueuedRemoteDelete(path: String) {
        val row = syncMetadataDao.getByCanonicalPath(path) ?: run {
            userDeletedPaths.remove(path)
            return
        }
        if (row.pendingDeleteTarget == PendingDeleteTarget.NONE) {
            userDeletedPaths.remove(path)
            return
        }
        val remoteId = row.oneDriveItemId
        if (remoteId.isNullOrBlank()) {
            finishDeleteWithoutRemote(
                row,
                row.pendingDeleteTarget,
                localAlreadyRemoved = row.localMediaId == null && row.localContentUri.isNullOrBlank(),
            )
            return
        }
        val remote = deleteRemoteFile(remoteId)
        if (remote.isFailure && !remoteDeleteAlreadyGone(remote.exceptionOrNull())) {
            restoreGalleryAfterRemoteDeleteFailure(row, remote.exceptionOrNull()?.message)
            return
        }
        val keepLocal = row.localMediaId != null || !row.localContentUri.isNullOrBlank()
        if (keepLocal) {
            syncMetadataDao.upsert(
                row.copy(
                    oneDriveItemId = null,
                    pendingDeleteTarget = PendingDeleteTarget.LOCAL,
                    cloudState = CloudSyncState.LOCAL_ONLY,
                    lastError = "Cópia local ainda no aparelho.",
                ),
            )
        } else {
            mediaCacheRepository.deleteCached(path)
            syncMetadataDao.deleteByCanonicalPath(path)
        }
        userDeletedPaths.remove(path)
        notifyGalleryDisplayRefresh()
    }

    private suspend fun finishDeleteWithoutRemote(
        row: SyncMetadataEntity,
        target: PendingDeleteTarget,
        localAlreadyRemoved: Boolean,
    ) {
        executeDeleteTarget(
            row,
            target,
            skipLocalMediaStoreDelete = localAlreadyRemoved || target == PendingDeleteTarget.REMOTE,
        )
        userDeletedPaths.remove(row.canonicalPath)
        notifyGalleryDisplayRefresh()
    }

    private suspend fun restoreGalleryAfterRemoteDeleteFailure(
        row: SyncMetadataEntity,
        reason: String?,
    ) {
        val stillLocal = row.localMediaId != null || !row.localContentUri.isNullOrBlank()
        syncMetadataDao.upsert(
            row.copy(
                pendingDeleteTarget = PendingDeleteTarget.NONE,
                cloudState = if (stillLocal) row.cloudState else CloudSyncState.CLOUD_ONLY,
                lastError = reason?.take(180) ?: "Não foi possível excluir no ${cloudServiceName()}.",
            ),
        )
        userDeletedPaths.remove(row.canonicalPath)
        _userDeleteRestored.tryEmit(listOf(row.canonicalPath))
        notifyGalleryDisplayRefresh()
    }

    private fun remoteDeleteAlreadyGone(error: Throwable?): Boolean {
        val message = error?.message?.lowercase().orEmpty()
        return message.contains("404") ||
            message.contains("itemnotfound") ||
            message.contains("not found")
    }

    private suspend fun undoUserDelete(canonicalPaths: List<String>) {
        canonicalPaths.forEach { userDeletedPaths.remove(it) }
        for (path in canonicalPaths) {
            val current = syncMetadataDao.getByCanonicalPath(path) ?: continue
            if (current.pendingDeleteTarget == PendingDeleteTarget.NONE) continue
            syncMetadataDao.upsert(
                current.copy(pendingDeleteTarget = PendingDeleteTarget.NONE, lastError = null),
            )
        }
    }

    private suspend fun deleteLocalMediaForRows(rows: List<SyncMetadataEntity>): MediaDeleteResult {
        if (MediaStorageAccess.hasAllFilesAccess(appContext)) {
            deleteLocalFilesWithAllFilesAccess(rows)
        }
        val uris = rows.mapNotNull { row -> localContentUri(row) }
        if (uris.isEmpty()) return MediaDeleteResult.NothingToDelete
        return mediaDeleteRequestRouter.requestDelete(appContext, uris)
    }

    private fun deleteLocalFilesWithAllFilesAccess(rows: List<SyncMetadataEntity>) {
        rows.forEach { row ->
            val rel = row.localGalleryRelativePath?.trim('/')?.takeIf { it.isNotEmpty() }
                ?: row.localMediaId?.let { localMediaRepository.findById(it)?.relativePath?.trim('/') }
                ?: return@forEach
            val file = android.os.Environment.getExternalStorageDirectory()
                .resolve("$rel/${row.displayName}")
            runCatching {
                if (file.isFile) file.delete()
            }
        }
    }

    private suspend fun deleteLocalMediaStoreCopy(row: SyncMetadataEntity): Result<Unit> {
        return when (deleteLocalMediaForRows(listOf(row))) {
            MediaDeleteResult.Success, MediaDeleteResult.NothingToDelete -> Result.success(Unit)
            MediaDeleteResult.UserDenied -> Result.failure(
                SecurityException("Confirme a exclusão no diálogo do Android."),
            )
            is MediaDeleteResult.Failed -> Result.failure(
                SecurityException("Não foi possível excluir esta mídia no aparelho."),
            )
        }
    }

    private fun localContentUri(row: SyncMetadataEntity): Uri? =
        galleryThumbnailService.localContentUri(row)

    private suspend fun uploadLocalRow(row: SyncMetadataEntity): Int {
        if (row.canonicalPath in userDeletedPaths) return 0
        var temp: File? = null
        try {
            ensureSyncMayContinue()
            upsertActiveSyncItem(
                ActiveSyncItem(
                    canonicalPath = row.canonicalPath,
                    displayName = row.displayName,
                    operationLabel = "Enviando para ${cloudServiceName()}…",
                    showTransferProgress = true,
                ),
                force = true,
            )
            val localId = row.localMediaId ?: run {
                syncMetadataDao.upsert(
                    row.copy(
                        cloudState = CloudSyncState.ERROR,
                        lastError = "Sem referência local para envio.",
                    ),
                )
                return 0
            }
            val item = indexPassLocalItemsById[localId]
                ?: localMediaRepository.findById(localId)
                ?: run {
                    syncMetadataDao.upsert(
                        row.copy(
                            cloudState = CloudSyncState.ERROR,
                            lastError = "Arquivo local não encontrado no aparelho.",
                        ),
                    )
                    return 0
                }
            temp = localMediaRepository.materializeToTempFile(item) ?: run {
                syncMetadataDao.upsert(
                    row.copy(
                        lastError = "Não foi possível ler o arquivo local.",
                        cloudState = CloudSyncState.ERROR,
                    ),
                )
                return 0
            }
            val prepared = rowWithGps(row, temp, probeCloud = false)
            return withTimeout(UPLOAD_SINGLE_FILE_TIMEOUT_MS) {
                runCatching {
                    val localHash = localContentHash(temp!!)
                    val localSize = temp!!.length()
                    var remoteId = row.oneDriveItemId
                    var remoteHash = row.remoteQuickXorHash
                    var remoteSize = row.remoteSizeBytes
                    var remoteModified = row.remoteModifiedAt
                    var uploadedBytes = false
                    if (usesCloudApi()) {
                        val existingRemote = if (usesDropbox()) {
                            dropboxRepository.lookupRemoteFile(row.canonicalPath).getOrNull()
                        } else {
                            oneDriveRepository
                                .lookupRemoteFileAtCanonicalPath(row.canonicalPath)
                                .getOrNull()
                        }
                        if (existingRemote != null &&
                            ContentFingerprint.matchesRemote(localHash, localSize, existingRemote)
                        ) {
                            remoteId = existingRemote.itemId
                            remoteHash = existingRemote.quickXorHash ?: remoteHash
                            remoteSize = existingRemote.sizeBytes ?: remoteSize
                            remoteModified = existingRemote.modifiedAtEpoch ?: remoteModified
                        } else {
                            remoteId = uploadLocalFile(
                                canonicalPath = row.canonicalPath,
                                sourceFile = temp!!,
                                mimeType = item.mimeType,
                                displayName = row.displayName,
                                operationLabel = "Enviando para ${cloudServiceName()}…",
                            ).getOrThrow()
                            uploadedBytes = true
                        }
                    } else {
                        remoteId = uploadLocalFile(
                            canonicalPath = row.canonicalPath,
                            sourceFile = temp!!,
                            mimeType = item.mimeType,
                            displayName = row.displayName,
                            operationLabel = "Enviando para ${cloudServiceName()}…",
                        ).getOrThrow()
                        uploadedBytes = true
                    }
                    val synced = prepared.copy(
                        oneDriveItemId = remoteId,
                        localQuickXorHash = localHash,
                        localSizeBytes = localSize,
                        remoteQuickXorHash = remoteHash,
                        remoteSizeBytes = remoteSize,
                        remoteModifiedAt = if (uploadedBytes) {
                            System.currentTimeMillis() / 1000
                        } else {
                            remoteModified
                        },
                        cloudState = CloudSyncState.SYNCED,
                        lastError = null,
                    )
                    syncMetadataDao.upsert(synced)
                    pathsUploadedThisSync.add(row.canonicalPath)
                    schedulePostUploadThumbnailRefresh(synced.canonicalPath)
                    if (syncPreferences.autoFreeLocalSpaceWhenSynced) {
                        releaseLocalSpaceForRows(
                            listOf(synced),
                            allowSystemDialog = appForegroundState.isInForeground(),
                        )
                    }
                    1
                }.getOrElse { error ->
                    when (error) {
                        is TimeoutCancellationException ->
                            syncMetadataDao.upsert(
                                prepared.copy(
                                    cloudState = CloudSyncState.ERROR,
                                    lastError = "Envio expirou (tempo máximo por arquivo).",
                                ),
                            )
                        else -> {
                            propagateCancellation(error)
                            com.onegallery.sync.debug.DebugCrashLog.record(
                                "envio ${row.displayName}",
                                error,
                            )
                            syncMetadataDao.upsert(
                                prepared.copy(cloudState = CloudSyncState.ERROR, lastError = error.message),
                            )
                        }
                    }
                    0
                }
            }
        } finally {
            temp?.delete()
            removeActiveSyncItem(row.canonicalPath)
            removeFromRunQueue(row.canonicalPath)
        }
    }

    /** Miniatura da nuvem após upload — fora da fila de envio (3 paralelos). */
    private fun schedulePostUploadThumbnailRefresh(canonicalPath: String) {
        val scope = backgroundScope ?: return
        scope.launch(Dispatchers.IO) {
            val row = syncMetadataDao.getByCanonicalPath(canonicalPath)
            val isVideo = row != null && GalleryMapper.isVideoFileName(row.displayName)
            val attempts = if (isVideo) POST_UPLOAD_VIDEO_THUMB_ATTEMPTS else 1
            repeat(attempts) { attempt ->
                if (attempt > 0) delay(POST_UPLOAD_VIDEO_THUMB_RETRY_DELAY_MS * attempt)
                val hit = runCatching {
                    withTimeout(POST_UPLOAD_THUMB_REFRESH_TIMEOUT_MS) {
                        ensureThumbnailCached(
                            canonicalPath,
                            preferCloudFirst = true,
                        ).getOrNull()
                    }
                }.getOrNull()
                if (hit != null && mediaCacheRepository.isDisplayableGalleryThumbFile(hit)) {
                    notifyGalleryDisplayRefresh()
                    return@launch
                }
            }
        }
    }

    /** Exclusões já confirmadas que ainda estão na fila. Miniaturas seguem em segundo plano. */
    private suspend fun drainConfirmedDeletesFromRunQueue() {
        val snapshot = _state.value.runQueue
        if (snapshot.isEmpty()) return
        for (displayRow in snapshot) {
            val path = displayRow.canonicalPath
            val row = syncMetadataDao.getByCanonicalPath(path) ?: continue
            if (row.pendingDeleteTarget == PendingDeleteTarget.NONE) continue
            deleteItemsImmediately(listOf(path), row.pendingDeleteTarget)
            removeFromRunQueue(path)
        }
    }

    /**
     * Fecha o sincronismo assim que envio, download e índice terminam.
     * A contagem das miniaturas e o restante do cache seguem em segundo plano.
     */
    private suspend fun finishBidirectionalSyncAndRelease(coreSyncMessage: String) {
        drainConfirmedDeletesFromRunQueue()
        flushLegacyPendingDeletes()
        healStalePendingDownloads()
        healAllStaleLocalCopyMetadata()
        indexPassLocalItemsById = emptyMap()
        val pendingCount = syncMetadataDao.countPendingOperations()
        val transferPending = syncMetadataDao.countPendingUploadOperations() +
            syncMetadataDao.countPendingDownloadOperations()
        markBidirectionalSyncCompleted()
        syncPreferences.cachedPendingTransferCount = transferPending
        endGroupedSyncProcess()
        _state.value = _state.value.copy(
            isRunning = false,
            syncStartPending = false,
            groupedSyncProcess = false,
            activeItems = emptyList(),
            runQueue = emptyList(),
            pendingOperations = pendingCount,
            progressPhase = SyncProgressPhase.IDLE,
            activityHeadline = "",
            activityDetail = "",
            syncProgressPercent = null,
            operationProgressPercent = null,
            lastMessage = coreSyncMessage,
        )
        releaseForegroundIfIdle()
        scheduleThumbnailStatsRefresh(
            debounceMs = if (appForegroundState.isInForeground()) 30_000L else 0L,
        )
        scheduleBackgroundThumbnailPrefetchIfNeeded()
        if (syncPreferences.cachedPendingTransferCount > 0) {
            BackgroundSyncScheduler.enqueueDeferredAutoSync(appContext, syncPreferences)
        }
    }


    private fun rowCanBuildThumbnail(row: SyncMetadataEntity): Boolean =
        galleryThumbnailService.canBuildThumbnail(row)

    private fun rowHasGalleryThumbnail(row: SyncMetadataEntity): Boolean =
        galleryThumbnailService.rowHasGalleryThumbnail(row)

    private fun rowNeedsThumbnailPrefetch(row: SyncMetadataEntity): Boolean =
        galleryThumbnailService.needsThumbnailPrefetch(row)

    /**
     * A validação da nuvem só começa depois disto.
     * Arquivo do aparelho que ainda está sem miniatura volta para a mesma passagem local.
     */
    private suspend fun finishMissingLocalThumbnailsBeforeCloud() {
        val missing = ArrayList<SyncMetadataEntity>()
        syncMetadataDao.forEachPage { page ->
            page.filterTo(missing) { row ->
                hasLocalThumbnailSource(row) &&
                    rowCanBuildThumbnail(row) &&
                    rowNeedsThumbnailPrefetch(row)
            }
        }
        if (missing.isEmpty()) return
        val publishQueue = shouldPublishSyncActivityUi()
        if (publishQueue) {
            publishProcessingQueue(
                missing.map { row ->
                    SyncQueueDisplayRow(
                        canonicalPath = row.canonicalPath,
                        displayName = row.displayName,
                        statusLabel = "No aparelho…",
                    )
                },
                missing.size,
            )
        }
        val finished = AtomicInteger(0)
        try {
            setSyncProgress(
                SyncProgressPhase.INDEXING_LOCAL,
                "Indexando arquivos do aparelho…",
                "0/${missing.size} miniaturas do aparelho.",
                alsoUpdateLastMessage = false,
                done = 0,
                total = missing.size,
            )
            withContext(Dispatchers.IO) {
                supervisorScope {
                    missing.map { row ->
                        async {
                            awaitGalleryUseBeforeNextSyncFile()
                            ThumbnailPace.withPermit {
                                ensureNotCancelled()
                                coroutineContext.ensureActive()
                                try {
                                    generateLocalThumbnailForItem(row.canonicalPath)
                                    scheduleGalleryDisplayRefreshCoalesced()
                                } finally {
                                    val done = finished.incrementAndGet()
                                    if (done == 1 || done % 8 == 0 || done == missing.size) {
                                        setSyncProgress(
                                            SyncProgressPhase.INDEXING_LOCAL,
                                            "Indexando arquivos do aparelho…",
                                            "$done/${missing.size} miniaturas do aparelho.",
                                            alsoUpdateLastMessage = false,
                                            done = done,
                                            total = missing.size,
                                        )
                                    }
                                    if (publishQueue) {
                                        removeActiveSyncItem(row.canonicalPath)
                                        removeFromRunQueue(row.canonicalPath)
                                    }
                                }
                            }
                        }
                    }.awaitAll()
                }
            }
        } finally {
            if (publishQueue) clearRunQueueAndActiveTransfers()
        }
    }

    /**
     * Miniatura da nuvem que ainda falta depois da indexação.
     * Fica no mesmo passo **Indexando arquivos da nuvem…**, antes de Finalizando.
     */
    private suspend fun finishMissingCloudThumbnailsDuringCloudIndex() {
        val missing = ArrayList<SyncMetadataEntity>()
        syncMetadataDao.forEachPage { page ->
            page.filterTo(missing) { row ->
                row.localMediaId == null &&
                    !row.oneDriveItemId.isNullOrBlank() &&
                    row.cloudState == CloudSyncState.CLOUD_ONLY &&
                    row.canonicalPath !in userDeletedPaths &&
                    rowCanBuildThumbnail(row) &&
                    rowNeedsThumbnailPrefetch(row)
            }
        }
        if (missing.isEmpty()) return
        val publishQueue = shouldPublishSyncActivityUi()
        if (publishQueue) {
            publishProcessingQueue(
                missing.map { row ->
                    SyncQueueDisplayRow(
                        canonicalPath = row.canonicalPath,
                        displayName = row.displayName,
                        statusLabel = "Na nuvem…",
                    )
                },
                missing.size,
            )
        }
        val finished = AtomicInteger(0)
        try {
            setSyncProgress(
                SyncProgressPhase.REGISTERING_CLOUD_ONLY,
                "Indexando arquivos da nuvem…",
                "0/${missing.size} miniaturas da nuvem.",
                alsoUpdateLastMessage = false,
                done = 0,
                total = missing.size,
            )
            withContext(Dispatchers.IO) {
                supervisorScope {
                    missing.map { row ->
                        async {
                            awaitGalleryUseBeforeNextSyncFile()
                            ThumbnailPace.withPermit(ThumbnailPace.stageCap(PARALLEL_CLOUD_ONLY_REGISTER)) {
                                ensureNotCancelled()
                                coroutineContext.ensureActive()
                                try {
                                    generateCloudThumbnailForItem(row.canonicalPath)
                                    scheduleGalleryDisplayRefreshCoalesced()
                                } finally {
                                    val done = finished.incrementAndGet()
                                    if (done == 1 || done % 8 == 0 || done == missing.size) {
                                        setSyncProgress(
                                            SyncProgressPhase.REGISTERING_CLOUD_ONLY,
                                            "Indexando arquivos da nuvem…",
                                            "$done/${missing.size} miniaturas da nuvem.",
                                            alsoUpdateLastMessage = false,
                                            done = done,
                                            total = missing.size,
                                        )
                                    }
                                    if (publishQueue) {
                                        removeActiveSyncItem(row.canonicalPath)
                                        removeFromRunQueue(row.canonicalPath)
                                    }
                                }
                            }
                        }
                    }.awaitAll()
                }
            }
        } finally {
            if (publishQueue) clearRunQueueAndActiveTransfers()
        }
    }

    /** Miniatura deste arquivo local, com uma nova tentativa antes de liberar o item. */
    private suspend fun generateLocalThumbnailForItem(canonical: String) {
        generateThumbnailsAlongsideIndex(
            paths = listOf(canonical),
            localSourcesOnly = true,
            cloudSourcesOnly = false,
        )
        val row = syncMetadataDao.getByCanonicalPath(canonical) ?: return
        if (!rowNeedsThumbnailPrefetch(row) || !hasLocalThumbnailSource(row)) return
        generateThumbnailsAlongsideIndex(
            paths = listOf(canonical),
            localSourcesOnly = true,
            cloudSourcesOnly = false,
        )
    }

    /** Miniatura deste item só na nuvem, com uma nova tentativa antes de liberar o item. */
    private suspend fun generateCloudThumbnailForItem(canonical: String) {
        generateThumbnailsAlongsideIndex(
            paths = listOf(canonical),
            localSourcesOnly = false,
            cloudSourcesOnly = true,
        )
        val row = syncMetadataDao.getByCanonicalPath(canonical) ?: return
        if (!rowNeedsThumbnailPrefetch(row) || row.oneDriveItemId.isNullOrBlank()) return
        generateThumbnailsAlongsideIndex(
            paths = listOf(canonical),
            localSourcesOnly = false,
            cloudSourcesOnly = true,
        )
    }

    /** Gera a miniatura no mesmo passo em que o item entra no índice. */
    private suspend fun generateThumbnailsAlongsideIndex(
        paths: List<String>,
        localSourcesOnly: Boolean,
        cloudSourcesOnly: Boolean,
    ) {
        if (paths.isEmpty()) return
        val rows = paths.mapNotNull { path -> syncMetadataDao.getByCanonicalPath(path) }
            .filter { row ->
                rowNeedsThumbnailPrefetch(row) &&
                    rowCanBuildThumbnail(row) &&
                    when {
                        localSourcesOnly -> hasLocalThumbnailSource(row)
                        cloudSourcesOnly -> !row.oneDriveItemId.isNullOrBlank()
                        else -> true
                    }
            }
        if (rows.isEmpty()) return
        supervisorScope {
            rows.map { row ->
                async {
                    awaitGalleryUseBeforeNextSyncFile()
                    ThumbnailPace.withPermit {
                        ensureNotCancelled()
                        coroutineContext.ensureActive()
                        if (shouldPublishSyncActivityUi()) {
                            markSyncProcessingItem(
                                row,
                                when {
                                    localSourcesOnly -> "No aparelho…"
                                    cloudSourcesOnly -> "Na nuvem…"
                                    else -> "Gerando miniatura…"
                                },
                            )
                        }
                        try {
                            val video = GalleryMapper.isVideoFileName(row.displayName)
                            val timeoutMs = when {
                                cloudSourcesOnly && video -> THUMB_PREFETCH_VIDEO_TIMEOUT_MS
                                localSourcesOnly && video -> THUMB_PREFETCH_LOCAL_VIDEO_TIMEOUT_MS
                                else -> THUMB_PREFETCH_ITEM_TIMEOUT_MS
                            }
                            withTimeout(timeoutMs) {
                                ensureThumbnailCached(
                                    row.canonicalPath,
                                    localSourcesOnly = localSourcesOnly,
                                    cloudSourcesOnly = cloudSourcesOnly,
                                )
                            }
                        } catch (_: TimeoutCancellationException) {
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (_: Throwable) {
                        } finally {
                            removeActiveSyncItem(row.canonicalPath)
                        }
                    }
                }
            }.awaitAll()
        }
        scheduleGalleryDisplayRefreshCoalesced()
    }

    private suspend fun materializeNonVisualThumbnails() {
        thumbnailSyncPipeline.materializeNonVisualThumbnails()
    }

    private suspend fun warmLocalItemsForThumbnailPass() {
        if (indexPassLocalItemsById.isNotEmpty()) return
        indexPassLocalItemsById = localMediaRepository.loadLocalGallerySnapshot().associateBy { it.id }
    }

    /** Garante vídeos/fotos do MediaStore no Room — senão não entram na fila de miniaturas. */
    private suspend fun ensureAllLocalMediaPresentInIndex() {
        warmLocalItemsForThumbnailPass()
        val items = indexPassLocalItemsById.values.toList()
        if (items.isEmpty()) return
        applyLocalIndexPass(items, lightMetadataOnly = true)
    }

    private suspend fun allPendingThumbnailEntitiesForUi(): List<SyncMetadataEntity> =
        galleryThumbnailIndex.allPendingEntitiesForUi()

    /** Reconstrói a fila a partir do índice (início de leva / recuperação). */
    private suspend fun publishFullPendingThumbnailQueueToUi(): Int {
        return refreshThumbnailRunQueueUi(ThumbnailRunQueueUiMode.FULL)
    }

    /** Remove da lista só o que já tem miniatura — sem repor itens no final. */
    private suspend fun trimThumbnailRunQueueUi(): Int {
        flushRunQueueRemovals()
        return refreshThumbnailRunQueueUi(ThumbnailRunQueueUiMode.TRIM)
    }

    /** Coloca a leva atual no topo da fila (abaixo dos downloads ativos na UI). */
    private suspend fun publishThumbnailBatchAtFront(batch: List<SyncMetadataEntity>): Int {
        return refreshThumbnailRunQueueUi(ThumbnailRunQueueUiMode.BATCH_AT_FRONT, batch)
    }

    private enum class ThumbnailRunQueueUiMode { FULL, TRIM, BATCH_AT_FRONT }

    private suspend fun refreshThumbnailRunQueueUi(
        mode: ThumbnailRunQueueUiMode,
        batch: List<SyncMetadataEntity> = emptyList(),
    ): Int {
        if (!shouldPublishSyncActivityUi()) return galleryThumbnailIndex.countMissing()
        if (mode == ThumbnailRunQueueUiMode.BATCH_AT_FRONT) {
            val total = galleryThumbnailIndex.countMissing()
            setRunQueueFromEntities(batch.take(GalleryThumbnailIndex.THUMB_RUN_QUEUE_UI_CAP), thumbnailQueue = true)
            publishRunQueueGlobalPending(total)
            return total
        }
        val allPending = allPendingThumbnailEntitiesForUi()
        val total = allPending.size
        val cap = GalleryThumbnailIndex.THUMB_RUN_QUEUE_UI_CAP
        val pendingPathSet = allPending.map { it.canonicalPath }.toHashSet()
        val entities = when (mode) {
            ThumbnailRunQueueUiMode.FULL -> allPending.take(cap)
            ThumbnailRunQueueUiMode.TRIM -> {
                val fromQueue = _state.value.runQueue.mapNotNull { row ->
                    syncMetadataDao.getByCanonicalPath(row.canonicalPath)
                }.filter { it.canonicalPath in pendingPathSet }
                if (fromQueue.isNotEmpty()) fromQueue else allPending.take(cap)
            }
            ThumbnailRunQueueUiMode.BATCH_AT_FRONT -> batch.take(cap)
        }
        setRunQueueFromEntities(entities, thumbnailQueue = true)
        publishRunQueueGlobalPending(total)
        return total
    }

    private fun publishRunQueueGlobalPending(total: Int) {
        val applyGlobal = {
            _state.update { it.copy(runQueueGlobalPending = total) }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) applyGlobal() else mainHandler.post(applyGlobal)
    }

    private suspend fun missingThumbnailCountForProgress(): Int {
        return countIndexedMissingThumbnails()
    }

    private suspend fun ensureThumbnailOverallProgress() {
        val remaining = countIndexedMissingThumbnails()
        synchronized(thumbnailOverallLock) {
            if (thumbnailOverallTotal <= 0) {
                thumbnailOverallTotal = remaining
                thumbnailOverallDone.set(0)
                return
            }
            if (remaining > thumbnailOverallTotal) {
                thumbnailOverallTotal = remaining + thumbnailOverallDone.get()
            }
            val doneFromRemaining = (thumbnailOverallTotal - remaining).coerceIn(0, thumbnailOverallTotal)
            thumbnailOverallDone.set(doneFromRemaining)
        }
    }

    private val thumbNotificationProgressCheckpoint = AtomicInteger(0)

    private fun markThumbnailOverallItemDone() {
        val total = thumbnailOverallTotal
        if (total <= 0) {
            thumbnailOverallDone.incrementAndGet()
            return
        }
        val done = thumbnailOverallDone.updateAndGet { current -> (current + 1).coerceAtMost(total) }
        val notifyWork = _state.value.thumbnailWorkActive || _state.value.prefetchingThumbnails
        if (!notifyWork || !foregroundGuard.holdsForeground()) return
        val checkpoint = thumbNotificationProgressCheckpoint.get()
        if (done - checkpoint < THUMB_NOTIFICATION_PERCENT_STEP && done < total) return
        thumbNotificationProgressCheckpoint.set(done)
        setSyncProgress(
            SyncProgressPhase.PREFETCH_THUMBNAILS,
            _state.value.activityHeadline.ifBlank { "Completando miniaturas no cache…" },
            thumbnailOverallProgressDetail(),
            alsoUpdateLastMessage = false,
        )
    }

    private fun clearThumbnailOverallProgress() {
        synchronized(thumbnailOverallLock) {
            thumbnailOverallTotal = 0
            thumbnailOverallDone.set(0)
        }
        thumbNotificationProgressCheckpoint.set(0)
    }

    private fun setThumbnailWorkActive(active: Boolean) {
        _state.update { state ->
            if (state.thumbnailWorkActive == active) state
            else state.copy(thumbnailWorkActive = active)
        }
    }

    private fun thumbnailOverallProgressDetail(): String {
        val total = thumbnailOverallTotal
        if (total <= 0) return "Contando o total de miniaturas…"
        val done = thumbnailOverallDone.get().coerceAtMost(total)
        return ThumbnailPrefetchRunner.thumbnailProgressDetail(done, total)
    }

    private fun holdGroupedForeground() {
        if (!groupedSyncProcess) return
        if (groupedForegroundHeld.compareAndSet(false, true)) {
            foregroundGuard.enter(syncNotificationStatusText())
        }
    }

    private fun releaseGroupedForeground() {
        if (groupedForegroundHeld.compareAndSet(true, false)) {
            foregroundGuard.leave()
        }
    }

    private fun endGroupedSyncProcess() {
        groupedSyncProcess = false
        releaseGroupedForeground()
        _state.update {
            it.copy(
                groupedSyncProcess = false,
                syncProgressPercent = null,
                operationProgressPercent = null,
            )
        }
    }

    private suspend fun buildMissingThumbnailEntities(maxPerRun: Int): List<SyncMetadataEntity> {
        val queueOrder = if (shouldPublishSyncActivityUi() && _state.value.runQueue.isNotEmpty()) {
            _state.value.runQueue.map { it.canonicalPath }
        } else {
            null
        }
        val batch = galleryThumbnailIndex.buildMissingBatch(maxPerRun, queueOrder)
        if (!batteryPausesAutomaticCloud()) return batch
        return batch.filter { row -> hasLocalThumbnailSource(row) }
    }

    private suspend fun hasLocalThumbnailSourcePending(): Boolean {
        var found = false
        syncMetadataDao.forEachPage { page ->
            if (found) return@forEachPage
            found = page.any { row ->
                hasLocalThumbnailSource(row) && rowNeedsThumbnailPrefetch(row)
            }
        }
        return found
    }

    private suspend fun countIndexedMissingThumbnails(): Int =
        galleryThumbnailIndex.countMissing()

    private data class CloudOnlyRegistration(
        val row: SyncMetadataEntity? = null,
        val counted: Boolean = false,
    )

    /** Um arquivo que está no OneDrive e não no aparelho. O GPS fica para a ação de indexar. */
    private suspend fun registerOneCloudOnlyItem(
        path: String,
        remote: RemoteDriveFile,
        existingByPath: Map<String, SyncMetadataEntity>,
    ): CloudOnlyRegistration {
        if (path !in existingByPath) {
            return CloudOnlyRegistration(
                row = SyncMetadataEntity(
                    canonicalPath = path,
                    displayName = remote.name,
                    albumName = AlbumGroupKeys.fromPaths(canonicalPath = path),
                    localMediaId = null,
                    localContentUri = null,
                    oneDriveItemId = remote.itemId,
                    localModifiedAt = null,
                    remoteModifiedAt = remoteEpochSeconds(remote.modifiedAtEpoch),
                    remoteQuickXorHash = remote.quickXorHash,
                    remoteSizeBytes = remote.sizeBytes,
                    cloudState = CloudSyncState.CLOUD_ONLY,
                    cachedFilePath = null,
                    pendingDeleteTarget = PendingDeleteTarget.NONE,
                    lastError = null,
                ),
                counted = true,
            )
        }
        val existing = existingByPath.getValue(path)
        val refreshCloudMeta = existing.localMediaId == null &&
            (
                existing.oneDriveItemId == null ||
                    existing.cloudState == CloudSyncState.LOCAL_ONLY ||
                    existing.cloudState == CloudSyncState.ERROR
                )
        val remoteReplaced = remoteCloudIdentityChanged(existing, remote)
        if (!refreshCloudMeta && !remoteReplaced) {
            return CloudOnlyRegistration()
        }
        val base = existing.copy(
            displayName = remote.name,
            oneDriveItemId = remote.itemId,
            remoteModifiedAt = remoteEpochSeconds(remote.modifiedAtEpoch),
            remoteQuickXorHash = remote.quickXorHash,
            remoteSizeBytes = remote.sizeBytes,
            cloudState = if (existing.localMediaId == null) {
                CloudSyncState.CLOUD_ONLY
            } else {
                existing.cloudState
            },
            lastError = null,
            localCaptureTimeProbed = if (remoteReplaced) false else existing.localCaptureTimeProbed,
            localGpsProbed = if (remoteReplaced) false else existing.localGpsProbed,
            capturedAtSeconds = if (remoteReplaced) null else existing.capturedAtSeconds,
            latitude = if (remoteReplaced) null else existing.latitude,
            longitude = if (remoteReplaced) null else existing.longitude,
            locationLabel = if (remoteReplaced) null else existing.locationLabel,
        )
        return CloudOnlyRegistration(row = base, counted = true)
    }

    /** Grava o item da nuvem, lê a data dele e gera a miniatura antes de liberar a fila. */
    private suspend fun completeCloudOnlyItem(
        path: String,
        remote: RemoteDriveFile,
    ): Boolean {
        val existing = syncMetadataDao.getByCanonicalPath(path)
        val existingByPath = if (existing == null) emptyMap() else mapOf(path to existing)
        val registration = registerOneCloudOnlyItem(path, remote, existingByPath)
        val current = registration.row
            ?: existing
            ?: syncMetadataDao.getByCanonicalPath(path)
        if (current != null) {
            val completed = rowWithCaptureTime(current)
            if (registration.row != null || completed != current) {
                upsertMetadataRows(listOf(completed))
            }
        }
        generateCloudThumbnailForItem(path)
        return registration.counted
    }

    private suspend fun rowWithCaptureTime(row: SyncMetadataEntity): SyncMetadataEntity {
        if ((row.capturedAtSeconds ?: 0L) > 0L) {
            return if (row.localCaptureTimeProbed) row else row.copy(localCaptureTimeProbed = true)
        }
        if (row.localCaptureTimeProbed) return row
        val resolved = try {
            resolveCaptureTimeFromSources(
                uri = localContentUri(row),
                cachedFilePath = row.cachedFilePath,
                oneDriveItemId = row.oneDriveItemId,
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Throwable) {
            null
        }
        return row.copy(
            capturedAtSeconds = resolved?.takeIf { it > 0L } ?: row.capturedAtSeconds,
            localCaptureTimeProbed = true,
        )
    }

    /** GPS local do arquivo que o envio já abriu. A nuvem fica para a ação de indexar GPS. */
    private suspend fun rowWithGps(
        row: SyncMetadataEntity,
        localFile: File? = null,
        probeCloud: Boolean = true,
    ): SyncMetadataEntity {
        if (row.latitude != null && row.longitude != null) {
            return if (row.localGpsProbed) row else row.copy(localGpsProbed = true)
        }
        if (row.localGpsProbed) return row
        if (!rowNeedsGpsBackfill(row) && localFile == null) return row
        val located = try {
            val video = GalleryMapper.isVideoFileName(row.displayName)
            when {
                video -> localContentUri(row)?.let { mediaLocationResolver.resolveStoredCoordinates(it) }
                localFile != null && localFile.isFile ->
                    mediaLocationResolver.resolveFromFile(localFile)
                        ?: if (probeCloud) resolveLocationForBackfill(row) else null
                probeCloud -> resolveLocationForBackfill(row)
                else -> null
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Throwable) {
            null
        } ?: return row.copy(localGpsProbed = true)
        return row.copy(
            locationLabel = located.label,
            latitude = located.latitude,
            longitude = located.longitude,
            localGpsProbed = true,
        )
    }

    private fun rowNeedsGpsBackfill(row: SyncMetadataEntity): Boolean {
        if (row.latitude != null && row.longitude != null) return false
        return row.localMediaId != null ||
            !row.localContentUri.isNullOrBlank() ||
            !row.cachedFilePath.isNullOrBlank() ||
            !row.oneDriveItemId.isNullOrBlank()
    }

    private suspend fun allPendingGpsEntitiesForUi(localOnly: Boolean = false): List<SyncMetadataEntity> {
        return syncMetadataDao.getRowsPendingGpsProbe()
            .filter { row -> !localOnly || rowHasLocalMediaSource(row) }
            .sortedWith(gpsBackfillComparator)
    }

    /** Fila total na tela Sync durante leitura de GPS (como miniaturas). */
    private suspend fun publishFullPendingGpsQueueToUi(localOnly: Boolean = false): Int {
        if (!shouldPublishSyncActivityUi()) return 0
        val rows = allPendingGpsEntitiesForUi(localOnly)
        publishGpsQueueRows(rows)
        return rows.size
    }

    private suspend fun publishGpsQueueRows(rows: List<SyncMetadataEntity>) {
        if (!shouldPublishSyncActivityUi()) return
        val capped = if (rows.size > GPS_RUN_QUEUE_UI_CAP) {
            rows.take(GPS_RUN_QUEUE_UI_CAP)
        } else {
            rows
        }
        setRunQueueFromEntities(capped, gpsQueue = true)
    }

    private fun gpsQueueStatusLabel(row: SyncMetadataEntity): String {
        val hasLocal = row.localMediaId != null ||
            !row.localContentUri.isNullOrBlank() ||
            !row.cachedFilePath.isNullOrBlank()
        return when {
            hasLocal && !row.oneDriveItemId.isNullOrBlank() ->
                "Aguardando GPS (aparelho ou nuvem)…"
            hasLocal -> "Aguardando GPS no aparelho…"
            !row.oneDriveItemId.isNullOrBlank() -> "Aguardando GPS na nuvem…"
            else -> "Aguardando leitura de GPS…"
        }
    }

    private suspend fun countIndexedMissingGps(localOnly: Boolean = false): Int {
        if (!localOnly) return syncMetadataDao.countRowsMissingGps()
        return syncMetadataDao.getRowsMissingGps().count(::rowHasLocalMediaSource)
    }

    /**
     * Corrige [CloudSyncState.PENDING_DOWNLOAD] fantasma (hash na listagem delta incompleto,
     * fingerprint local desatualizado, miniatura já em cache).
     */
    /**
     * Limpa [CloudSyncState.PENDING_UPLOAD] fantasma (já na nuvem, sem arquivo local, etc.)
     * para a UI não ficar presa em “aguardando envio”.
     */
    private suspend fun healStalePendingUploads() {
        val pending = syncMetadataDao.getPendingUploadRows()
        if (pending.isEmpty()) return
        val healed = mutableListOf<SyncMetadataEntity>()
        for (row in pending) {
            awaitGalleryUseBeforeNextSyncFile()
            ensureNotCancelled()
            val remote = indexedRemoteFile(row.canonicalPath)
                ?: resolveRemoteForUploadCandidate(row)
            if (remote != null) {
                if (markSyncedIfContentMatchesRemote(row, remote) != null) {
                    continue
                }
                val work = ensureLocalContentFingerprint(row)
                val effective = ContentFingerprint.remoteWithIndexedFallback(work, remote)
                if (ContentFingerprint.matchesIndexedLocalWithFallback(work, effective)) {
                    healed.add(syncedRowFromRemote(work, effective, CloudSyncState.SYNCED))
                    continue
                }
                val liveHash = computeLiveLocalQuickXorHash(work)
                if (liveHash != null &&
                    ContentFingerprint.matchesRemote(liveHash.first, liveHash.second, effective)
                ) {
                    healed.add(
                        syncedRowFromRemote(
                            work.copy(
                                localQuickXorHash = liveHash.first,
                                localSizeBytes = liveHash.second,
                            ),
                            effective,
                            CloudSyncState.SYNCED,
                        ),
                    )
                    continue
                }
            }
            val localId = row.localMediaId
            if (localId == null) {
                healed.add(
                    row.copy(
                        cloudState = CloudSyncState.ERROR,
                        lastError = "Sem mídia local para enviar.",
                    ),
                )
                continue
            }
            val item = indexPassLocalItemsById[localId]
                ?: localMediaRepository.findById(localId)
            if (item == null) {
                healed.add(
                    row.copy(
                        cloudState = CloudSyncState.ERROR,
                        lastError = "Arquivo local não encontrado no aparelho.",
                    ),
                )
            }
        }
        if (healed.isEmpty()) return
        healed.chunked(ROOM_UPSERT_CHUNK).forEach { chunk ->
            upsertMetadataRows(chunk)
        }
    }

    private suspend fun healStalePendingDownloads() {
        val pending = syncMetadataDao.getPendingDownloadRows()
        if (pending.isEmpty()) return
        val healed = mutableListOf<SyncMetadataEntity>()
        for (row in pending) {
            awaitGalleryUseBeforeNextSyncFile()
            val remote = indexedRemoteFile(row.canonicalPath) ?: remoteFingerprintFromIndexedRow(row)
            val work = ensureLocalContentFingerprint(row)
            if (remote != null) {
                val effective = ContentFingerprint.remoteWithIndexedFallback(work, remote)
                if (ContentFingerprint.matchesIndexedLocalWithFallback(work, effective)) {
                    healed.add(syncedRowFromRemote(work, effective, CloudSyncState.SYNCED))
                    continue
                }
                val liveHash = computeLiveLocalQuickXorHash(work)
                if (liveHash != null &&
                    ContentFingerprint.matchesRemote(liveHash.first, liveHash.second, effective)
                ) {
                    healed.add(
                        syncedRowFromRemote(
                            work.copy(
                                localQuickXorHash = liveHash.first,
                                localSizeBytes = liveHash.second,
                            ),
                            effective,
                            CloudSyncState.SYNCED,
                        ),
                    )
                    continue
                }
            }
            if (mediaCacheRepository.thumbnailIfCached(work.canonicalPath, work.oneDriveItemId) != null) {
                val state = if (localOriginalPresent(work)) {
                    CloudSyncState.SYNCED
                } else {
                    CloudSyncState.CLOUD_ONLY
                }
                if (remote != null) {
                    healed.add(syncedRowFromRemote(work, remote, state))
                } else {
                    healed.add(work.copy(cloudState = state, lastError = null))
                }
            }
        }
        if (healed.isEmpty()) return
        healed.chunked(ROOM_UPSERT_CHUNK).forEach { chunk ->
            upsertMetadataRows(chunk)
        }
    }

    private fun syncedRowFromRemote(
        row: SyncMetadataEntity,
        remote: RemoteDriveFile,
        cloudState: CloudSyncState,
    ): SyncMetadataEntity {
        return row.copy(
            oneDriveItemId = remote.itemId,
            remoteModifiedAt = remoteEpochSeconds(remote.modifiedAtEpoch) ?: row.remoteModifiedAt,
            remoteQuickXorHash = remote.quickXorHash ?: row.remoteQuickXorHash,
            remoteSizeBytes = remote.sizeBytes ?: row.remoteSizeBytes,
            cloudState = cloudState,
            lastError = null,
        )
    }

    private suspend fun computeLiveLocalQuickXorHash(
        row: SyncMetadataEntity,
    ): Pair<String, Long>? {
        val localId = row.localMediaId ?: return null
        val item = indexPassLocalItemsById[localId]
            ?: localMediaRepository.findById(localId)
            ?: return null
        val size = item.sizeBytes
        val hash = withContext(Dispatchers.IO) {
            localMediaRepository.openMediaInputStream(item)?.use { input ->
                localContentHash(input)
            }
        } ?: return null
        return hash to size
    }

    private fun reconcileWithRemote(row: SyncMetadataEntity, remote: RemoteDriveFile): SyncMetadataEntity {
        val localTs = row.localModifiedAt ?: 0L
        val remoteTs = remoteEpochSeconds(remote.modifiedAtEpoch) ?: 0L
        val base = row.copy(
            oneDriveItemId = remote.itemId,
            remoteModifiedAt = remoteEpochSeconds(remote.modifiedAtEpoch),
            remoteQuickXorHash = remote.quickXorHash ?: row.remoteQuickXorHash,
            remoteSizeBytes = remote.sizeBytes ?: row.remoteSizeBytes,
            lastError = null,
        )
        if (row.localMediaId == null) {
            return base.copy(cloudState = CloudSyncState.CLOUD_ONLY)
        }
        if (ContentFingerprint.matchesIndexedLocalWithFallback(row, remote)) {
            return base.copy(cloudState = CloudSyncState.SYNCED)
        }
        val lastKnownRemote = remoteEpochSeconds(row.remoteModifiedAt)
        val remoteChangedSinceSync = lastKnownRemote != null &&
            remoteTs > lastKnownRemote + SYNC_TIMESTAMP_TOLERANCE_SEC
        val localNewerThanCloud = localTs > remoteTs + SYNC_TIMESTAMP_TOLERANCE_SEC
        val remoteNewerThanLocal = remoteTs > localTs + SYNC_TIMESTAMP_TOLERANCE_SEC
        return when {
            localNewerThanCloud -> {
                if (ContentFingerprint.matchesIndexedLocalWithFallback(row, remote)) {
                    base.copy(cloudState = CloudSyncState.SYNCED)
                } else {
                    base.copy(cloudState = CloudSyncState.PENDING_UPLOAD)
                }
            }
            remoteNewerThanLocal || (remoteChangedSinceSync && !localNewerThanCloud) -> {
                if (ContentFingerprint.matchesIndexedLocalWithFallback(row, remote)) {
                    base.copy(cloudState = CloudSyncState.SYNCED)
                } else {
                    // Original completo só sob demanda (abrir mídia) — não manter fila fantasma.
                    base.copy(cloudState = CloudSyncState.SYNCED)
                }
            }
            else -> base.copy(cloudState = CloudSyncState.SYNCED)
        }
    }

    private fun buildRemoteContentIndex(files: List<RemoteDriveFile>): Map<String, RemoteDriveFile> {
        return files.mapNotNull { remote ->
            val hash = remote.quickXorHash?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val size = remote.sizeBytes ?: return@mapNotNull null
            ContentFingerprint.key(hash, size) to remote
        }.toMap()
    }

    private suspend fun ensureLocalContentFingerprint(row: SyncMetadataEntity): SyncMetadataEntity {
        val sizeKnown = row.localSizeBytes
        if (storedLocalHashFitsMode(row.localQuickXorHash) && sizeKnown != null) return row
        val localId = row.localMediaId ?: return row
        val item = indexPassLocalItemsById[localId]
            ?: localMediaRepository.findById(localId)
            ?: return row
        val size = sizeKnown ?: item.sizeBytes
        val hash = withContext(Dispatchers.IO) {
            localMediaRepository.openMediaInputStream(item)?.use { input ->
                localContentHash(input)
            }
        } ?: return row.copy(localSizeBytes = size)
        return row.copy(localQuickXorHash = hash, localSizeBytes = size)
    }

    private suspend fun markSyncedIfContentMatchesRemote(
        row: SyncMetadataEntity,
        remote: RemoteDriveFile,
    ): SyncMetadataEntity? {
        val enriched = ensureLocalContentFingerprint(row)
        val merged = reconcileWithRemote(enriched, remote)
        if (merged.cloudState != CloudSyncState.SYNCED) return null
        syncMetadataDao.upsert(merged)
        return merged
    }

    private suspend fun resolveRemoteForUploadCandidate(
        row: SyncMetadataEntity,
    ): RemoteDriveFile? {
        indexedRemoteFile(row.canonicalPath)?.let { return it }
        if (!usesCloudApi()) return null
        return if (usesDropbox()) {
            dropboxRepository.lookupRemoteFile(row.canonicalPath).getOrNull()
        } else {
            oneDriveRepository.lookupRemoteFileAtCanonicalPath(row.canonicalPath).getOrNull()
        }
    }

    /** Reaplica envios pendentes após o merge principal (ex.: falha de rede na mesma execução). */
    private suspend fun applyPendingUploadRetries(): Int {
        val toUpload = mutableListOf<SyncMetadataEntity>()
        val queued = HashSet<String>()
        for (row in syncMetadataDao.getPendingUploadRows()) {
            awaitGalleryUseBeforeNextSyncFile()
            ensureSyncMayContinue()
            val remote = indexedRemoteFile(row.canonicalPath)
                ?: resolveRemoteForUploadCandidate(row)
            if (remote == null) {
                toUpload.add(row)
                queued.add(row.canonicalPath)
            } else {
                val merged = reconcileWithRemote(row, remote)
                syncMetadataDao.upsert(merged)
                when (merged.cloudState) {
                    CloudSyncState.PENDING_UPLOAD -> {
                        if (markSyncedIfContentMatchesRemote(merged, remote) == null) {
                            toUpload.add(merged)
                            queued.add(merged.canonicalPath)
                        }
                    }
                    else -> Unit
                }
            }
        }
        for (row in syncMetadataDao.getRowsWithLastError()) {
            if (row.canonicalPath in queued) continue
            if (row.pendingDeleteTarget != PendingDeleteTarget.NONE) continue
            if (row.localMediaId == null) continue
            if (!isCloudRateLimitMessage(row.lastError)) continue
            toUpload.add(row.copy(cloudState = CloudSyncState.PENDING_UPLOAD, lastError = null))
        }
        return runParallelUploads(toUpload)
    }

    private fun rateLimitWaitMessage(): String {
        val minutes = syncPreferences.backgroundSyncIntervalMinutes
        return "${GraphRateLimit.MESSAGE} O sync tenta de novo em $minutes min, começando pelo aparelho."
    }

    /** Depois de 5 tentativas com HTTP 429, espera o intervalo e recomeça pelo aparelho. */
    private fun deferCloudRateLimitUntilInterval() {
        syncPreferences.resumeCloudAfterLocalPrep = false
        markBidirectionalSyncCompleted()
        val intervalMs = syncPreferences.backgroundSyncIntervalMinutes * 60_000L
        val alreadyWaitingMs = syncPreferences.millisUntilBackgroundSyncAllowed()
        BackgroundSyncScheduler.enqueueDeferredAutoSync(
            context = appContext,
            prefs = syncPreferences,
            extraDelayMs = (intervalMs - alreadyWaitingMs).coerceAtLeast(0L),
        )
    }

    private fun isCloudRateLimitMessage(message: String?): Boolean {
        return com.onegallery.sync.data.dropbox.DropboxApiError.isRateLimitMessage(message) ||
            GraphRateLimit.isRateLimitMessage(message)
    }

    private suspend fun rewriteDropboxRateLimitErrors() {
        syncMetadataDao.getRowsWithLastError().forEach { row ->
            val message = row.lastError ?: return@forEach
            val friendly = when {
                com.onegallery.sync.data.dropbox.DropboxApiError.isRateLimitMessage(message) ->
                    com.onegallery.sync.data.dropbox.DropboxApiError.RATE_LIMIT_MESSAGE
                GraphRateLimit.isRateLimitMessage(message) -> GraphRateLimit.MESSAGE
                else -> return@forEach
            }
            if (message == friendly) return@forEach
            syncMetadataDao.upsert(row.copy(lastError = friendly))
        }
    }

    private suspend fun runParallelUploads(rows: List<SyncMetadataEntity>): Int {
        if (rows.isEmpty()) return 0
        val finished = AtomicInteger(0)
        val total = rows.size
        setSyncProgress(
            SyncProgressPhase.RECONCILING_LOCAL,
            "Enviando arquivos para a nuvem…",
            "0 / $total envio(s).",
            alsoUpdateLastMessage = false,
            percentOverride = reconcileUploadPercent(0, total),
            done = 0,
            total = total,
        )
        return supervisorScope {
            rows.map { row ->
                async {
                    awaitGalleryUseBeforeNextSyncFile()
                    ThumbnailPace.withPermit(ThumbnailPace.stageCap(PARALLEL_UPLOADS)) {
                        val result = uploadLocalRow(row)
                        val done = finished.incrementAndGet()
                        if (done == 1 || done % 8 == 0 || done == total) {
                            setSyncProgress(
                                SyncProgressPhase.RECONCILING_LOCAL,
                                "Enviando arquivos para a nuvem…",
                                "$done / $total envio(s).",
                                alsoUpdateLastMessage = false,
                                percentOverride = reconcileUploadPercent(done, total),
                                done = done,
                                total = total,
                            )
                        }
                        result
                    }
                }
            }.awaitAll().sum()
        }
    }

    private suspend fun reconcileMissingLocalItems(seenPaths: Set<String>): Boolean {
        var mutated = false
        syncMetadataDao.getRowsWithLocalCopy().forEachIndexed { index, row ->
            if (index % 32 == 0) ensureNotCancelled()
            if (row.localMediaId == null) return@forEachIndexed
            if (row.canonicalPath in seenPaths) return@forEachIndexed
            row.localMediaId?.let { mediaId ->
                localMediaRepository.findById(mediaId)?.let { stillOnDevice ->
                    val canonical = SyncPaths.canonicalFromLocal(stillOnDevice)
                    syncMetadataDao.upsert(
                        mergeLocalIntoEntity(
                            item = stillOnDevice,
                            canonical = canonical,
                            existing = row,
                        ),
                    )
                    mutated = true
                    return@forEachIndexed
                }
            }
            if (row.localReleasedForSpace) {
                finalizeLocalSpaceReleased(row)
                mutated = true
                return@forEachIndexed
            }
            if (row.oneDriveItemId != null && syncPreferences.autoDeleteRemoteWhenLocalRemoved) {
                row.oneDriveItemId?.let { deleteRemoteFile(it).getOrNull() }
                mediaCacheRepository.deleteCached(row.canonicalPath)
                syncMetadataDao.deleteByCanonicalPath(row.canonicalPath)
                mutated = true
            } else if (row.oneDriveItemId != null) {
                ensureThumbnailCached(row.canonicalPath).getOrNull()
                syncMetadataDao.upsert(
                    row.copy(
                        localMediaId = null,
                        localContentUri = null,
                        cachedFilePath = null,
                        pendingDeleteTarget = PendingDeleteTarget.NONE,
                        cloudState = CloudSyncState.CLOUD_ONLY,
                        localReleasedForSpace = true,
                        lastError = null,
                    ),
                )
                mutated = true
            } else {
                syncMetadataDao.deleteByCanonicalPath(row.canonicalPath)
                mutated = true
            }
        }
        return mutated
    }

    /** Instalações antigas: PENDING_DOWNLOAD não dispara mais download automático. */
    private suspend fun clearLegacyPendingDownloadStates() {
        val legacy = syncMetadataDao.getPendingDownloadRows()
        if (legacy.isEmpty()) return
        legacy.chunked(ROOM_UPSERT_CHUNK).forEach { chunk ->
            upsertMetadataRows(
                chunk.map { row ->
                    val state = if (localOriginalPresent(row)) {
                        CloudSyncState.SYNCED
                    } else {
                        CloudSyncState.CLOUD_ONLY
                    }
                    row.copy(cloudState = state, lastError = null)
                },
            )
        }
    }

    private suspend fun flushLegacyPendingDeletes() {
        val pending = syncMetadataDao.getPendingDeleteRows()
        if (pending.isEmpty()) return
        pending.forEach { row ->
            awaitGalleryUseBeforeNextSyncFile()
            ensureSyncMayContinue()
            if (row.pendingDeleteTarget == PendingDeleteTarget.LOCAL && rowWasOnCloud(row)) {
                val gone = cloudCopyConfirmedGone(row)
                if (!mayDeleteLocalCopyAfterCloudCheck(cloudListingFinishedCleanly(), gone)) {
                    return@forEach
                }
            }
            runCatching {
                deleteItemsImmediately(listOf(row.canonicalPath), row.pendingDeleteTarget)
            }
        }
    }

    private fun mergeLocalIntoEntity(
        item: LocalMediaItem,
        canonical: String,
        existing: SyncMetadataEntity?,
        lightMetadataOnly: Boolean = false,
    ): SyncMetadataEntity {
        val capturedAt = if (lightMetadataOnly) {
            resolveCaptureTimeForItemLight(item, existing)
        } else {
            resolveCaptureTimeForItem(item, existing)
        }
        return SyncMetadataEntity(
            canonicalPath = canonical,
            displayName = item.displayName,
            albumName = SyncPaths.folderAlbumName(
                canonicalPath = canonical,
                relativePath = item.relativePath,
                bucketDisplayName = item.bucketDisplayName,
            ),
            userAlbumName = existing?.userAlbumName,
            localMediaId = item.id,
            localContentUri = item.uri.toString(),
            localGalleryRelativePath = item.relativePath?.takeIf { it.isNotBlank() }
                ?: existing?.localGalleryRelativePath,
            localReleasedForSpace = false,
            localLastAccessedAtMs = existing?.localLastAccessedAtMs,
            oneDriveItemId = existing?.oneDriveItemId,
            localModifiedAt = item.dateModifiedSeconds,
            localSizeBytes = item.sizeBytes,
            localQuickXorHash = existing?.localQuickXorHash,
            capturedAtSeconds = capturedAt,
            remoteModifiedAt = existing?.remoteModifiedAt,
            remoteQuickXorHash = existing?.remoteQuickXorHash,
            remoteSizeBytes = existing?.remoteSizeBytes,
            cloudState = when {
                // O id remoto pode ter entrado na listagem. Sync só depois de cruzar o conteúdo.
                existing?.cloudState == CloudSyncState.LOCAL_ONLY -> CloudSyncState.LOCAL_ONLY
                existing?.oneDriveItemId != null -> existing.cloudState
                else -> CloudSyncState.LOCAL_ONLY
            },
            cachedFilePath = existing?.cachedFilePath,
            pendingDeleteTarget = existing?.pendingDeleteTarget ?: PendingDeleteTarget.NONE,
            lastError = existing?.lastError?.takeUnless { isTransientNetworkMessage(it) },
            locationLabel = existing?.locationLabel,
            latitude = existing?.latitude,
            longitude = existing?.longitude,
            videoDurationMs = if (item.kind == com.onegallery.sync.data.local.MediaKind.VIDEO) {
                item.durationMs ?: existing?.videoDurationMs
            } else {
                null
            },
            localCaptureTimeProbed = sameLocalFile(existing, item) && existing?.localCaptureTimeProbed == true,
            localGpsProbed = sameLocalFile(existing, item) && existing?.localGpsProbed == true,
        )
    }

    private fun sameLocalFile(existing: SyncMetadataEntity?, item: LocalMediaItem): Boolean {
        if (existing == null) return false
        return existing.localMediaId == item.id &&
            existing.localModifiedAt == item.dateModifiedSeconds &&
            existing.localSizeBytes == item.sizeBytes
    }

    private fun localDeviceItemNeedsIndexWork(
        item: LocalMediaItem,
        existingByCanonical: Map<String, SyncMetadataEntity>,
        existingByLocalId: Map<Long, SyncMetadataEntity>,
    ): Boolean {
        val canonical = SyncPaths.canonicalFromLocal(item)
        if (canonical in userDeletedPaths) return false
        val existingByLocal = existingByLocalId[item.id]
        if (existingByLocal != null && existingByLocal.canonicalPath != canonical) return true
        val existing = existingByCanonical[canonical] ?: existingByLocal ?: return true
        val unchanged = isLocalIndexRowUnchanged(existing, item, canonical)
        val metadataPrepared = localMetadataAlreadyPrepared(
            capturedAtSeconds = existing.capturedAtSeconds,
            localCaptureTimeProbed = existing.localCaptureTimeProbed,
        )
        val needsThumbnail = rowNeedsThumbnailPrefetch(existing) &&
            rowCanBuildThumbnail(existing) &&
            hasLocalThumbnailSource(existing)
        return !canSkipPreparedLocalDeviceItem(unchanged, metadataPrepared, needsThumbnail)
    }

    /** Lê a data deste arquivo agora, antes da miniatura e antes de liberar o item. */
    private suspend fun completeLocalItemMetadata(
        row: SyncMetadataEntity,
        item: LocalMediaItem,
    ): SyncMetadataEntity {
        val readCapture = (row.capturedAtSeconds ?: 0L) <= 0L && !row.localCaptureTimeProbed
        if (readCapture) {
            val captured = resolveCaptureTimeForBackfill(row)
                ?: resolveCaptureTimeForItem(item, row)
            return row.copy(
                capturedAtSeconds = captured?.takeIf { it > 0L } ?: row.capturedAtSeconds,
                localCaptureTimeProbed = true,
            )
        }
        if ((row.capturedAtSeconds ?: 0L) > 0L && !row.localCaptureTimeProbed) {
            return row.copy(localCaptureTimeProbed = true)
        }
        return row
    }

    private fun resolveCaptureTimeForItem(
        item: LocalMediaItem,
        existing: SyncMetadataEntity?,
    ): Long? {
        existing?.capturedAtSeconds?.takeIf { it > 0L }?.let { return it }
        return mediaCaptureTimeResolver.resolveFromLocalItem(item)
    }

    private fun resolveCaptureTimeForItemLight(
        item: LocalMediaItem,
        existing: SyncMetadataEntity?,
    ): Long? {
        existing?.capturedAtSeconds?.takeIf { it > 0L }?.let { return it }
        return item.dateTakenSeconds?.takeIf { it > 0L }
    }

    private fun resolveLocationLocalOnly(uri: Uri?, cachedFilePath: String?): MediaLocation? {
        uri?.let { mediaLocationResolver.resolveFromUri(it) }?.let { return it }
        cachedFilePath?.let { path ->
            val file = File(path)
            if (file.exists()) {
                mediaLocationResolver.resolveFromFile(file)?.let { return it }
            }
        }
        return null
    }

    private suspend fun resolveLocationFromSources(
        uri: Uri?,
        cachedFilePath: String?,
        oneDriveItemId: String?,
    ): MediaLocation? {
        resolveLocationLocalOnly(uri, cachedFilePath)?.let { return it }
        oneDriveItemId?.let { itemId ->
            probeCloudExifLocation(itemId, fileNameHint = null)?.let { return it }
        }
        return null
    }

    private suspend fun resolveLocationForBackfill(
        row: SyncMetadataEntity,
        allowCloud: Boolean = true,
    ): MediaLocation? {
        val video = GalleryMapper.isVideoFileName(row.displayName)
        if (video) {
            return localContentUri(row)?.let { mediaLocationResolver.resolveStoredCoordinates(it) }
        }
        resolveLocationFromSources(
            uri = localContentUri(row),
            cachedFilePath = row.cachedFilePath,
            oneDriveItemId = null,
        )?.let { return it }
        val localId = row.localMediaId
        if (localId != null) {
            val item = indexPassLocalItemsById[localId]
                ?: localMediaRepository.findById(localId)
            if (item != null) {
                item.latitude?.let { lat ->
                    item.longitude?.let { lon ->
                        return MediaLocation(lat, lon, formatCoordLabel(lat, lon))
                    }
                }
            }
        }
        if (!allowCloud) return null
        return row.oneDriveItemId?.let { itemId ->
            probeCloudExifLocation(itemId, row.displayName)
        }
    }

    private suspend fun probeCloudExifLocation(
        oneDriveItemId: String,
        fileNameHint: String? = null,
    ): MediaLocation? {
        if (!usesCloudApi()) return null
        if (!networkMonitor.isOnline()) return null
        if (usesDropbox()) {
            return dropboxRepository.probeExifLocation(
                oneDriveItemId,
                mediaLocationResolver,
                fileNameHint,
            ).getOrNull()
        }
        return oneDriveRepository.probeExifLocationFromItem(
            oneDriveItemId,
            mediaLocationResolver,
            fileNameHint,
        ).getOrNull()
    }


    /** Após cancelar sync/index, completa miniaturas pendentes sem refazer upload/download. */
    private fun scheduleThumbnailPrefetchAfterInterrupt() {
        if (!shouldResumeWorkAfterInterrupt()) return
        val scope = backgroundScope ?: return
        val job = scope.launch {
            if (syncCancelRequested.get()) return@launch
            if (violatesWifiOnlyPolicy()) return@launch
            if (!longTaskMutex.tryLock()) return@launch
            try {
                if (syncCancelRequested.get()) return@launch
                val rows = buildMissingThumbnailEntities(
                    maxPerRun = ThumbnailPostSyncEngine.THUMB_PREFETCH_BATCH,
                )
                val cached = withThumbnailPrefetchUi {
                    runMissingThumbnailPrefetch(rows, honorSyncCancel = false)
                }
                if (cached > 0) {
                    val prefix = _state.value.lastMessage.substringBefore("\n")
                    _state.value = _state.value.copy(
                        lastMessage = "$prefix\nMiniaturas: +$cached após interrupção.",
                    )
                }
            } finally {
                longTaskMutex.unlock()
            }
            scheduleBackgroundThumbnailPrefetchIfNeeded()
        }
        registerManagedSyncJob(job)
    }

    fun hasActiveBackgroundThumbnailPrefetchJob(): Boolean =
        backgroundThumbPrefetchJob?.isActive == true

    /** WorkManager pode continuar miniaturas se o processo morrer. */
    fun shouldPersistThumbnailContinuation(): Boolean =
        syncPreferences.aggressiveThumbnailPrefetch &&
            syncPreferences.hasCompletedSetup &&
            syncPreferences.backgroundSyncAlwaysEnabled &&
            !syncPreferences.isAutoSyncPaused() &&
            !isUserCancellation()

    private fun enqueueDurableThumbnailContinuation() {
        if (!shouldPersistThumbnailContinuation()) return
        BackgroundSyncScheduler.enqueueThumbnailContinuation(
            context = appContext,
            prefs = syncPreferences,
            delaySeconds = ThumbnailContinuationPolicy.NORMAL_DELAY_SECONDS,
        )
    }

    private fun thumbnailQueueDrained() {
        BackgroundSyncScheduler.cancelThumbnailContinuation(appContext)
    }

    /**
     * Uma leva curta, chamada pelo WorkManager. Não lista o OneDrive e não espera o
     * cooldown do sync completo. [ScheduledThumbnailContinuation.moreRemain] pede outra leva.
     */
    suspend fun runScheduledThumbnailContinuation(): ScheduledThumbnailContinuation {
        if (!shouldPersistThumbnailContinuation()) {
            return ScheduledThumbnailContinuation(moreRemain = false, stalled = false, busy = false)
        }
        if (syncCancelReason.get() == SyncCancelReason.WIFI_POLICY && !violatesWifiOnlyPolicy()) {
            resetSyncCancel()
        } else if (syncCancelReason.get() == SyncCancelReason.BATTERY_POLICY && !violatesBatteryPolicy()) {
            resetSyncCancel()
        } else if (
            syncCancelReason.get() == SyncCancelReason.WIFI_POLICY ||
            syncCancelReason.get() == SyncCancelReason.BATTERY_POLICY
        ) {
            return ScheduledThumbnailContinuation(moreRemain = false, stalled = false, busy = false)
        }
        if (com.onegallery.sync.ui.gallery.GalleryGridScrollGate.galleryUseHoldsSync() ||
            com.onegallery.sync.ui.gallery.GalleryGridScrollGate.galleryInUse ||
            hasActiveBackgroundThumbnailPrefetchJob() ||
            _state.value.isRunning ||
            _state.value.syncStartPending
        ) {
            return ScheduledThumbnailContinuation(moreRemain = true, stalled = false, busy = true)
        }
        if (!longTaskMutex.tryLock()) {
            return ScheduledThumbnailContinuation(moreRemain = true, stalled = false, busy = true)
        }
        try {
            if (!shouldPersistThumbnailContinuation()) {
                return ScheduledThumbnailContinuation(moreRemain = false, stalled = false, busy = false)
            }
            val before = countIndexedMissingThumbnails()
            if (before == 0) {
                return ScheduledThumbnailContinuation(moreRemain = false, stalled = false, busy = false)
            }
            try {
                prefetchMissingThumbnails(
                    honorUserSyncCancel = false,
                    maxTotalPerRun = ThumbnailContinuationPolicy.CHUNK_SIZE,
                    completeAllPending = false,
                    parallelSlots = PARALLEL_THUMBNAILS,
                    quietUi = true,
                )
            } catch (cancelled: CancellationException) {
                if (!shouldPersistThumbnailContinuation()) {
                    return ScheduledThumbnailContinuation(moreRemain = false, stalled = false, busy = false)
                }
                val missing = runCatching { countIndexedMissingThumbnails() }.getOrDefault(before)
                return ScheduledThumbnailContinuation(
                    moreRemain = missing > 0,
                    stalled = false,
                    busy = false,
                )
            }
            if (!shouldPersistThumbnailContinuation()) {
                return ScheduledThumbnailContinuation(moreRemain = false, stalled = false, busy = false)
            }
            val after = countIndexedMissingThumbnails()
            return ScheduledThumbnailContinuation(
                moreRemain = after > 0,
                stalled = after >= before,
                busy = false,
            )
        } finally {
            longTaskMutex.unlock()
            if (backgroundThumbPrefetchJob?.isActive != true) {
                setThumbnailWorkActive(false)
            }
        }
    }

    /** Continua miniaturas após o sync principal (bibliotecas grandes, ex. dezenas de milhares na nuvem). */
    private fun scheduleBackgroundThumbnailPrefetchIfNeeded() {
        enqueueDurableThumbnailContinuation()
        if (backgroundThumbPrefetchJob?.isActive == true) return
        val scope = backgroundScope ?: return
        backgroundThumbPrefetchJob = scope.launch {
            var keepGoingInBackground = true
            try {
            refreshExtraCancellableWork()
            backgroundThumbPrefetchDeferred.set(false)
            delay(BACKGROUND_THUMB_PREFETCH_INITIAL_DELAY_MS)
            var stalledPasses = 0
            var galleryPassDone = false
            var completedPasses = 0
            try {
            while (true) {
                val prepareAll = syncPreferences.aggressiveThumbnailPrefetch
                val galleryOpen = com.onegallery.sync.ui.gallery.GalleryGridScrollGate
                    .shouldUseQuietGalleryThumbnailPass()
                // Depois do núcleo do sync a tela já soltou. Miniatura segue sem voltar o status.
                if (!prepareAll && !galleryOpen && completedPasses >= THUMB_BACKGROUND_CONTINUE_PASSES) {
                    break
                }
                if (syncCancelRequested.get()) {
                    if (isUserCancellation()) keepGoingInBackground = false
                    return@launch
                }
                if (batteryPausesAutomaticCloud() && !hasLocalThumbnailSourcePending()) {
                    keepGoingInBackground = false
                    return@launch
                }
                if (_state.value.isRunning || _state.value.syncStartPending) return@launch
                if (com.onegallery.sync.ui.gallery.GalleryGridScrollGate.galleryUseHoldsSync()) {
                    delay(180)
                    continue
                }
                if (galleryPassDone && countIndexedMissingThumbnails() == 0) {
                    keepGoingInBackground = false
                    thumbnailQueueDrained()
                    return@launch
                }
                val idleForeground = appForegroundState.isInForeground() &&
                    !allowForegroundThumbnailPrefetch()
                if (!longTaskMutex.tryLock()) {
                    delay(
                        if (idleForeground) {
                            THUMB_FOREGROUND_IDLE_RETRY_DELAY_MS
                        } else {
                            BACKGROUND_THUMB_PREFETCH_RETRY_DELAY_MS
                        },
                    )
                    continue
                }
                try {
                    if (!galleryPassDone) {
                        galleryPassDone = true
                        // Com a galeria aberta, a primeira leva já busca miniatura.
                        // A varredura completa de capas espera a grade aparecer.
                        if (!galleryOpen) {
                            runCatching {
                                syncThumbnailOrchestrator.runPostSyncThumbnailWork(quietUi = true)
                            }.onFailure { error ->
                                if (error is CancellationException) throw error
                            }
                        }
                    }
                    val before = countIndexedMissingThumbnails()
                    if (before == 0) {
                        keepGoingInBackground = false
                        thumbnailQueueDrained()
                        return@launch
                    }
                    prefetchMissingThumbnails(
                        batchSize = if (galleryOpen) {
                            GALLERY_OPEN_THUMB_BATCH
                        } else {
                            ThumbnailPostSyncEngine.THUMB_PREFETCH_BATCH
                        },
                        honorUserSyncCancel = false,
                        maxTotalPerRun = when {
                            galleryOpen -> GALLERY_OPEN_THUMB_MAX_PER_PASS
                            prepareAll -> THUMB_PREPARE_GALLERY_MAX_PER_PASS
                            idleForeground -> THUMB_FOREGROUND_IDLE_MAX_PER_PASS
                            else -> THUMB_BACKGROUND_MAX_TOTAL_PER_PASS
                        },
                        completeAllPending = false,
                        parallelSlots = ThumbnailPrefetchRunner.adaptiveParallelSlots(
                            ThumbnailPostSyncEngine.PARALLEL_THUMBNAILS,
                        ),
                        quietUi = true,
                    )
                    val after = countIndexedMissingThumbnails()
                    if (after == 0) {
                        keepGoingInBackground = false
                        thumbnailQueueDrained()
                        return@launch
                    }
                    completedPasses++
                    if (after >= before) {
                        stalledPasses++
                        if (stalledPasses >= 6) {
                            keepGoingInBackground = prepareAll
                            break
                        }
                    } else {
                        stalledPasses = 0
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: GalleryUseSyncPause.Restart) {
                    galleryUsePauseRestart.set(false)
                    return@launch
                } catch (error: Throwable) {
                    if (error.message?.contains("Wi‑Fi", ignoreCase = true) == true) {
                        return@launch
                    }
                } finally {
                    longTaskMutex.unlock()
                    if (!_state.value.isRunning) {
                        setThumbnailWorkActive(false)
                    }
                }
                delay(
                    if (idleForeground) {
                        THUMB_FOREGROUND_IDLE_RETRY_DELAY_MS
                    } else {
                        BACKGROUND_THUMB_PREFETCH_RETRY_DELAY_MS
                    },
                )
            }
            } finally {
                clearRunQueueAndActiveTransfers()
                if (!_state.value.isRunning && !syncCancelRequested.get()) {
                    _state.update {
                        it.copy(
                            progressPhase = SyncProgressPhase.IDLE,
                            activityHeadline = "",
                            activityDetail = "",
                        )
                    }
                }
            }
            } finally {
                backgroundThumbPrefetchJob = null
                setThumbnailWorkActive(false)
                clearThumbnailOverallProgress()
                if (!groupedSyncProcess &&
                    !_state.value.isRunning &&
                    !_state.value.indexingCaptureDate
                ) {
                    _state.update {
                        it.copy(
                            syncProgressPercent = null,
                            operationProgressPercent = null,
                        )
                    }
                }
                if (!_state.value.isRunning && !_state.value.indexingCaptureDate) {
                    if (groupedSyncProcess) {
                        endGroupedSyncProcess()
                    } else if (
                        !_state.value.thumbnailWorkActive &&
                        !_state.value.prefetchingThumbnails
                    ) {
                        _state.update {
                            it.copy(
                                syncProgressPercent = null,
                                operationProgressPercent = null,
                                progressPhase = SyncProgressPhase.IDLE,
                            )
                        }
                    }
                }
                releaseForegroundIfIdle()
                refreshExtraCancellableWork()
                if (keepGoingInBackground) {
                    enqueueDurableThumbnailContinuation()
                }
            }
        }
        refreshExtraCancellableWork()
    }

    /**
     * Índice, metadados locais e miniaturas do aparelho, antes da validação da nuvem.
     * @return se a biblioteca local mudou nesta passagem.
     */
    private suspend fun prepareDeviceLibraryBeforeCloudValidation(): Boolean {
        deviceLibraryPrepActive = true
        try {
            setSyncProgress(
                SyncProgressPhase.INDEXING_LOCAL,
                "Indexando arquivos do aparelho…",
                "Lendo MediaStore (fotos, vídeos, pastas).",
            )
            val localCount = indexLocalLibrary(manageRunningState = false).getOrThrow()
            finishMissingLocalThumbnailsBeforeCloud()
            refreshThumbnailCacheStats(force = true)
            val localLibraryMutated = lastLocalLibraryMutated
            setSyncProgress(
                SyncProgressPhase.INDEXING_LOCAL,
                "Indexação e miniaturas locais concluídas",
                "$localCount item(ns) vistos no aparelho nesta passagem.",
                done = 1,
                total = 1,
            )
            rewriteDropboxRateLimitErrors()
            clearLegacyPendingDownloadStates()
            return localLibraryMutated
        } finally {
            deviceLibraryPrepActive = false
            notifyGalleryDisplayRefresh()
        }
    }

    private fun rowHasLocalMediaSource(row: SyncMetadataEntity): Boolean =
        row.localMediaId != null ||
            !row.localContentUri.isNullOrBlank() ||
            !row.cachedFilePath.isNullOrBlank()

    private suspend fun ensureCloudThumbnailsPrefetch(
        maxPerRun: Int = ThumbnailSyncPipeline.CLOUD_THUMB_PREFETCH_MAX_PER_PASS,
    ) {
        thumbnailSyncPipeline.ensureCloudThumbnailsPrefetch(maxPerRun)
    }

    private suspend fun ensureAlbumCoverThumbnails() {
        thumbnailSyncPipeline.ensureAlbumCoverThumbnails(PARALLEL_THUMBNAILS)
    }

    private fun hasLocalThumbnailSource(row: SyncMetadataEntity): Boolean =
        galleryThumbnailService.hasLocalThumbnailSource(row)

    private suspend fun runCompleteThumbnailPrefetchBeforeMetadata(): Int =
        thumbnailPostSyncEngine.runCompleteBeforeMetadata()

    private suspend fun prefetchMissingThumbnails(
        batchSize: Int = ThumbnailPostSyncEngine.THUMB_PREFETCH_BATCH,
        honorUserSyncCancel: Boolean = true,
        maxTotalPerRun: Int = ThumbnailPostSyncEngine.THUMB_PREFETCH_MAX_TOTAL_PER_SYNC,
        completeAllPending: Boolean = false,
        parallelSlots: Int = ThumbnailPrefetchRunner.adaptiveParallelSlots(
            ThumbnailPostSyncEngine.PARALLEL_THUMBNAILS,
        ),
        progressHeadline: String = "Completando cache da galeria…",
        quietUi: Boolean = false,
    ) {
        thumbnailPostSyncEngine.prefetchMissingThumbnails(
            batchSize = batchSize,
            honorUserSyncCancel = honorUserSyncCancel,
            maxTotalPerRun = maxTotalPerRun,
            completeAllPending = completeAllPending,
            parallelSlots = parallelSlots,
            progressHeadline = progressHeadline,
            quietUi = quietUi,
        )
    }

    private suspend fun giveUpStubbornThumbnailsBatch(maxItems: Int): Int =
        thumbnailSyncPipeline.giveUpStubbornThumbnailsBatch(maxItems) { row ->
            syncPreferences.clearThumbnailFailure(row.canonicalPath)
            thumbPrefetchAttemptsThisSession.remove(row.canonicalPath)
        }

    private suspend fun runMissingThumbnailPrefetch(
        rows: List<SyncMetadataEntity>,
        honorSyncCancel: Boolean,
        parallelSlots: Int = PARALLEL_THUMBNAILS,
        localSourcesOnly: Boolean = false,
        cloudSourcesOnly: Boolean = false,
        progressHeadline: String = "Completando cache da galeria…",
        publishUi: Boolean = true,
    ): Int = thumbnailPrefetchRunner.runMissingThumbnailPrefetch(
        rows = rows,
        honorSyncCancel = honorSyncCancel,
        parallelSlots = parallelSlots,
        localSourcesOnly = localSourcesOnly,
        cloudSourcesOnly = cloudSourcesOnly,
        progressHeadline = progressHeadline,
        publishUi = publishUi,
    )

    /** Passo final do grupo: GPS do aparelho e da nuvem, depois da indexação. */
    private suspend fun runFinalGpsIndex() {
        val localOnly = !syncPreferences.syncMode.usesCloudApi()
        val pending = countIndexedMissingGps(localOnly = localOnly)
        if (pending == 0) return
        val perRound = GPS_LOCAL_BATCH.coerceAtLeast(1)
        val rounds = ((pending + perRound - 1) / perRound).coerceAtLeast(1)
        backfillMissingGpsLocations(
            maxRounds = rounds,
            resetCursor = true,
            localOnly = localOnly,
        )
    }

    private suspend fun backfillMissingGpsLocations(
        maxRounds: Int = GPS_BACKFILL_ROUNDS,
        resetCursor: Boolean = false,
        localOnly: Boolean = false,
    ) {
        if (resetCursor) {
            syncPreferences.gpsBackfillCursor = 0
        }
        val pendingLocal = if (localOnly) countIndexedMissingGps(localOnly = true) else 0
        val globalTotalAtStart = publishFullPendingGpsQueueToUi(localOnly).let { published ->
            if (published > 0) published else pendingLocal
        }
        if (globalTotalAtStart == 0) {
            clearRunQueueAndActiveTransfers()
            return
        }
        if (shouldPublishSyncActivityUi()) {
            setSyncProgress(
                SyncProgressPhase.BACKFILL_GPS,
                "Indexando localização (GPS)…",
                "0/$globalTotalAtStart · ~$globalTotalAtStart na fila · " +
                    "até ${ThumbnailPace.stageCap(PARALLEL_GPS_BACKFILL)} em paralelo.",
                alsoUpdateLastMessage = false,
                done = 0,
                total = globalTotalAtStart,
            )
        }
        var totalIndexed = 0
        var totalAnalyzed = 0
        val attemptedPaths = HashSet<String>()
        try {
            repeat(maxRounds) {
                val pending = allPendingGpsEntitiesForUi(localOnly)
                    .filter { it.canonicalPath !in attemptedPaths }
                if (pending.isEmpty()) return@repeat
                if (_state.value.runQueue.isEmpty()) {
                    publishGpsQueueRows(pending)
                }
                val outcome = backfillMissingGpsLocationsOnce(
                    maxLocalProbesPerRun = GPS_LOCAL_BATCH,
                    maxCloudProbesPerRun = if (localOnly) 0 else GPS_CLOUD_BATCH,
                    globalTotalAtStart = globalTotalAtStart,
                    analyzedBeforeBatch = totalAnalyzed,
                    localOnly = localOnly,
                    skipPaths = attemptedPaths,
                )
                attemptedPaths.addAll(outcome.attemptedPaths)
                totalIndexed += outcome.indexed
                totalAnalyzed = attemptedPaths.size.coerceAtMost(globalTotalAtStart)
                if (outcome.probesAttempted == 0) return@repeat
            }
            if (totalIndexed > 0 || totalAnalyzed > 0) {
                val withoutGps = (globalTotalAtStart - totalIndexed).coerceAtLeast(0)
                val suffix = if (withoutGps > 0) {
                    " · $withoutGps sem GPS no arquivo."
                } else {
                    "."
                }
                setSyncProgress(
                    SyncProgressPhase.BACKFILL_GPS,
                    "Localização GPS",
                    "$totalAnalyzed/$globalTotalAtStart analisados · " +
                        "$totalIndexed com GPS" +
                        suffix,
                    done = totalAnalyzed,
                    total = globalTotalAtStart,
                )
                notifyGalleryDisplayRefresh()
            }
        } finally {
            clearRunQueueAndActiveTransfers()
        }
    }

    private data class GpsBackfillBatchOutcome(
        val indexed: Int,
        val hitProbeLimit: Boolean,
        val probesAttempted: Int,
        val attemptedPaths: Set<String> = emptySet(),
    )

    private data class GpsBackfillWorkItem(
        val row: SyncMetadataEntity,
        val probeKind: GpsBackfillProbeKind,
    )

    /** Avança o cursor só pelos itens visitados; enche as cotas local/nuvem sem pular faixas. */
    private fun planGpsBackfillWork(
        sorted: List<SyncMetadataEntity>,
        startCursor: Int,
        maxLocalProbesPerRun: Int,
        maxCloudProbesPerRun: Int,
    ): Pair<List<GpsBackfillWorkItem>, Int> {
        if (sorted.isEmpty()) return emptyList<GpsBackfillWorkItem>() to 0
        var cursor = startCursor % sorted.size
        var steps = 0
        var localSlots = 0
        var cloudSlots = 0
        val work = ArrayList<GpsBackfillWorkItem>(
            (maxLocalProbesPerRun + maxCloudProbesPerRun).coerceAtMost(sorted.size),
        )
        while (
            steps < sorted.size &&
            (localSlots < maxLocalProbesPerRun || cloudSlots < maxCloudProbesPerRun)
        ) {
            val row = sorted[cursor]
            cursor = (cursor + 1) % sorted.size
            steps++
            val hasLocal = row.localMediaId != null ||
                !row.localContentUri.isNullOrBlank() ||
                !row.cachedFilePath.isNullOrBlank()
            when {
                hasLocal && localSlots < maxLocalProbesPerRun -> {
                    localSlots++
                    work.add(GpsBackfillWorkItem(row, GpsBackfillProbeKind.LOCAL))
                }
                row.oneDriveItemId != null && cloudSlots < maxCloudProbesPerRun -> {
                    cloudSlots++
                    work.add(GpsBackfillWorkItem(row, GpsBackfillProbeKind.CLOUD))
                }
            }
            if (localSlots >= maxLocalProbesPerRun && cloudSlots >= maxCloudProbesPerRun) break
        }
        return work to cursor
    }

    private suspend fun backfillMissingGpsLocationsOnce(
        maxLocalProbesPerRun: Int,
        maxCloudProbesPerRun: Int,
        globalTotalAtStart: Int = 0,
        analyzedBeforeBatch: Int = 0,
        localOnly: Boolean = false,
        skipPaths: Set<String> = emptySet(),
    ): GpsBackfillBatchOutcome {
        val rows = allPendingGpsEntitiesForUi(localOnly)
            .filter { it.canonicalPath !in skipPaths }
        if (rows.isEmpty()) return GpsBackfillBatchOutcome(0, false, 0)
        val sorted = rows.sortedWith(gpsBackfillComparator)
        val startCursor = syncPreferences.gpsBackfillCursor % sorted.size
        val (work, nextCursor) = planGpsBackfillWork(
            sorted = sorted,
            startCursor = startCursor,
            maxLocalProbesPerRun = maxLocalProbesPerRun,
            maxCloudProbesPerRun = maxCloudProbesPerRun,
        )
        syncPreferences.gpsBackfillCursor = nextCursor
        if (work.isEmpty()) return GpsBackfillBatchOutcome(0, false, 0)
        val candidates = work.size
        val indexedCount = AtomicInteger(0)
        val analyzedCount = AtomicInteger(0)
        var localProbes = 0
        var cloudProbes = 0
        work.forEach { item ->
            when (item.probeKind) {
                GpsBackfillProbeKind.LOCAL -> localProbes++
                GpsBackfillProbeKind.CLOUD -> cloudProbes++
            }
        }
        supervisorScope {
            work.map { item ->
                async {
                    awaitGalleryUseBeforeNextSyncFile()
                    ThumbnailPace.withPermit(ThumbnailPace.stageCap(PARALLEL_GPS_BACKFILL)) {
                        try {
                            ensureNotCancelled()
                            coroutineContext.ensureActive()
                            markSyncProcessingItem(
                                item.row,
                                when (item.probeKind) {
                                    GpsBackfillProbeKind.LOCAL -> "Lendo GPS no aparelho…"
                                    GpsBackfillProbeKind.CLOUD -> "Lendo GPS na nuvem…"
                                },
                            )
                            val index = analyzedCount.incrementAndGet()
                            val totalLabel = globalTotalAtStart.takeIf { it > 0 } ?: rows.size
                            val analyzedOverall = (analyzedBeforeBatch + index).coerceAtMost(totalLabel)
                            val remaining = (totalLabel - analyzedOverall).coerceAtLeast(0)
                            if ((index % 8 == 0 || index == candidates) &&
                                (_state.value.isRunning || shouldPublishSyncActivityUi())
                            ) {
                                setSyncProgress(
                                    SyncProgressPhase.BACKFILL_GPS,
                                    "Indexando localização (GPS)…",
                                    "$analyzedOverall/$totalLabel analisados · " +
                                        "${indexedCount.get()} com GPS · " +
                                        "faltam $remaining · " +
                                        "até ${ThumbnailPace.stageCap(PARALLEL_GPS_BACKFILL)} em paralelo.",
                                    alsoUpdateLastMessage = false,
                                    done = analyzedOverall,
                                    total = totalLabel,
                                )
                            }
                            val resolved = when (item.probeKind) {
                                GpsBackfillProbeKind.LOCAL -> resolveLocationForBackfill(
                                    item.row,
                                    allowCloud = !localOnly,
                                )
                                GpsBackfillProbeKind.CLOUD -> probeCloudExifLocation(
                                    item.row.oneDriveItemId!!,
                                    item.row.displayName,
                                )
                            }
                            if (resolved == null) {
                                syncMetadataDao.upsert(item.row.copy(localGpsProbed = true))
                                return@withPermit
                            }
                            syncMetadataDao.upsert(
                                item.row.copy(
                                    locationLabel = resolved.label,
                                    latitude = resolved.latitude,
                                    longitude = resolved.longitude,
                                    localGpsProbed = true,
                                ),
                            )
                            indexedCount.incrementAndGet()
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (_: Throwable) {
                        } finally {
                            removeActiveSyncItem(item.row.canonicalPath)
                            removeFromRunQueue(item.row.canonicalPath)
                        }
                    }
                }
            }.awaitAll()
        }
        val indexed = indexedCount.get()
        val probesAttempted = work.size
        val hitLimit = localProbes >= maxLocalProbesPerRun ||
            (maxCloudProbesPerRun > 0 && cloudProbes >= maxCloudProbesPerRun)
        return GpsBackfillBatchOutcome(
            indexed = indexed,
            hitProbeLimit = hitLimit,
            probesAttempted = probesAttempted,
            attemptedPaths = work.map { it.row.canonicalPath }.toSet(),
        )
    }

    private enum class GpsBackfillProbeKind {
        LOCAL,
        CLOUD,
    }

    private suspend fun probeCloudExifCaptureTime(
        oneDriveItemId: String,
        fileNameHint: String? = null,
    ): Long? {
        if (!usesCloudApi()) return null
        if (!networkMonitor.isOnline()) return null
        if (usesDropbox()) {
            return dropboxRepository.probeExifCaptureTime(
                oneDriveItemId,
                mediaCaptureTimeResolver,
                fileNameHint,
            ).getOrNull()
        }
        return oneDriveRepository.probeExifCaptureTimeFromItem(
            oneDriveItemId,
            mediaCaptureTimeResolver,
            fileNameHint,
        ).getOrNull()
    }

    private suspend fun resolveCaptureTimeFromSources(
        uri: Uri?,
        cachedFilePath: String?,
        oneDriveItemId: String?,
    ): Long? {
        uri?.let { mediaCaptureTimeResolver.resolveFromUri(it) }?.let { return it }
        cachedFilePath?.let { path ->
            val file = File(path)
            if (file.exists()) {
                mediaCaptureTimeResolver.resolveFromFile(file)?.let { return it }
            }
        }
        oneDriveItemId?.let { probeCloudExifCaptureTime(it) }?.let { return it }
        return null
    }

    private suspend fun resolveCaptureTimeForBackfill(row: SyncMetadataEntity): Long? {
        resolveCaptureTimeFromSources(
            uri = localContentUri(row),
            cachedFilePath = row.cachedFilePath,
            oneDriveItemId = null,
        )?.let { return it }
        val localId = row.localMediaId ?: return null
        val item = indexPassLocalItemsById[localId]
            ?: localMediaRepository.findById(localId)
            ?: return null
        return mediaCaptureTimeResolver.resolveFromLocalItem(item)
            ?: run {
                val temp = localMediaRepository.materializeToTempFile(item) ?: return null
                mediaCaptureTimeResolver.resolveFromFile(temp).also { temp.delete() }
            }
    }

    private suspend fun backfillMissingCaptureTimes(localOnly: Boolean = false) {
        val rows = syncMetadataDao.getRowsPendingCaptureTimeProbe()
            .filter { row -> !localOnly || rowHasLocalMediaSource(row) }
        if (rows.isEmpty()) return
        var cloudProbes = 0
        val maxCloudProbesPerRun = 200
        var indexed = 0
        val ordered = rows.sortedByDescending { it.remoteModifiedAt ?: it.localModifiedAt ?: 0L }
        val candidates = ordered.size
        publishProcessingQueue(
            ordered.map { row ->
                SyncQueueDisplayRow(
                    canonicalPath = row.canonicalPath,
                    displayName = row.displayName,
                    statusLabel = "Aguardando data de captura…",
                )
            },
            candidates,
        )
        try {
        ordered.forEachIndexed { index, row ->
                markSyncProcessingItem(row, "Lendo data de captura…")
                try {
                if (index % 16 == 0) {
                    ensureNotCancelled()
                    coroutineContext.ensureActive()
                    if (_state.value.isRunning || shouldPublishSyncActivityUi()) {
                        setSyncProgress(
                            SyncProgressPhase.BACKFILL_CAPTURE_DATE,
                            "Indexando data de captura…",
                            "Analisados $index/$candidates · $indexed datas encontradas · " +
                                "nuvem $cloudProbes/${maxCloudProbesPerRun}.",
                            done = index,
                            total = candidates,
                            alsoUpdateLastMessage = false,
                        )
                    }
                }
                val hasLocal = row.localMediaId != null || row.localContentUri != null || row.cachedFilePath != null
                val cloudAllowed = !localOnly && row.oneDriveItemId != null && cloudProbes < maxCloudProbesPerRun
                val resolved = when {
                    hasLocal -> resolveCaptureTimeForBackfill(row)
                    row.cachedFilePath != null -> resolveCaptureTimeForBackfill(row)
                    cloudAllowed -> {
                        cloudProbes++
                        resolveCaptureTimeFromSources(
                            uri = null,
                            cachedFilePath = null,
                            oneDriveItemId = row.oneDriveItemId,
                        )
                    }
                    else -> null
                }
                if (resolved == null) {
                    if (hasLocal || row.cachedFilePath != null || cloudAllowed) {
                        syncMetadataDao.upsert(row.copy(localCaptureTimeProbed = true))
                    }
                    return@forEachIndexed
                }
                syncMetadataDao.upsert(
                    row.copy(
                        capturedAtSeconds = resolved,
                        localCaptureTimeProbed = true,
                    ),
                )
                indexed++
                if (indexed % 8 == 0) scheduleGalleryDisplayRefreshCoalesced()
                } finally {
                    removeActiveSyncItem(row.canonicalPath)
                    removeFromRunQueue(row.canonicalPath)
                }
            }
        } finally {
            clearRunQueueAndActiveTransfers()
        }
        if (indexed > 0) {
            val suffix = if (cloudProbes >= maxCloudProbesPerRun) {
                " (limite de nuvem nesta passagem; sincronize de novo para o restante)"
            } else {
                ""
            }
            if (_state.value.isRunning) {
                setSyncProgress(
                    SyncProgressPhase.BACKFILL_CAPTURE_DATE,
                    "Data de captura",
                    "$indexed item(ns) indexado(s)$suffix",
                )
            }
        }
    }

    /**
     * A mesma limpeza do botão **Zerar índice** e da troca de modo ou de pasta.
     * O sync seguinte é [runBidirectionalSync]: aparelho primeiro, nuvem depois.
     * A conta da nuvem continua: a reconfiguração reaproveita a sessão já salva.
     */
    private suspend fun clearSyncIndex(
        onProgress: suspend (detail: String, done: Int, total: Int) -> Unit = { _, _, _ -> },
    ) {
        rebuildSyncMetadataIndex(syncMetadataDao, mediaCacheRepository, onProgress)
        syncPreferences.resetIndexMaintenanceState()
        indexPassLocalItemsById = emptyMap()
        (appContext.applicationContext as? com.onegallery.sync.OneGalleryApplication)
            ?.clearGallerySessionAfterIndexReset()
        oneDriveRepository.resetRemoteListingState()
        dropboxRepository.resetRemoteListingState()
        remoteListingSeenDao.clear()
        notifyGalleryDisplayRefresh()
    }

    /**
     * Troca de modo, provedor ou pasta: derruba a sessão da galeria e do sync
     * e recomeça índice, cache, listagem e progresso. Não apaga foto do celular
     * nem arquivo na nuvem. A conta Microsoft ou Dropbox permanece.
     */
    private suspend fun restartAfterConfigurationChange() {
        clearSyncIndex()
        _state.value = _state.value.copy(
            isRunning = false,
            groupedSyncProcess = false,
            progressPhase = SyncProgressPhase.IDLE,
            activityHeadline = "",
            activityDetail = "",
            syncProgressPercent = null,
            operationProgressPercent = null,
            runQueue = emptyList(),
            activeItems = emptyList(),
            lastMessage = "Configuração alterada. Recomeçando do zero.",
        )
    }

    private suspend fun runIndexSanitizePass(
        seenLocalCanonicalPaths: Set<String>,
        seenLocalMediaIds: Set<Long>,
        remoteCanonicalPaths: Set<String>,
        remoteListingAvailable: Boolean,
    ): IndexSanitizeResult {
        val rows = syncMetadataDao.getAll()
        val publishQueue = shouldPublishSyncActivityUi() && rows.isNotEmpty()
        if (publishQueue) {
            publishProcessingQueue(
                rows.map { row ->
                    SyncQueueDisplayRow(
                        canonicalPath = row.canonicalPath,
                        displayName = row.displayName,
                        statusLabel = "Aguardando verificação do índice…",
                    )
                },
                rows.size,
            )
        }
        var checked = 0
        val total = rows.size.coerceAtLeast(1)
        try {
            return sanitizeSyncMetadataIndex(
                syncMode = syncPreferences.syncMode,
                dao = syncMetadataDao,
                mediaCacheRepository = mediaCacheRepository,
                seenLocalCanonicalPaths = seenLocalCanonicalPaths,
                seenLocalMediaIds = seenLocalMediaIds,
                remoteCanonicalPaths = remoteCanonicalPaths,
                remoteListingAvailable = remoteListingAvailable,
                onRow = { row ->
                    if (publishQueue) {
                        markSyncProcessingItem(row, "Verificando índice…")
                    }
                },
                onRowDone = { path ->
                    checked++
                    if (publishQueue) {
                        removeActiveSyncItem(path)
                        removeFromRunQueue(path)
                    }
                    if (checked == 1 || checked % 32 == 0 || checked == rows.size) {
                        setSyncProgress(
                            SyncProgressPhase.SANITIZING_INDEX,
                            "Verificando consistência do índice…",
                            "$checked entradas conferidas.",
                            alsoUpdateLastMessage = false,
                            done = checked.coerceAtMost(total),
                            total = total,
                        )
                    }
                },
                beforeDuplicates = {
                    if (publishQueue) {
                        val left = syncMetadataDao.getAll()
                        publishProcessingQueue(
                            left.map { row ->
                                SyncQueueDisplayRow(
                                    canonicalPath = row.canonicalPath,
                                    displayName = row.displayName,
                                    statusLabel = "Aguardando verificação de duplicata…",
                                )
                            },
                            left.size,
                        )
                    }
                },
            )
        } finally {
            if (publishQueue) clearRunQueueAndActiveTransfers()
        }
    }

    private fun buildSanitizeMessage(rebuilt: Boolean, sanitized: IndexSanitizeResult): String {
        return when {
            rebuilt && sanitized.removedRows > 0 ->
                "Índice recriado após troca de pasta. Removidas ${sanitized.removedRows} entrada(s) obsoleta(s)."
            rebuilt -> "Índice recriado após troca de pasta. Sincronize para repopular a galeria."
            sanitized.removedRows > 0 ->
                "Manutenção: ${sanitized.removedRows} entrada(s) obsoleta(s) removida(s) do índice."
            else -> "Índice verificado — nada a limpar."
        }
    }

    private fun formatCoordLabel(lat: Double, lon: Double): String {
        return String.format(Locale.US, "%.2f°", lat) + ", " + String.format(Locale.US, "%.2f°", lon)
    }

    private fun restoredCloudState(row: SyncMetadataEntity): CloudSyncState {
        return when {
            row.oneDriveItemId != null && localOriginalPresent(row) -> CloudSyncState.SYNCED
            row.oneDriveItemId != null -> CloudSyncState.CLOUD_ONLY
            localOriginalPresent(row) -> CloudSyncState.LOCAL_ONLY
            else -> CloudSyncState.LOCAL_ONLY
        }
    }

    /** Nuvem + original abrível (Galeria ou cache verificado no disco). */
    private fun cloudStateAfterVerifiedLocal(row: SyncMetadataEntity, verifiedFile: File): CloudSyncState {
        if (row.oneDriveItemId == null) return row.cloudState
        if (row.cloudState == CloudSyncState.LOCAL_ONLY ||
            row.cloudState == CloudSyncState.PENDING_UPLOAD
        ) {
            return row.cloudState
        }
        if (!verifiedFile.isFile || verifiedFile.length() <= 0L) {
            return if (localOriginalPresent(row)) CloudSyncState.SYNCED else CloudSyncState.CLOUD_ONLY
        }
        return CloudSyncState.SYNCED
    }

    /**
     * Limpa [localMediaId], [localContentUri] e [cachedFilePath] que apontam para arquivos inexistentes
     * e corrige [cloudState] SYNCED fantasma (índice diz local/cache, aparelho não tem).
     */
    private suspend fun healAllStaleLocalCopyMetadata(): Boolean {
        val rows = syncMetadataDao.getAll()
        if (rows.isEmpty()) return false
        val updates = mutableListOf<SyncMetadataEntity>()
        for (row in rows) {
            val healed = healStaleLocalCopyMetadataRow(row)
            if (healed != row) updates.add(healed)
        }
        if (updates.isEmpty()) return false
        updates.chunked(ROOM_UPSERT_CHUNK).forEach { chunk ->
            upsertMetadataRows(chunk)
        }
        notifyGalleryDisplayRefresh()
        return true
    }

    private suspend fun healAndPersistStaleLocalCopyMetadata(row: SyncMetadataEntity): SyncMetadataEntity {
        val healed = healStaleLocalCopyMetadataRow(row)
        if (healed != row) {
            syncMetadataDao.upsert(healed)
        }
        return healed
    }

    private fun healStaleLocalCopyMetadataRow(row: SyncMetadataEntity): SyncMetadataEntity {
        var work = row
        var dirty = false

        if (work.localReleasedForSpace) {
            if (work.localMediaId != null || !work.localContentUri.isNullOrBlank()) {
                work = work.copy(localMediaId = null, localContentUri = null)
                dirty = true
            }
            if (!work.cachedFilePath.isNullOrBlank() && resolveViewableOriginalFile(work) == null) {
                work = work.copy(cachedFilePath = null)
                dirty = true
            }
            if (work.oneDriveItemId != null && work.cloudState != CloudSyncState.CLOUD_ONLY) {
                work = work.copy(cloudState = CloudSyncState.CLOUD_ONLY, lastError = null)
                dirty = true
            }
            return if (dirty) work else row
        }

        if (work.localMediaId != null && !localOriginalPresent(work)) {
            work = work.copy(localMediaId = null, localContentUri = null)
            dirty = true
        } else if (!work.localContentUri.isNullOrBlank()) {
            val uri = Uri.parse(work.localContentUri)
            if (!mediaDeleteRequestRouter.uriExists(appContext, uri)) {
                work = work.copy(localContentUri = null)
                dirty = true
            }
        }

        val viewableCache = resolveViewableOriginalFile(work)
        if (!work.cachedFilePath.isNullOrBlank() && viewableCache == null) {
            work = work.copy(cachedFilePath = null)
            dirty = true
        } else if (work.cachedFilePath.isNullOrBlank() && viewableCache != null) {
            work = work.copy(cachedFilePath = viewableCache.absolutePath)
            dirty = true
        }

        val hasLocal = localOriginalPresent(work)
        val hasCache = resolveViewableOriginalFile(work) != null
        if (work.oneDriveItemId != null &&
            work.cloudState == CloudSyncState.SYNCED &&
            !hasLocal &&
            !hasCache &&
            work.pendingDeleteTarget == PendingDeleteTarget.NONE
        ) {
            work = work.copy(cloudState = CloudSyncState.CLOUD_ONLY, lastError = null)
            dirty = true
        }

        return if (dirty) work else row
    }

    private suspend fun sweepTransientErrorsAfterSuccessfulSync() {
        syncMetadataDao.getRowsWithLastError().forEach { row ->
            val msg = row.lastError ?: return@forEach
            if (!isTransientNetworkMessage(msg)) return@forEach
            syncMetadataDao.upsert(
                row.copy(
                    lastError = null,
                    cloudState = if (row.cloudState == CloudSyncState.ERROR) {
                        restoredCloudState(row)
                    } else {
                        row.cloudState
                    },
                ),
            )
        }
    }

    private fun isComposeScopeCancellation(error: Throwable): Boolean {
        val msg = error.message?.lowercase().orEmpty()
        return msg.contains("left the composition") || msg.contains("scope left")
    }

    private fun isTransientNetworkMessage(message: String): Boolean {
        val lower = message.lowercase()
        return lower.contains("unable to resolve host") ||
            lower.contains("graph.microsoft.com") ||
            lower.contains("failed to connect") ||
            lower.contains("network is unreachable") ||
            lower.contains("timeout") ||
            lower.contains("offline") ||
            lower.contains("sem conexão") ||
            lower.contains("wi‑fi") ||
            lower.contains("wifi")
    }

    private fun parseGraphTime(value: String): Long? {
        return runCatching { java.time.Instant.parse(value).epochSecond }.getOrNull()
    }

    private data class RemoteListingSnapshot(
        val fileCount: Int,
        val incremental: Boolean,
        val changedCount: Int,
        val unresolvedDeltaSkips: Int = 0,
        val supplementalFromRecursive: Int = 0,
    )

    private var fullListingSeen: Boolean = false

    private suspend fun indexedRemoteFile(path: String): RemoteDriveFile? {
        val row = syncMetadataDao.getByCanonicalPath(path) ?: return null
        val remoteId = row.oneDriveItemId?.takeIf { it.isNotBlank() } ?: return null
        if (fullListingSeen && !remoteListingSeenDao.contains(path)) return null
        return RemoteDriveFile(
            itemId = remoteId,
            name = row.displayName,
            canonicalPath = row.canonicalPath,
            modifiedAtEpoch = row.remoteModifiedAt,
            sizeBytes = row.remoteSizeBytes,
            quickXorHash = row.remoteQuickXorHash,
        )
    }

    private suspend fun remotePathsFromListing(): Set<String> {
        val paths = HashSet<String>()
        var after = ""
        while (true) {
            val page = if (fullListingSeen) {
                remoteListingSeenDao.pathPageAfter(after, ROOM_UPSERT_CHUNK)
            } else {
                syncMetadataDao.getRemotePathPageAfter(after, ROOM_UPSERT_CHUNK)
            }
            if (page.isEmpty()) break
            paths.addAll(page)
            after = page.last()
            if (page.size < ROOM_UPSERT_CHUNK) break
        }
        return paths
    }

    private suspend fun localCopyPathsFromIndex(): Set<String> {
        val paths = HashSet<String>()
        var after = ""
        while (true) {
            val page = syncMetadataDao.getLocalCopyPageAfter(after, ROOM_UPSERT_CHUNK)
            if (page.isEmpty()) break
            page.forEach { paths.add(it.canonicalPath) }
            after = page.last().canonicalPath
            if (page.size < ROOM_UPSERT_CHUNK) break
        }
        return paths
    }

    private suspend fun cloudOnlyRemoteIfNeeded(
        row: SyncMetadataEntity,
        onDevicePaths: Set<String>,
    ): RemoteDriveFile? {
        val remote = indexedRemoteFile(row.canonicalPath) ?: return null
        val needsRegister = shouldRegisterCloudOnlyItem(
            path = row.canonicalPath,
            remote = remote,
            existing = row,
            onDevicePaths = onDevicePaths,
            userDeletedPaths = userDeletedPaths,
        )
        val needsFinish = cloudOnlyItemStillNeedsFinish(
            path = row.canonicalPath,
            existing = row,
            onDevicePaths = onDevicePaths,
            userDeletedPaths = userDeletedPaths,
            thumbnailMissing = rowNeedsThumbnailPrefetch(row),
        )
        return if (needsRegister || needsFinish) remote else null
    }

    private suspend fun countCloudOnlyWork(onDevicePaths: Set<String>): Int {
        var count = 0
        var after = ""
        while (true) {
            val page = syncMetadataDao.getCloudOnlyPageAfter(after, ROOM_UPSERT_CHUNK)
            if (page.isEmpty()) break
            for (row in page) {
                if (cloudOnlyRemoteIfNeeded(row, onDevicePaths) != null) count++
            }
            after = page.last().canonicalPath
            if (page.size < ROOM_UPSERT_CHUNK) break
        }
        return count
    }

    private inner class CloudOnlyWorkFeed(
        private val onDevicePaths: Set<String>,
    ) {
        private val mutex = Mutex()
        private var after = ""
        private val buffer = ArrayDeque<Pair<String, RemoteDriveFile>>()
        private var exhausted = false

        suspend fun next(): Pair<String, RemoteDriveFile>? = mutex.withLock {
            while (buffer.isEmpty() && !exhausted) {
                val page = syncMetadataDao.getCloudOnlyPageAfter(after, ROOM_UPSERT_CHUNK)
                if (page.isEmpty()) {
                    exhausted = true
                    break
                }
                for (row in page) {
                    val remote = cloudOnlyRemoteIfNeeded(row, onDevicePaths) ?: continue
                    buffer.add(row.canonicalPath to remote)
                }
                after = page.last().canonicalPath
                if (page.size < ROOM_UPSERT_CHUNK) exhausted = true
            }
            buffer.removeFirstOrNull()
        }
    }

    private suspend fun forgetRemovedRemoteKeys(keys: List<String>) {
        for (key in keys) {
            val row = syncMetadataDao.getByOneDriveId(key) ?: syncMetadataDao.getByCanonicalPath(key)
            if (row == null) continue
            if (row.canonicalPath in userDeletedPaths) continue
            // Só anota o aviso. A cópia do celular só sai depois da consulta confirmar que o item sumiu.
            remoteRemovedCanonicalPaths.add(row.canonicalPath)
        }
    }

    /**
     * Arquivo que já estava na nuvem e sumiu de lá também sai do aparelho.
     * Foto que nunca foi enviada continua candidata a upload.
     */
    private suspend fun applyCloudDeletionsToDevice(unresolvedDeltaSkips: Int) {
        if (!cloudListingFinishedCleanly()) return
        if (!networkMonitor.isOnline()) return
        val candidates = LinkedHashMap<String, SyncMetadataEntity>()
        var syncedLocalCopies = 0
        var after = ""
        while (true) {
            val page = syncMetadataDao.getLocalCopyPageAfter(after, ROOM_UPSERT_CHUNK)
            if (page.isEmpty()) break
            for (row in page) {
                if (rowWasOnCloud(row)) syncedLocalCopies++
                if (row.canonicalPath in userDeletedPaths) continue
                val pendingLocal = row.pendingDeleteTarget == PendingDeleteTarget.LOCAL
                val removedInDelta = row.canonicalPath in remoteRemovedCanonicalPaths
                val missingFromFullList = fullListingSeen &&
                    unresolvedDeltaSkips == 0 &&
                    rowWasOnCloud(row) &&
                    !remoteListingSeenDao.contains(row.canonicalPath)
                if (pendingLocal || removedInDelta || missingFromFullList) {
                    candidates[row.canonicalPath] = row
                }
            }
            after = page.last().canonicalPath
            if (page.size < ROOM_UPSERT_CHUNK) break
        }
        if (candidates.isEmpty()) return
        val confirmed = ArrayList<SyncMetadataEntity>()
        for (row in candidates.values) {
            awaitGalleryUseBeforeNextSyncFile()
            ensureSyncMayContinue()
            if (!networkMonitor.isOnline()) return
            val gone = cloudCopyConfirmedGone(row)
            if (gone == false && row.pendingDeleteTarget == PendingDeleteTarget.LOCAL) {
                syncMetadataDao.upsert(
                    row.copy(
                        pendingDeleteTarget = PendingDeleteTarget.NONE,
                        cloudState = CloudSyncState.SYNCED,
                    ),
                )
            }
            if (mayDeleteLocalCopyAfterCloudCheck(listingFinished = true, cloudCopyConfirmedGone = gone)) {
                confirmed.add(row)
            }
        }
        if (confirmed.isEmpty()) return
        if (cloudDeleteBatchLooksUnsafe(confirmed.size, syncedLocalCopies)) {
            setSyncProgress(
                SyncProgressPhase.LISTING_REMOTE,
                "Exclusão no aparelho adiada",
                "Muitos arquivos sumiram da nuvem de uma vez. Nada foi apagado no celular.",
                alsoUpdateLastMessage = true,
            )
            return
        }
        for (row in confirmed) {
            syncMetadataDao.upsert(
                row.copy(
                    pendingDeleteTarget = PendingDeleteTarget.LOCAL,
                    lastError = null,
                ),
            )
        }
        notifyGalleryDisplayRefresh()
        deleteLocalMediaForRows(confirmed)
        var removedAny = false
        for (row in confirmed) {
            val current = syncMetadataDao.getByCanonicalPath(row.canonicalPath) ?: continue
            val stillOnDevice = current.localMediaId?.let { localMediaRepository.findById(it) } != null ||
                localContentUri(current)?.let { mediaDeleteRequestRouter.uriExists(appContext, it) } == true
            if (stillOnDevice) continue
            mediaCacheRepository.deleteCached(row.canonicalPath)
            syncMetadataDao.deleteByCanonicalPath(row.canonicalPath)
            removedAny = true
        }
        if (removedAny) {
            syncPreferences.extendMediaLibraryWatchSuppression(
                SyncPreferences.MEDIA_LIBRARY_SUPPRESS_AFTER_LOCAL_RELEASE_MS,
            )
            notifyGalleryDisplayRefresh()
        }
    }

    private fun cloudListingFinishedCleanly(): Boolean {
        if (!usesCloudApi()) return true
        val incomplete = if (usesDropbox()) {
            dropboxRepository.listingWillResume()
        } else {
            oneDriveRepository.listingWillResume()
        }
        return !incomplete
    }

    /**
     * true = a nuvem confirmou que o item sumiu.
     * false = o item ainda existe.
     * null = a consulta falhou; não apaga no celular.
     */
    private suspend fun cloudCopyConfirmedGone(row: SyncMetadataEntity): Boolean? {
        if (!usesCloudApi()) return null
        val remoteId = row.oneDriveItemId?.takeIf { it.isNotBlank() }
        if (remoteId != null) {
            val byId = if (usesDropbox()) {
                dropboxRepository.getRemoteFileById(remoteId, row.canonicalPath)
            } else {
                oneDriveRepository.getRemoteDriveFileByItemId(remoteId, row.canonicalPath)
            }
            when {
                byId.isSuccess && byId.getOrNull() != null -> {
                    indexRemoteFilesFoundDuringListing(listOf(byId.getOrNull()!!))
                    return false
                }
                byId.isSuccess && usesDropbox() -> Unit
                byId.isFailure && cloudLookupMissing(byId.exceptionOrNull()) -> Unit
                else -> return null
            }
        }
        val byPath = if (usesDropbox()) {
            dropboxRepository.lookupRemoteFile(row.canonicalPath)
        } else {
            oneDriveRepository.lookupRemoteFileAtCanonicalPath(row.canonicalPath)
        }
        if (byPath.isFailure) return null
        val found = byPath.getOrNull()
        if (found != null) {
            indexRemoteFilesFoundDuringListing(listOf(found))
            return false
        }
        return true
    }

    private fun cloudLookupMissing(error: Throwable?): Boolean {
        var current = error
        while (current != null) {
            if (current is retrofit2.HttpException && current.code() == 404) return true
            val message = current.message.orEmpty().lowercase()
            if (message.contains("itemnotfound") || message.contains("not_found")) return true
            current = current.cause
        }
        return false
    }

    private suspend fun listRemoteFiles(
        userInitiated: Boolean = false,
        estimatedTotal: Int = 0,
        publishListingProgress: Boolean = false,
    ): Result<RemoteListingSnapshot> {
        val resumeListing = if (usesDropbox()) {
            dropboxRepository.listingWillResume()
        } else if (usesCloudApi()) {
            oneDriveRepository.listingWillResume()
        } else {
            false
        }
        if (!resumeListing) {
            remoteListingSeenDao.clear()
            remoteRemovedCanonicalPaths.clear()
        }
        val onListed: (suspend (Int, List<com.onegallery.sync.data.cloud.RemoteCloudFile>) -> Unit) =
            { listed, files ->
                awaitGalleryUseBeforeNextSyncFile()
                if (publishListingProgress) {
                    val total = maxOf(estimatedTotal, listed, 1)
                    setSyncProgress(
                        SyncProgressPhase.LISTING_REMOTE,
                        "Listando pasta no ${cloudServiceName()}…",
                        "$listed arquivo(s) encontrados na nuvem.",
                        alsoUpdateLastMessage = false,
                        done = listed.coerceAtMost(total),
                        total = total,
                    )
                }
                indexRemoteFilesFoundDuringListing(files.map { it.toRemoteDriveFile() })
            }
        val onRemoved: (suspend (List<String>) -> Unit) = { keys -> forgetRemovedRemoteKeys(keys) }
        return when (syncPreferences.syncMode) {
            SyncMode.ONEDRIVE_LOCAL_MIRROR -> localMirrorRepository.listMirrorFiles().map { files ->
                onListed?.invoke(files.size, files.map { it.toRemoteCloudFile() })
                RemoteListingSnapshot(fileCount = files.size, incremental = false, changedCount = files.size)
            }
            SyncMode.ONEDRIVE_FOLDER -> saOneDriveRepository.listMirrorFiles().map { files ->
                onListed?.invoke(files.size, files.map { it.toRemoteCloudFile() })
                RemoteListingSnapshot(fileCount = files.size, incremental = false, changedCount = files.size)
            }
            SyncMode.ONEDRIVE_GRAPH, SyncMode.DROPBOX -> {
                val backend = cloudSyncBackendRegistry.activeApiBackend()
                    ?: return Result.failure(IllegalStateException("Backend de nuvem indisponível"))
                val forceRecursive = if (usesDropbox()) {
                    syncPreferences.forceRemoteFullListingOnce && !resumeListing
                } else {
                    !resumeListing && (
                        syncPreferences.forceRemoteFullListingOnce ||
                            oneDriveRepository.shouldForceRecursiveRemoteListing(
                                indexRowCount = syncMetadataDao.countAll(),
                                userInitiated = userInitiated,
                            )
                        )
                }
                if (forceRecursive && syncPreferences.forceRemoteFullListingOnce) {
                    if (usesDropbox()) {
                        dropboxRepository.resetRemoteListingState()
                    } else {
                        oneDriveRepository.resetRemoteListingState()
                    }
                }
                backend.listRemoteFiles(emptyList(), forceRecursive, onListed, onRemoved).map { listing ->
                    RemoteListingSnapshot(
                        fileCount = if (listing.incremental) listing.deltaChangeCount else remoteListingSeenDao.count(),
                        incremental = listing.incremental,
                        changedCount = listing.deltaChangeCount,
                        unresolvedDeltaSkips = listing.unresolvedDeltaSkips,
                        supplementalFromRecursive = listing.supplementalFromRecursive,
                    )
                }
            }
            SyncMode.LOCAL_ONLY -> Result.success(
                RemoteListingSnapshot(fileCount = 0, incremental = false, changedCount = 0),
            )
        }
    }

    /** Grava no índice o arquivo que a listagem acabou de encontrar. Miniatura, data e GPS ficam para o passo seguinte. */
    private suspend fun indexRemoteFilesFoundDuringListing(files: List<RemoteDriveFile>) {
        if (files.isEmpty()) return
        val rows = ArrayList<SyncMetadataEntity>(files.size)
        val seen = ArrayList<RemoteListingSeenEntity>(files.size)
        val existingByPath = HashMap<String, SyncMetadataEntity>(files.size)
        files.map { it.canonicalPath }.distinct().chunked(ROOM_UPSERT_CHUNK).forEach { chunk ->
            syncMetadataDao.getByCanonicalPaths(chunk).forEach { row ->
                existingByPath[row.canonicalPath] = row
            }
        }
        for (remote in files) {
            val path = remote.canonicalPath
            if (path in userDeletedPaths) continue
            seen.add(RemoteListingSeenEntity(path))
            val existing = existingByPath[path]
            if (existing == null) {
                val created = registerOneCloudOnlyItem(path, remote, emptyMap()).row ?: continue
                rows.add(created)
                continue
            }
            val replaced = remoteCloudIdentityChanged(existing, remote)
            val remoteEpoch = remoteEpochSeconds(remote.modifiedAtEpoch)
            val linked = existing.oneDriveItemId == remote.itemId &&
                existing.remoteQuickXorHash == remote.quickXorHash &&
                existing.remoteSizeBytes == remote.sizeBytes &&
                existing.remoteModifiedAt == remoteEpoch
            if (linked && !replaced) continue
            rows.add(
                existing.copy(
                    displayName = if (existing.localMediaId == null) remote.name else existing.displayName,
                    oneDriveItemId = remote.itemId,
                    remoteModifiedAt = remoteEpoch,
                    remoteQuickXorHash = remote.quickXorHash,
                    remoteSizeBytes = remote.sizeBytes,
                    cloudState = if (existing.localMediaId == null) {
                        CloudSyncState.CLOUD_ONLY
                    } else {
                        existing.cloudState
                    },
                    lastError = null,
                    localCaptureTimeProbed = if (replaced && existing.localMediaId == null) {
                        false
                    } else {
                        existing.localCaptureTimeProbed
                    },
                    localGpsProbed = if (replaced && existing.localMediaId == null) false else existing.localGpsProbed,
                    capturedAtSeconds = if (replaced && existing.localMediaId == null) null else existing.capturedAtSeconds,
                    latitude = if (replaced && existing.localMediaId == null) null else existing.latitude,
                    longitude = if (replaced && existing.localMediaId == null) null else existing.longitude,
                    locationLabel = if (replaced && existing.localMediaId == null) null else existing.locationLabel,
                ),
            )
        }
        if (seen.isNotEmpty()) remoteListingSeenDao.insertAll(seen)
        if (rows.isEmpty()) return
        rows.chunked(ROOM_UPSERT_CHUNK).forEach { chunk -> upsertMetadataRows(chunk) }
        scheduleGalleryDisplayRefreshCoalesced()
    }

    private suspend fun uploadLocalFile(
        canonicalPath: String,
        sourceFile: File,
        mimeType: String?,
        displayName: String,
        operationLabel: String,
    ): Result<String> {
        val onProgress: ((Long, Long?) -> Unit)? =
            if (usesCloudApi()) {
                val job = coroutineContext[Job]
                { done, total ->
                    if (shouldCancelActiveSyncTransfer(job)) {
                        job?.cancel(CancellationException("Sincronismo cancelado."))
                    } else {
                        upsertActiveSyncItem(
                            ActiveSyncItem(
                                canonicalPath = canonicalPath,
                                displayName = displayName,
                                operationLabel = operationLabel,
                                bytesCompleted = done,
                                totalBytes = total,
                                showTransferProgress = true,
                            ),
                        )
                    }
                }
            } else {
                null
            }
        return when (syncPreferences.syncMode) {
            SyncMode.ONEDRIVE_LOCAL_MIRROR -> localMirrorRepository.uploadLocalFile(canonicalPath, sourceFile, mimeType)
            SyncMode.ONEDRIVE_FOLDER -> saOneDriveRepository.uploadLocalFile(canonicalPath, sourceFile, mimeType)
            SyncMode.ONEDRIVE_GRAPH, SyncMode.DROPBOX -> {
                val backend = cloudSyncBackendRegistry.activeApiBackend()
                    ?: return Result.failure(IllegalStateException("Backend de nuvem indisponível"))
                backend.uploadLocalFile(canonicalPath, sourceFile, mimeType, onProgress)
            }
            SyncMode.LOCAL_ONLY -> Result.failure(IllegalStateException("Sem nuvem"))
        }
    }

    private suspend fun downloadRemoteFile(
        remoteId: String,
        target: File,
        canonicalPath: String,
        displayName: String,
        operationLabel: String,
        honorSyncCancel: Boolean = true,
        updateSyncUi: Boolean = true,
        useSimpleStreamDownload: Boolean = false,
    ): Result<Unit> {
        val onProgress: ((Long, Long?) -> Unit)? =
            if (updateSyncUi && usesCloudApi()) {
                val job = coroutineContext[Job]
                { done, total ->
                    if (honorSyncCancel && shouldCancelActiveSyncTransfer(job)) {
                        job?.cancel(CancellationException("Sincronismo cancelado."))
                    } else {
                        upsertActiveSyncItem(
                            ActiveSyncItem(
                                canonicalPath = canonicalPath,
                                displayName = displayName,
                                operationLabel = operationLabel,
                                bytesCompleted = done,
                                totalBytes = total,
                                showTransferProgress = true,
                            ),
                        )
                    }
                }
            } else {
                null
            }
        return when (syncPreferences.syncMode) {
            SyncMode.ONEDRIVE_LOCAL_MIRROR -> localMirrorRepository.downloadToFile(remoteId, target)
            SyncMode.ONEDRIVE_FOLDER -> saOneDriveRepository.downloadToFile(remoteId, target)
            SyncMode.ONEDRIVE_GRAPH, SyncMode.DROPBOX -> {
                val backend = cloudSyncBackendRegistry.activeApiBackend()
                    ?: return Result.failure(IllegalStateException("Backend de nuvem indisponível"))
                if (useSimpleStreamDownload) {
                    backend.downloadItemContentToFile(remoteId, target)
                } else {
                    backend.downloadToFile(remoteId, target, onProgress)
                }
            }
            SyncMode.LOCAL_ONLY -> Result.failure(IllegalStateException("Sem nuvem"))
        }
    }

    private suspend fun deleteRemoteFile(remoteId: String): Result<Unit> {
        return when (syncPreferences.syncMode) {
            SyncMode.ONEDRIVE_LOCAL_MIRROR -> localMirrorRepository.deleteRemote(remoteId)
            SyncMode.ONEDRIVE_FOLDER -> saOneDriveRepository.deleteRemote(remoteId)
            SyncMode.ONEDRIVE_GRAPH, SyncMode.DROPBOX -> {
                val backend = cloudSyncBackendRegistry.activeApiBackend()
                    ?: return Result.failure(IllegalStateException("Backend de nuvem indisponível"))
                backend.deleteRemoteItem(remoteId)
            }
            SyncMode.LOCAL_ONLY -> Result.success(Unit)
        }
    }

    private inner class SyncCoordinatorThumbnailSyncHost :
        ThumbnailPrefetchHost,
        ThumbnailPostSyncHost,
        ThumbnailSyncPipelineHost,
        SyncGalleryThumbnailEngineHost {
        override suspend fun runCompleteThumbnailPrefetchBeforeMetadata(): Int =
            this@SyncCoordinator.runCompleteThumbnailPrefetchBeforeMetadata()

        override suspend fun runMissingThumbnailPrefetchUnified(
            rows: List<SyncMetadataEntity>,
            progressHeadline: String,
            publishUi: Boolean,
            localSourcesOnly: Boolean,
            cloudSourcesOnly: Boolean,
        ): Int = runMissingThumbnailPrefetch(
            rows = rows,
            honorSyncCancel = true,
            parallelSlots = ThumbnailPrefetchRunner.adaptiveParallelSlots(PARALLEL_THUMBNAILS),
            localSourcesOnly = localSourcesOnly,
            cloudSourcesOnly = cloudSourcesOnly,
            progressHeadline = progressHeadline,
            publishUi = publishUi,
        )
        override val thumbnailPrefetchBlocking get() = this@SyncCoordinator.thumbnailPrefetchBlocking

        override fun isSyncCancelRequested(): Boolean = syncCancelRequested.get()

        override suspend fun ensureNotCancelled() = this@SyncCoordinator.ensureNotCancelled()

        override suspend fun ensureSyncMayContinue() = this@SyncCoordinator.ensureSyncMayContinue()

        override suspend fun awaitGalleryUseBeforeNextSyncFile() =
            this@SyncCoordinator.awaitGalleryUseBeforeNextSyncFile()

        override fun shouldPublishSyncActivityUi(): Boolean =
            this@SyncCoordinator.shouldPublishSyncActivityUi()

        override suspend fun publishFullPendingThumbnailQueueToUi(): Int =
            this@SyncCoordinator.publishFullPendingThumbnailQueueToUi()

        override suspend fun trimThumbnailRunQueueUi(): Int =
            this@SyncCoordinator.trimThumbnailRunQueueUi()

        override suspend fun publishThumbnailBatchAtFront(batch: List<SyncMetadataEntity>): Int =
            this@SyncCoordinator.publishThumbnailBatchAtFront(batch)

        override fun upsertActiveSyncItem(item: ActiveSyncItem, force: Boolean) {
            this@SyncCoordinator.upsertActiveSyncItem(item, force)
        }

        override fun removeActiveSyncItem(canonicalPath: String) {
            this@SyncCoordinator.removeActiveSyncItem(canonicalPath)
        }

        override fun removeFromRunQueue(canonicalPath: String) {
            this@SyncCoordinator.removeFromRunQueue(canonicalPath)
        }

        override suspend fun setSyncProgress(
            phase: SyncProgressPhase,
            headline: String,
            detail: String,
            alsoUpdateLastMessage: Boolean,
        ) {
            this@SyncCoordinator.setSyncProgress(phase, headline, detail, alsoUpdateLastMessage)
        }

        override suspend fun setSyncProgress(
            phase: SyncProgressPhase,
            headline: String,
            detail: String,
            alsoUpdateLastMessage: Boolean,
            done: Int?,
            total: Int?,
        ) {
            this@SyncCoordinator.setSyncProgress(
                phase,
                headline,
                detail,
                alsoUpdateLastMessage,
                done,
                total,
            )
        }

        override suspend fun ensureThumbnailOverallProgress() =
            this@SyncCoordinator.ensureThumbnailOverallProgress()

        override fun thumbnailOverallDone(): Int = thumbnailOverallDone.get()

        override fun thumbnailOverallTotal(): Int = thumbnailOverallTotal

        override fun thumbnailOverallProgressDetail(): String =
            this@SyncCoordinator.thumbnailOverallProgressDetail()

        override fun markThumbnailOverallItemDone() =
            this@SyncCoordinator.markThumbnailOverallItemDone()

        override suspend fun missingThumbnailCountForProgress(): Int =
            galleryThumbnailIndex.countMissing()

        override fun thumbnailOperationLabel(row: SyncMetadataEntity): String =
            GalleryThumbnailLabels.operationLabel(row, cloudServiceName())

        override fun activeSyncProgressCallback(
            row: SyncMetadataEntity,
            operationLabel: String,
        ): ((Long, Long?) -> Unit)? =
            this@SyncCoordinator.activeSyncProgressCallback(row, operationLabel)

        override fun thumbnailPrefetchProgressDetailSuffix(
            localSourcesOnly: Boolean,
            cloudSourcesOnly: Boolean,
        ): String = GalleryThumbnailLabels.prefetchProgressDetailSuffix(
            localSourcesOnly,
            cloudSourcesOnly,
            cloudServiceName(),
        )

        override suspend fun ensureThumbnailCached(
            canonicalPath: String,
            onProgress: ((Long, Long?) -> Unit)?,
            lightweightPrefetch: Boolean,
            localSourcesOnly: Boolean,
            cloudSourcesOnly: Boolean,
            cloudVideoAggressive: Boolean,
        ): Result<File?> = galleryThumbnailService.ensureThumbnailCached(
            canonicalPath,
            onProgress,
            lightweightPrefetch = lightweightPrefetch,
            localSourcesOnly = localSourcesOnly,
            cloudSourcesOnly = cloudSourcesOnly,
            cloudVideoAggressive = cloudVideoAggressive,
            decodeVideoFrames = false,
        )

        override fun rowHasGalleryThumbnail(row: SyncMetadataEntity): Boolean =
            galleryThumbnailService.rowHasGalleryThumbnail(row)

        override fun incrementThumbnailFailure(canonicalPath: String) {
            syncPreferences.incrementThumbnailFailure(canonicalPath)
        }

        override fun classifyImpossibleThumbnailIfReady(row: SyncMetadataEntity) {
            if (!galleryThumbnailService.readyToClassifyImpossible(row)) return
            galleryThumbnailService.persistMinimalPlaceholderThumbnail(row)
            syncPreferences.clearThumbnailFailure(row.canonicalPath)
            thumbPrefetchAttemptsThisSession.remove(row.canonicalPath)
        }

        override fun recordThumbPrefetchAttempt(canonicalPath: String) {
            thumbPrefetchAttemptsThisSession.merge(canonicalPath, 1) { left, _ -> left + 1 }
        }

        override fun clearThumbPrefetchAttempt(canonicalPath: String) {
            thumbPrefetchAttemptsThisSession.remove(canonicalPath)
        }

        override suspend fun countIndexedMissingThumbnails(): Int =
            galleryThumbnailIndex.countMissing()

        override suspend fun buildMissingThumbnailBatch(batchSize: Int): List<SyncMetadataEntity> =
            galleryThumbnailIndex.buildMissingBatch(batchSize)

        override suspend fun warmLocalItemsForThumbnailPass() =
            this@SyncCoordinator.warmLocalItemsForThumbnailPass()

        override fun onBulkThumbnailPrefetchDepthChanged(delta: Int) {
            bulkThumbnailPrefetchDepth.addAndGet(delta)
        }

        override fun refreshThumbnailPrefetchUiFlag() =
            this@SyncCoordinator.refreshThumbnailPrefetchUiFlag()

        override fun isRunQueueEmpty(): Boolean = _state.value.runQueue.isEmpty()

        override suspend fun flushPendingAlbumCoverRevisions() =
            this@SyncCoordinator.flushPendingAlbumCoverRevisions()

        override fun cancelBulkGalleryDisplayRefreshJob() {
            bulkGalleryDisplayRefreshJob?.cancel()
            bulkGalleryDisplayRefreshJob = null
        }

        override suspend fun notifyGalleryDisplayRefresh() =
            this@SyncCoordinator.notifyGalleryDisplayRefresh()

        override suspend fun refreshThumbnailCacheStats(force: Boolean) =
            this@SyncCoordinator.refreshThumbnailCacheStats(force)

        override suspend fun clearRunQueueAndActiveTransfers() =
            this@SyncCoordinator.clearRunQueueAndActiveTransfers()

        override suspend fun giveUpStubbornThumbnailsBatch(maxItems: Int): Int =
            this@SyncCoordinator.giveUpStubbornThumbnailsBatch(maxItems)

        override fun longTaskWaitPublishesUi(): Boolean =
            this@SyncCoordinator.longTaskWaitPublishesUi()

        override fun clearActiveSyncItems() = this@SyncCoordinator.clearActiveSyncItems()

        override suspend fun ensureAllLocalMediaPresentInIndex() =
            this@SyncCoordinator.ensureAllLocalMediaPresentInIndex()

        override suspend fun <T> withThumbnailPrefetchUi(block: suspend () -> T): T =
            this@SyncCoordinator.withThumbnailPrefetchUi(block)

        override suspend fun runMissingThumbnailPrefetch(
            rows: List<SyncMetadataEntity>,
            honorSyncCancel: Boolean,
            parallelSlots: Int,
            localSourcesOnly: Boolean,
            cloudSourcesOnly: Boolean,
            progressHeadline: String,
            publishUi: Boolean,
        ): Int = this@SyncCoordinator.runMissingThumbnailPrefetch(
            rows,
            honorSyncCancel,
            parallelSlots,
            localSourcesOnly,
            cloudSourcesOnly,
            progressHeadline,
            publishUi,
        )

        override fun isOnline(): Boolean = networkMonitor.isOnline()

        override fun isOneDriveGraphMode(): Boolean =
            syncPreferences.syncMode.usesCloudApi()

        override fun cloudServiceName(): String =
            this@SyncCoordinator.cloudServiceName()
    }

    private companion object {
        const val GALLERY_METADATA_DEBOUNCE_MS = 450L
        const val LIBRARY_CHANGE_INDEX_DEBOUNCE_MS = 400L
        const val LIBRARY_CHANGE_INDEX_RETRY_MS = 1_500L
        const val GALLERY_METADATA_DEBOUNCE_DURING_PREFETCH_MS = 20_000L
        /** Enquanto o sync grava o índice, a grade não remonta a cada lote (evita “fechar ou aguardar”). */
        const val GALLERY_METADATA_DEBOUNCE_DURING_SYNC_MS = 4_000L
        const val RUN_QUEUE_UI_COALESCE_MS = 250L
        const val INDEX_STATS_SAMPLE_MS = 20_000L
        const val INDEX_STATS_OPEN_DEFER_MS = 8_000L
        /** Espera Coil gravar JPEG antes de reindexar miniaturas na grade. */
        const val GALLERY_DISPLAY_REFRESH_AFTER_SCROLL_MS = 450L
        const val THUMB_BACKGROUND_MAX_TOTAL_PER_PASS = 800
        const val THUMB_BACKGROUND_CONTINUE_PASSES = 6
        /** Com o interruptor de preparar a galeria, cada leva anda mais antes de contar de novo. */
        const val THUMB_PREPARE_GALLERY_MAX_PER_PASS = 2_000
        const val BACKGROUND_THUMB_PREFETCH_INITIAL_DELAY_MS = 600L
        const val BACKGROUND_THUMB_PREFETCH_RETRY_DELAY_MS = 1_200L
        const val SYNC_WAIT_STATUS_REFRESH_MS = 400L
        const val THUMB_MAX_FAILURE_ATTEMPTS = 5
        const val THUMB_MAX_FAILURE_ATTEMPTS_VIDEO = 5
        /** Depois do sync completo, o próximo sync agendado tenta o vídeo estas vezes. */
        const val THUMB_VIDEO_SCHEDULED_RETRY_ATTEMPTS = 3
        /** Por item na fila de miniaturas (fotos locais / JPEG rápido). */
        const val THUMB_PREFETCH_ITEM_TIMEOUT_MS = 30_000L
        /** MediaStore / retriever em MP4 local durante prefetch. */
        const val THUMB_PREFETCH_LOCAL_VIDEO_TIMEOUT_MS = 75_000L
        /** Leva mista: aparelho + Graph/amostra parcial no mesmo item. */
        const val THUMB_PREFETCH_VIDEO_TIMEOUT_MS = 120_000L
        /** Evita milhares de coroutines e fila “congelada” após os primeiros itens. */
        const val THUMB_PREFETCH_RUN_CHUNK = 40
        /** Depois disso o item sai da leva nesta sessão (grade tenta de novo sob demanda). */
        const val THUMB_PREFETCH_MAX_SESSION_ATTEMPTS = 8
        /** Lista na tela Sync — evita OOM com dezenas de milhares pendentes. */
        const val THUMB_RUN_QUEUE_UI_CAP = 48
        const val GPS_RUN_QUEUE_UI_CAP = 1_500
        /** Nomes visíveis ao registrar itens só na nuvem. O contador usa o total e vai caindo. */
        const val CLOUD_ONLY_RUN_QUEUE_UI_CAP = 1_500
        const val PARALLEL_THUMB_PREFETCH = 8
        const val CLOUD_THUMB_FETCH_TIMEOUT_MS = 25_000L
        /** Graph + amostras parciais para frame (cauda/início). */
        const val CLOUD_VIDEO_THUMB_FETCH_TIMEOUT_MS = 90_000L
        const val CLOUD_VIDEO_ON_DEMAND_FETCH_TIMEOUT_MS = 180_000L
        const val CLOUD_VIDEO_THUMB_TAIL_MAX_BYTES = 48L * 1024L * 1024L
        const val CLOUD_VIDEO_ON_DEMAND_TAIL_MAX_BYTES = 96L * 1024L * 1024L
        const val CLOUD_VIDEO_THUMB_HEAD_MAX_BYTES = 24L * 1024L * 1024L
        /** Vídeos pequenos na nuvem: baixa inteiro e extrai frame (mais confiável que trecho). */
        const val CLOUD_VIDEO_FULL_FETCH_MAX_BYTES = 25L * 1024L * 1024L
        const val CLOUD_VIDEO_ON_DEMAND_FULL_FETCH_MAX_BYTES = 120L * 1024L * 1024L
        const val POST_UPLOAD_VIDEO_THUMB_ATTEMPTS = 5
        const val POST_UPLOAD_VIDEO_THUMB_RETRY_DELAY_MS = 6_000L
        const val POST_UPLOAD_THUMB_REFRESH_TIMEOUT_MS = 45_000L
        const val CLOUD_THUMB_PREFETCH_MAX_PER_PASS = 2_000
        const val ACTIVE_ITEM_PROGRESS_MIN_INTERVAL_MS = 280L
        const val NOTIFICATION_STATUS_MIN_INTERVAL_MS = 400L
        const val THUMB_NOTIFICATION_PERCENT_STEP = 12
        const val GALLERY_OPEN_THUMB_BATCH = 32
        const val GALLERY_OPEN_THUMB_MAX_PER_PASS = 64
        const val ALBUM_COVER_REVISION_COALESCE_MS = 280L
        const val GALLERY_DISPLAY_REFRESH_COALESCE_MS = 2_000L
        const val GALLERY_DISPLAY_REFRESH_DURING_PREFETCH_MS = 20_000L
        /** Após a primeira janela da galeria ficar pintada, antes de enfileirar sync automático. */
        const val GALLERY_AUTO_SYNC_DELAY_AFTER_USABLE_MS = 25_000L
        const val THUMBNAIL_STATS_MIN_REFRESH_MS = 8_000L
        const val GPS_BACKFILL_ROUNDS = 8
        /** Indexação manual (mapa): varre a biblioteca inteira em várias levas. */
        const val GPS_BACKFILL_MANUAL_ROUNDS = 48
        const val GPS_LOCAL_BATCH = 500
        const val GPS_CLOUD_BATCH = 500
        const val PARALLEL_UPLOADS = 5
        /** Evita envio infinito na UI se a rede/Graph travar. */
        const val UPLOAD_SINGLE_FILE_TIMEOUT_MS = 45L * 60L * 1000L
        /** Downloads Graph / decode local em paralelo por leva. */
        const val PARALLEL_THUMBNAILS = 8
        const val MAX_THUMBNAIL_PARALLELISM = 16
        /** Fallback se [allowForegroundThumbnailPrefetch] for falso (modo econômico). */
        const val PARALLEL_THUMBNAILS_FOREGROUND_IDLE = 6
        const val THUMB_FOREGROUND_IDLE_MAX_PER_PASS = 2_000
        const val THUMB_FOREGROUND_IDLE_RETRY_DELAY_MS = 2_500L
        const val PARALLEL_GPS_BACKFILL = 5
        /** Registro de itens que existem só no OneDrive, com leitura de EXIF em paralelo. */
        const val PARALLEL_CLOUD_ONLY_REGISTER = 8
        const val ROOM_UPSERT_CHUNK = 64
        const val LOCAL_ACCESS_WRITE_THROTTLE_MS = 60_000L
    }
}

data class SyncSummary(
    val uploaded: Int,
    val pendingDownloadPlaceholders: Int,
    val cloudOnly: Int,
)

/** Arquivo do aparelho que a grade ainda não tem. Caminho já excluído pelo usuário fica de fora. */
internal fun localMediaIsNewToIndex(
    canonicalPath: String,
    localMediaId: Long,
    knownCanonicalPaths: Set<String>,
    knownLocalMediaIds: Set<Long>,
    deletedCanonicalPaths: Set<String>,
): Boolean {
    if (canonicalPath in deletedCanonicalPaths) return false
    if (canonicalPath in knownCanonicalPaths) return false
    if (localMediaId in knownLocalMediaIds) return false
    return true
}

/**
 * Com a tela da galeria neste processo, o auto-sync espera a primeira janela pintada.
 * Processo acordado só pelo WorkManager não espera pintura e não fica preso para sempre.
 */
internal fun galleryStartupHoldsAutoSync(
    deferUntilUsable: Boolean,
    markedUsable: Boolean,
    galleryUiStarted: Boolean,
    appInForeground: Boolean,
    processVisibleToUser: Boolean,
): Boolean {
    if (!deferUntilUsable || markedUsable) return false
    return galleryUiStarted || appInForeground || processVisibleToUser
}

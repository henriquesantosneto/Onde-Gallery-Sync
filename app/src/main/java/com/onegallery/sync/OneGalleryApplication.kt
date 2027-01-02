package com.onegallery.sync

import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.os.Build
import android.net.Network
import android.net.NetworkCapabilities
import coil.Coil
import coil.ImageLoader
import coil.decode.VideoFrameDecoder
import com.onegallery.sync.ui.gallery.CachedThumbImageDecoderFactory
import com.onegallery.sync.ui.gallery.GalleryReopenGrid
import com.onegallery.sync.ui.gallery.DiskThumbFetcher
import com.onegallery.sync.ui.gallery.OneDriveCloudThumbnailFetcher
import com.onegallery.sync.sync.GalleryThumbnailCache
import com.onegallery.sync.sync.MediaLibraryChangeWatcher
import com.onegallery.sync.worker.BackgroundSyncScheduler
import com.onegallery.sync.BuildConfig
import com.onegallery.sync.auth.AuthPreferences
import com.onegallery.sync.auth.MsalAuthManager
import com.onegallery.sync.data.local.MediaCacheRepository
import com.onegallery.sync.data.local.db.AppDatabase
import com.onegallery.sync.data.local.LocalMediaRepository
import com.onegallery.sync.data.local.MediaCaptureTimeResolver
import com.onegallery.sync.data.local.MediaLocationResolver
import com.onegallery.sync.data.local.MediaDeleteRequestRouter
import com.onegallery.sync.data.cloud.CloudSyncBackendRegistry
import com.onegallery.sync.data.cloud.DropboxCloudBackend
import com.onegallery.sync.data.cloud.OneDriveGraphCloudBackend
import com.onegallery.sync.data.dropbox.DropboxAuthManager
import com.onegallery.sync.data.dropbox.DropboxAuthStore
import com.onegallery.sync.data.dropbox.DropboxFolderPreferences
import com.onegallery.sync.data.dropbox.DropboxRepository
import com.onegallery.sync.data.onedrive.GraphFolderPreferences
import com.onegallery.sync.data.onedrive.OneDriveFolderPreferences
import com.onegallery.sync.data.onedrive.OneDriveRepository
import com.onegallery.sync.data.onedrive.LocalMirrorRepository
import com.onegallery.sync.data.onedrive.SaOneDriveRepository
import com.onegallery.sync.sync.AppForegroundState
import com.onegallery.sync.sync.BatteryMonitor
import com.onegallery.sync.sync.NetworkMonitor
import com.onegallery.sync.sync.SyncCoordinator
import com.onegallery.sync.sync.SyncPreferences
import com.onegallery.sync.ui.AppUserMessages
import com.onegallery.sync.ui.gallery.GalleryPreferences
import com.onegallery.sync.ui.gallery.GalleryProcessAlbumListsCache
import com.onegallery.sync.ui.gallery.GalleryProcessCatalogCache
import com.onegallery.sync.ui.gallery.GallerySessionAlbumListsSpill
import com.onegallery.sync.sync.SyncTaskLauncher
import android.util.Log
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import com.onegallery.sync.ui.gallery.GallerySessionCatalogSpill

class OneGalleryApplication : Application() {
    lateinit var authManager: MsalAuthManager
        private set

    lateinit var database: AppDatabase
        private set

    lateinit var localMediaRepository: LocalMediaRepository
        private set

    lateinit var oneDriveRepository: OneDriveRepository
        private set

    lateinit var syncCoordinator: SyncCoordinator
        private set

    /** Miniaturas (grade/detalhe/mapa) — mesma instância usada pelo [syncCoordinator]. */
    val galleryThumbnailCache: GalleryThumbnailCache
        get() = syncCoordinator.thumbnailCache

    lateinit var syncPreferences: SyncPreferences
        private set

    fun syncPreferencesOrNull(): SyncPreferences? =
        if (::syncPreferences.isInitialized) syncPreferences else null

    fun isSyncCoordinatorReady(): Boolean = ::syncCoordinator.isInitialized

    lateinit var oneDriveFolderPreferences: OneDriveFolderPreferences
        private set

    lateinit var graphFolderPreferences: GraphFolderPreferences
        private set

    lateinit var dropboxAuthManager: DropboxAuthManager
        private set

    lateinit var dropboxRepository: DropboxRepository
        private set

    lateinit var dropboxFolderPreferences: DropboxFolderPreferences
        private set

    lateinit var galleryPreferences: GalleryPreferences
        private set

    val mediaDeleteRequestRouter = MediaDeleteRequestRouter()

    val appForegroundState = AppForegroundState()

    private val applicationCoroutineExceptionHandler = CoroutineExceptionHandler { _, error ->
        Log.e("OneGallerySync", "Erro em segundo plano (app continua)", error)
        com.onegallery.sync.debug.DebugCrashLog.record("segundo plano", error)
    }

    val applicationScope = CoroutineScope(
        SupervisorJob() +
            Dispatchers.Default +
            applicationCoroutineExceptionHandler,
    )

    lateinit var syncTaskLauncher: SyncTaskLauncher
        private set

    lateinit var mediaCacheRepository: MediaCacheRepository
        private set

    val galleryProcessCatalogCache = GalleryProcessCatalogCache()

    val galleryProcessAlbumListsCache = GalleryProcessAlbumListsCache()

    internal val galleryReopenGrid = GalleryReopenGrid()

    private val gallerySpillHydrated = CompletableDeferred<Unit>()

    private var sessionSpillWriteJob: kotlinx.coroutines.Job? = null

    suspend fun awaitGallerySpillHydrated() {
        gallerySpillHydrated.await()
    }

    /** Zerar o índice apaga as miniaturas. A sessão antiga não pode voltar com células vazias. */
    fun clearGallerySessionAfterIndexReset() {
        sessionSpillWriteJob?.cancel()
        sessionSpillWriteJob = null
        galleryProcessCatalogCache.clear()
        galleryProcessAlbumListsCache.clear()
        galleryReopenGrid.clear()
        GallerySessionCatalogSpill.clear(this)
        GallerySessionAlbumListsSpill.clear(this)
    }

    lateinit var mediaLibraryChangeWatcher: MediaLibraryChangeWatcher
        private set

    val userMessages = AppUserMessages()

    override fun onCreate() {
        super.onCreate()
        com.onegallery.sync.debug.DebugCrashLog.install(this)
        com.onegallery.sync.debug.SyncProcessMarker.promoteUncleanExit(
            filesDir = filesDir,
            versionName = BuildConfig.VERSION_NAME,
            versionCode = BuildConfig.VERSION_CODE,
        )
        Coil.setImageLoader(
            ImageLoader.Builder(this)
                .components {
                    add(com.onegallery.sync.ui.gallery.GridScrollImageInterceptor())
                    add(DiskThumbFetcher.Factory())
                    add(CachedThumbImageDecoderFactory())
                    add(VideoFrameDecoder.Factory())
                    add(OneDriveCloudThumbnailFetcher.Factory(this@OneGalleryApplication))
                }
                .memoryCache {
                    coil.memory.MemoryCache.Builder(this)
                        .maxSizePercent(0.25)
                        .build()
                }
                .crossfade(false)
                .build(),
        )
        authManager = MsalAuthManager(this, AuthPreferences(this))
        database = AppDatabase.create(this)
        localMediaRepository = LocalMediaRepository(this)
        val mediaLocationResolver = MediaLocationResolver(this)
        val mediaCaptureTimeResolver = MediaCaptureTimeResolver(this)
        graphFolderPreferences = GraphFolderPreferences(this)
        oneDriveRepository = OneDriveRepository(this, authManager, graphFolderPreferences)
        dropboxFolderPreferences = DropboxFolderPreferences(this)
        dropboxAuthManager = DropboxAuthManager(this, DropboxAuthStore(this))
        dropboxRepository = DropboxRepository(this, dropboxAuthManager, dropboxFolderPreferences)
        syncPreferences = SyncPreferences(this).also {
            it.migrateForAppVersion(BuildConfig.VERSION_CODE)
        }
        com.onegallery.sync.sync.ThumbnailPace.attach(this)
        oneDriveFolderPreferences = OneDriveFolderPreferences(this)
        syncPreferences.repairPersistedConnection(
            graphFolderConfigured = graphFolderPreferences.isConfigured(),
            localOneDriveFolderConnected = oneDriveFolderPreferences.treeUri != null,
        )
        galleryPreferences = GalleryPreferences(this).also { prefs ->
            com.onegallery.sync.util.GalleryPerfLogger.enabled = prefs.logPerformanceTraces
        }
        applicationScope.launch(Dispatchers.IO) {
            try {
                GallerySessionCatalogSpill.hydrateProcessCache(
                    this@OneGalleryApplication,
                    galleryProcessCatalogCache,
                )
                GallerySessionAlbumListsSpill.hydrateProcessCache(
                    this@OneGalleryApplication,
                    galleryProcessAlbumListsCache,
                )
                galleryReopenGrid.prepare(
                    this@OneGalleryApplication,
                    galleryProcessCatalogCache.peek(),
                    galleryPreferences,
                )
            } finally {
                gallerySpillHydrated.complete(Unit)
            }
        }
        mediaCacheRepository = MediaCacheRepository(this)
        val saOneDriveRepository = SaOneDriveRepository(this, oneDriveFolderPreferences)
        val localMirrorRepository = LocalMirrorRepository(this)
        val cloudSyncBackendRegistry = CloudSyncBackendRegistry(
            oneDriveGraph = OneDriveGraphCloudBackend(oneDriveRepository),
            dropbox = DropboxCloudBackend(dropboxRepository),
            syncPreferences = syncPreferences,
        )
        syncCoordinator = SyncCoordinator(
            appContext = applicationContext,
            localMediaRepository = localMediaRepository,
            oneDriveRepository = oneDriveRepository,
            dropboxRepository = dropboxRepository,
            saOneDriveRepository = saOneDriveRepository,
            localMirrorRepository = localMirrorRepository,
            syncMetadataDao = database.syncMetadataDao(),
            remoteListingSeenDao = database.remoteListingSeenDao(),
            userAlbumDao = database.userAlbumDao(),
            mediaCacheRepository = mediaCacheRepository,
            mediaLocationResolver = mediaLocationResolver,
            mediaCaptureTimeResolver = mediaCaptureTimeResolver,
            networkMonitor = NetworkMonitor(this),
            syncPreferences = syncPreferences,
            cloudSyncBackendRegistry = cloudSyncBackendRegistry,
            mediaDeleteRequestRouter = mediaDeleteRequestRouter,
            appForegroundState = appForegroundState,
            backgroundScope = applicationScope,
        )
        applicationScope.launch(Dispatchers.IO) {
            // A primeira grade usa o spill. MediaStore e o cache de existência
            // esperam a janela visível, para não disputar o disco da abertura.
            awaitGallerySpillHydrated()
            syncCoordinator.awaitGalleryVisibleBeforeCompetingWork()
            mediaCacheRepository.warmThumbnailExistsCache()
            runCatching { localMediaRepository.loadLocalGallerySnapshot() }
        }
        syncTaskLauncher = SyncTaskLauncher(this, syncCoordinator)
        mediaLibraryChangeWatcher = MediaLibraryChangeWatcher(
            context = applicationContext,
            syncPreferences = syncPreferences,
            onLibraryChanged = {
                localMediaRepository.invalidateLocalGallerySnapshot()
                syncCoordinator.refreshLocalIndexAfterLibraryChange()
            },
        )
        registerWifiSyncNetworkGuard()
        registerBatterySyncGuard()
        // WorkManager e o observador não entram na primeira grade.
        applicationScope.launch(Dispatchers.Main) {
            rescheduleBackgroundSync()
        }
        syncCoordinator.warmLocalIndexIfEmpty()
        syncCoordinator.dismissIdleSyncNotification()
    }

    private fun registerWifiSyncNetworkGuard() {
        val connectivityManager = getSystemService(ConnectivityManager::class.java)
        /** Ignora o primeiro `onAvailable` ao subir o processo (abrir o app ≠ pedir sync). */
        var skipInitialNetworkAvailable = true
        connectivityManager.registerDefaultNetworkCallback(
            object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    if (skipInitialNetworkAvailable) {
                        skipInitialNetworkAvailable = false
                        return
                    }
                    BackgroundSyncScheduler.enqueueSyncSoon(
                        context = this@OneGalleryApplication,
                        prefs = syncPreferences,
                        delaySeconds = 25,
                    )
                }

                override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                    enforceWifiOnlyDuringSync()
                    if (syncCoordinator.onDefaultNetworkChanged()) {
                        BackgroundSyncScheduler.enqueueSyncSoon(
                            context = this@OneGalleryApplication,
                            prefs = syncPreferences,
                            delaySeconds = 5,
                        )
                    }
                }

                override fun onLost(network: Network) {
                    enforceWifiOnlyDuringSync()
                    skipInitialNetworkAvailable = false
                }
            },
        )
    }

    private fun registerBatterySyncGuard() {
        val batteryMonitor = BatteryMonitor(this)
        var wasBlocked = batteryMonitor.blocksSync(syncPreferences)
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent?) {
                val blocked = batteryMonitor.blocksSync(syncPreferences)
                syncCoordinator.onBatteryChanged(wasBlocked)
                if (wasBlocked && !blocked) {
                    BackgroundSyncScheduler.enqueueSyncSoon(
                        context = this@OneGalleryApplication,
                        prefs = syncPreferences,
                        delaySeconds = 5,
                    )
                    BackgroundSyncScheduler.enqueueThumbnailContinuation(
                        context = this@OneGalleryApplication,
                        prefs = syncPreferences,
                    )
                }
                wasBlocked = blocked
            }
        }
        val filter = IntentFilter(Intent.ACTION_BATTERY_CHANGED)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(receiver, filter)
        }
    }

    private fun enforceWifiOnlyDuringSync() {
        if (!syncPreferences.wifiOnly) return
        if (!syncCoordinator.state.value.isRunning) return
        if (syncCoordinator.manualSyncIgnoresWifiPolicy()) return
        if (syncCoordinator.violatesWifiOnlyPolicy()) {
            syncCoordinator.cancelSyncForWifiPolicy()
        }
    }

    fun rescheduleBackgroundSync() {
        BackgroundSyncScheduler.applyAlwaysOnPolicy(this)
    }

    /** Grava spill alguns segundos após montar catálogo (processo morto sem onStop). */
    fun scheduleSessionSpillPersistDebounced() {
        sessionSpillWriteJob?.cancel()
        sessionSpillWriteJob = applicationScope.launch(Dispatchers.IO) {
            kotlinx.coroutines.delay(2_500L)
            persistSessionCatalogForBackground(blocking = false)
        }
    }

    /** Grava catálogo da sessão ao ir para 2º plano (processo morto nos recentes ainda reabre rápido). */
    fun persistSessionCatalogForBackground(blocking: Boolean = false) {
        suspend fun writeSpills() {
            galleryProcessCatalogCache.peek()?.toSnapshotBundle()?.let { bundle ->
                GallerySessionCatalogSpill.save(this@OneGalleryApplication, bundle)
            }
            galleryProcessAlbumListsCache.peek()?.let { albums ->
                GallerySessionAlbumListsSpill.save(this@OneGalleryApplication, albums)
            }
        }
        if (blocking) {
            runBlocking { withContext(Dispatchers.IO) { writeSpills() } }
        } else {
            applicationScope.launch(Dispatchers.IO) { writeSpills() }
        }
    }
}

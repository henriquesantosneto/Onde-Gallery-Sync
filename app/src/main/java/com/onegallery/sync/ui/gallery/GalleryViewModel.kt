package com.onegallery.sync.ui.gallery

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.onegallery.sync.data.local.LocalMediaRepository
import com.onegallery.sync.data.local.MediaKind
import com.onegallery.sync.data.local.MediaAlbum
import com.onegallery.sync.data.local.MediaCacheRepository
import com.onegallery.sync.data.local.PlaceComponents
import com.onegallery.sync.data.local.collapseItemsForPlaceAlbums
import com.onegallery.sync.data.local.groupDisplayItemsForPlaceAlbums
import com.onegallery.sync.data.local.matchesPlaceAlbumBucket
import com.onegallery.sync.data.local.placeAlbumTitleForGroup
import com.onegallery.sync.data.local.preferredPlaceBrowseEncodedKey
import com.onegallery.sync.data.local.PlaceLevel
import com.onegallery.sync.data.local.PlaceMatchKey
import com.onegallery.sync.data.local.matchesPlace
import com.onegallery.sync.data.local.preferredBrowseKey
import com.onegallery.sync.data.local.db.SyncMetadataEntity
import com.onegallery.sync.data.local.db.UserAlbumEntity
import android.app.ActivityManager
import android.content.Context
import android.graphics.Bitmap
import java.io.File
import com.onegallery.sync.data.local.MediaStorageAccess
import com.onegallery.sync.sync.DeleteCancelledException
import com.onegallery.sync.sync.PendingDeleteTarget
import com.onegallery.sync.OneGalleryApplication
import com.onegallery.sync.sync.GalleryThumbnailCache
import com.onegallery.sync.sync.SyncCoordinator
import com.onegallery.sync.sync.SyncPaths
import com.onegallery.sync.ui.AppUserMessages
import com.onegallery.sync.util.GalleryPerfLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.shareIn
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.update
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.util.concurrent.ConcurrentHashMap

/** Foco inicial ao abrir o mapa de locais a partir dos detalhes de uma foto. */
data class PlacesMapFocus(
    val latitude: Double,
    val longitude: Double,
)

data class GalleryUiState(
    val isLoading: Boolean = true,
    /** Toda a biblioteca visível (aba Fotos). */
    val libraryItems: List<GalleryDisplayItem> = emptyList(),
    /** Subconjunto após filtro de álbum/local (rota albums/browse). */
    val items: List<GalleryDisplayItem> = emptyList(),
    val albums: List<MediaAlbum> = emptyList(),
    val placeAlbums: List<MediaAlbum> = emptyList(),
    val userAlbums: List<UserAlbumEntity> = emptyList(),
    val albumFilter: String? = null,
    val locationFilter: String? = null,
    val placeBrowseMatchKey: String? = null,
    val sortOrder: GallerySortOrder = GallerySortOrder.DATE_NEWEST,
    val albumListSort: AlbumListSort = AlbumListSort.NAME_A_Z,
    val selectionMode: Boolean = false,
    val selectedPaths: Set<String> = emptySet(),
    val albumSelectionMode: Boolean = false,
    val selectedAlbumTitles: Set<String> = emptySet(),
    val error: String? = null,
    /** Spill, Room ou bootstrap local já emitiu o índice (mesmo vazio) — distingue “carregando” de “sem fotos”. */
    val indexHydrated: Boolean = false,
    /** Itens com coordenadas GPS (mapa de locais). */
    val geoItems: List<GalleryDisplayItem> = emptyList(),
    /** Revisão por álbum (`bucketId` → nanoTime) após miniatura local gravada. */
    val albumCoverRevisions: Map<String, Long> = emptyMap(),
    /** Quantos itens da grade (fotos/vídeos) montar na UI; [libraryItems] permanece completo para o pager. */
    val gridWindowLimit: Int = GalleryGridPagination.initialLimit,
)

private data class SelectionSlice(
    val browseFilter: GalleryBrowseFilter,
    val isLoading: Boolean,
    val error: String?,
)

private data class SortSlice(
    val order: GallerySortOrder,
    val albumSort: AlbumListSort,
)

private data class UiControls(
    val browseFilter: GalleryBrowseFilter,
    val isLoading: Boolean,
    val error: String?,
    val order: GallerySortOrder,
    val albumSort: AlbumListSort,
    val albumSelecting: Boolean,
    val selectedAlbums: Set<String>,
)

class GalleryViewModel(
    private val localMediaRepository: LocalMediaRepository,
    private val syncCoordinator: SyncCoordinator,
    private val galleryThumbnailCache: GalleryThumbnailCache,
    private val galleryPreferences: GalleryPreferences,
    private val mediaCacheRepository: MediaCacheRepository,
    private val userMessages: AppUserMessages,
    private val appContext: Context,
) : ViewModel() {
    fun cloudServiceName(): String = syncCoordinator.cloudServiceName()


    private data class PendingLocalMediaRemoval(
        val paths: List<String>,
        val onSingleDone: (() -> Unit)? = null,
    )

    private var pendingDeleteAfterAllFilesAccess: PendingLocalMediaRemoval? = null
    private var pendingReleaseAfterAllFilesAccess: PendingLocalMediaRemoval? = null

    private val browseFilter = MutableStateFlow<GalleryBrowseFilter>(GalleryBrowseFilter.All)
    private val loading = MutableStateFlow(false)
    private val errorState = MutableStateFlow<String?>(null)
    private val selectionMode = MutableStateFlow(false)
    private val selectedPaths = MutableStateFlow<Set<String>>(emptySet())

    /** Fora da montagem pesada da grade — o check da seleção aparece no mesmo toque. */
    val photoSelectionMode: StateFlow<Boolean> = selectionMode
    val photoSelectedPaths: StateFlow<Set<String>> = selectedPaths
    private val sortOrder = MutableStateFlow(galleryPreferences.sortOrder)
    /** A grade lê isto no clique. O [state] só atualiza depois de remontar a biblioteca. */
    val photoSortOrder: StateFlow<GallerySortOrder> = sortOrder.asStateFlow()
    private val albumListSort = MutableStateFlow(galleryPreferences.albumListSort)
    val albumSortOrder: StateFlow<AlbumListSort> = albumListSort.asStateFlow()
    private val albumSelectionMode = MutableStateFlow(false)
    private val selectedAlbumTitles = MutableStateFlow<Set<String>>(emptySet())

    private val albumCoverLocalIndex = AlbumCoverLocalIndex()
    private var lastAlbumCoverRevisions: Map<String, Long> = emptyMap()
    private val folderAlbumCoverSignature = mutableMapOf<String, Long>()
    private val placeAlbumCoverSignature = mutableMapOf<String, Long>()
    private val albumCoverChoiceFile = File(appContext.filesDir, "album-cover-choices-v1.txt")
    private val albumCoverDisk = AlbumCoverDiskStore(File(appContext.filesDir, "album-covers"))
    private val albumCoverWarmer = AlbumCoverWarmer(appContext, albumCoverDisk, mediaCacheRepository)
    private val albumWarmPending = AtomicReference<AlbumWarmRequest?>(null)
    private var albumWarmJob: Job? = null
    @Volatile
    private var initialLibrarySnapshotApplied = false
    private var galleryUsableReported = false
    @Volatile
    private var latestLibraryItems: List<GalleryDisplayItem> = emptyList()

    @Volatile
    private var latestCatalogItems: List<GalleryDisplayItem> = emptyList()

    @Volatile
    private var pendingPlacesMapFocus: PlacesMapFocus? = null

    private var gridThumbnailPrefetchJob: Job? = null
    private val gridThumbnailPrefetchQueued = ConcurrentHashMap.newKeySet<String>()
    private var backgroundFullCatalogRebuildJob: Job? = null
    private val catalogRebuildGeneration = MutableStateFlow(0)
    private val userStopHook: () -> Unit = {
        gridThumbnailPrefetchJob?.cancel()
        gridThumbnailPrefetchJob = null
        gridThumbnailPrefetchQueued.clear()
    }

    init {
        syncCoordinator.registerUserStopHook(userStopHook)
        albumCoverLocalIndex.loadChoices(albumCoverChoiceFile)
        val largeHeapMb = (appContext.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager)
            ?.largeMemoryClass ?: 192
        AlbumCoverBitmapCache.noteLargeHeap(largeHeapMb)
        viewModelScope.launch(Dispatchers.IO) {
            delay(1_200)
            syncCoordinator.retryImpossibleThumbnailsAfterGalleryOpen()
        }
        viewModelScope.launch {
            syncCoordinator.galleryMetadata
                .map { it.size }
                .distinctUntilChanged()
                .collect { size ->
                    if (size > 0) {
                        syncCoordinator.kickThumbnailPrefetchIfIdle()
                    }
                }
        }
    }

    private val catalogSession = GalleryCatalogSession()
    private val displayBuildCache = GalleryDisplayBuildCache(
        mediaCacheRepository,
        localMediaRepository,
    )
    private val localOverlayCache = GalleryLocalOverlayCache()

    /** Só catálogo completo já montado neste processo (RAM); sem disco warm. */
    private val galleryBootstrap = MutableStateFlow(restoreProcessCatalogSnapshot())
    private val indexHydrated = MutableStateFlow(galleryBootstrap.value != null)

    /** Oculta itens na grade assim que o usuário exclui (antes do índice Room/debounce). */
    private val optimisticRemovedPaths = MutableStateFlow<Set<String>>(emptySet())
    val userRemovedPaths: StateFlow<Set<String>> = optimisticRemovedPaths.asStateFlow()
    /** Capas esquecidas na exclusão, para voltar se o Android cancelar o apagamento. */
    private val coversDroppedByDelete = LinkedHashMap<String, AlbumCoverChoice>()

    private data class DeferredAlbumLists(
        val albums: List<MediaAlbum> = emptyList(),
        val placeAlbums: List<MediaAlbum> = emptyList(),
        val catalogFingerprint: GalleryCatalogFingerprint? = null,
        /** Linhas no Room quando a lista foi montada (detecta índice incompleto vs spill). */
        val metadataRowCount: Int = 0,
        val albumSort: AlbumListSort = AlbumListSort.NAME_A_Z,
        val localRevision: Long = -1L,
    )

    private val deferredAlbumLists = MutableStateFlow(restoreDeferredAlbumListsFromSession())
    private var albumListsBuildJob: Job? = null
    /** Lista de álbuns já publicada, ou a biblioteca confirmou que não há o que listar. */
    private var albumListsSettled = deferredAlbumLists.value.albums.isNotEmpty() ||
        deferredAlbumLists.value.placeAlbums.isNotEmpty()
    /** Evita remontar 19k linhas toda vez; fica falso enquanto nenhuma capa real foi gravada. */
    private var albumCoverResolveCompleted = false

    private val gridWindowLimit = MutableStateFlow(GalleryGridPagination.initialLimit)

    /** Sobrevive à troca de aba. A grade desmonta; a lista, a rolagem e a janela visível voltam. */
    private val gridEntriesHolds = HashMap<String, GalleryGridEntriesHold>()
    private val gridScrollHolds = HashMap<String, GalleryGridScrollHold>()
    private val gridVisibleThumbParks = HashMap<String, Map<String, Bitmap>>()

    private val _galleryScrollToTopRequests = MutableStateFlow(0)
    val galleryScrollToTopRequests: StateFlow<Int> = _galleryScrollToTopRequests

    private val _albumsScrollToTopRequests = MutableStateFlow(0)
    val albumsScrollToTopRequests: StateFlow<Int> = _albumsScrollToTopRequests

    private fun restoreDeferredAlbumListsFromSession(): DeferredAlbumLists {
        val app = appContext.applicationContext as OneGalleryApplication
        val albumEntry = app.galleryProcessAlbumListsCache.peek() ?: return DeferredAlbumLists()
        if (!albumEntry.isRestorable()) return DeferredAlbumLists()
        val catalogEntry = app.galleryProcessCatalogCache.peek()
        val bootstrap = galleryBootstrap.value
        val fingerprint = bootstrap?.fingerprint
            ?: catalogEntry?.fingerprint
            ?: albumEntry.fingerprint
        if (!albumEntry.fingerprint.matchesIndex(fingerprint)) {
            return DeferredAlbumLists()
        }
        val catalogItems = bootstrap?.catalogItems ?: catalogEntry?.catalogItems.orEmpty()
        val albumSort = galleryPreferences.albumListSort
        val albums = sortMediaAlbums(albumEntry.albums, albumSort)
        val placeAlbums = sortPlaceAlbums(albumEntry.placeAlbums, albumSort)
        catalogSession.restoreAlbumCaches(
            albums = albums,
            placeAlbums = placeAlbums,
            catalogItems = catalogItems,
            userAlbumCount = bootstrap?.userAlbums?.size ?: catalogEntry?.userAlbums?.size ?: 0,
            albumSort = albumSort,
            deferCoverModels = catalogItems.size > 3_000,
            coverRevisionStamp = albumEntry.coverRevisionStamp,
        )
        return DeferredAlbumLists(
            albums = albums,
            placeAlbums = placeAlbums,
            catalogFingerprint = fingerprint,
            metadataRowCount = fingerprint.rowCount,
            albumSort = albumSort,
            localRevision = catalogEntry?.localRevision ?: albumEntry.localRevision,
        )
    }

    private fun persistProcessAlbumLists(
        albums: List<MediaAlbum>,
        placeAlbums: List<MediaAlbum>,
        fingerprint: GalleryCatalogFingerprint,
        localRevision: Long,
        albumSort: AlbumListSort,
        coverRevisionStamp: Long,
    ) {
        if (albums.isEmpty() && placeAlbums.isEmpty()) return
        val app = appContext.applicationContext as OneGalleryApplication
        app.galleryProcessAlbumListsCache.save(
            GalleryProcessAlbumListsCache.Entry(
                albums = albums,
                placeAlbums = placeAlbums,
                fingerprint = fingerprint,
                localRevision = localRevision,
                albumListSort = albumSort,
                coverRevisionStamp = coverRevisionStamp,
            ),
        )
        app.scheduleSessionSpillPersistDebounced()
    }

    init {
        syncCoordinator.noteGalleryUiStarted()
        viewModelScope.launch {
            val app = appContext.applicationContext as OneGalleryApplication
            app.awaitGallerySpillHydrated()
            if (galleryBootstrap.value == null) {
                restoreProcessCatalogSnapshot()?.let { snap ->
                    galleryBootstrap.value = snap
                    if (snap.visibleItems.isNotEmpty()) {
                        loading.value = false
                        indexHydrated.value = true
                    }
                }
            }
            if (deferredAlbumLists.value.albums.isEmpty() &&
                deferredAlbumLists.value.placeAlbums.isEmpty()
            ) {
                deferredAlbumLists.value = restoreDeferredAlbumListsFromSession()
            }
        }
        val bootstrapSnap = galleryBootstrap.value
        if (bootstrapSnap?.visibleItems?.isNotEmpty() == true) {
            loading.value = false
            indexHydrated.value = true
        } else if (bootstrapSnap == null) {
            loading.value = true
        }
        viewModelScope.launch {
            syncCoordinator.galleryMetadata.collect { metadata ->
                val alreadyVisible = galleryBootstrap.value?.visibleItems?.isNotEmpty() == true
                // Room na primeira emissão não é snapshot da grade. O placeholder
                // vazio do stateIn também não: a bolinha fica até o spill, o
                // snapshot real do Room ou o bootstrap local.
                if (alreadyVisible) {
                    indexHydrated.value = true
                    loading.value = false
                }
                if (optimisticRemovedPaths.value.isEmpty()) return@collect
                val indexed = metadata.asSequence().map { it.canonicalPath }.toHashSet()
                optimisticRemovedPaths.update { pending ->
                    pending.filter { path -> path in indexed }.toSet()
                }
            }
        }
        viewModelScope.launch {
            syncCoordinator.userDeleteRestored.collect { paths ->
                revertImmediateGalleryRemoval(paths)
            }
        }
        viewModelScope.launch {
            combine(
                syncCoordinator.galleryMetadata,
                syncCoordinator.userAlbums,
                albumListSort,
            ) { metadata, userAlbums, sort ->
                Triple(metadata, userAlbums, sort)
            }
                .distinctUntilChanged { previous, next ->
                    GalleryCatalogFingerprint.from(previous.first)
                        .matchesIndex(GalleryCatalogFingerprint.from(next.first)) &&
                        previous.second == next.second &&
                        previous.third == next.third
                }
                .flowOn(Dispatchers.Default)
                .collect { (metadata, userAlbums, sort) ->
                    scheduleAlbumListsFromMetadata(metadata, userAlbums, sort)
                }
        }
        galleryBootstrap.value?.takeIf { it.catalogItems.isNotEmpty() }?.let { snap ->
            val fingerprint = snap.fingerprint
                ?: GalleryCatalogFingerprint.fromDisplayPaths(snap.catalogItems.map { it.canonicalPath })
            refreshGalleryContentPending()
            if (deferredAlbumLists.value.albums.isEmpty()) {
                scheduleAlbumListsFromLocalCatalog(
                    catalogItems = snap.catalogItems,
                    visibleItems = snap.visibleItems,
                    fingerprint = fingerprint,
                    userAlbums = snap.userAlbums,
                    albumSort = galleryPreferences.albumListSort,
                    localRevision = catalogSession.lastBundle?.localRevision
                        ?: localMediaRepository.localGalleryRevision.value,
                )
            }
        }
        viewModelScope.launch {
            combine(loading, indexHydrated, deferredAlbumLists) { _, _, _ -> }
                .collect { refreshGalleryContentPending() }
        }
        refreshGalleryContentPending()
    }

    /** RAM do processo ou spill da última sessão — exibe a grade antes do rebuild completo. */
    private fun restoreProcessCatalogSnapshot(): LibrarySnapshot? {
        val app = appContext.applicationContext as OneGalleryApplication
        val entry = app.galleryProcessCatalogCache.peek() ?: return null
        if (!entry.isRestorable()) return null
        if (!GalleryLibrarySession.sessionThumbsStillOnDisk(entry.visibleItems)) return null
        val bundle = entry.toSnapshotBundle()
        catalogSession.publish(bundle, activeSort = galleryPreferences.sortOrder)
        return bundle.toLibrarySnapshot()
    }

    private fun persistProcessCatalog(bundle: GalleryCatalogSession.SnapshotBundle) {
        val app = appContext.applicationContext as OneGalleryApplication
        app.galleryProcessCatalogCache.save(bundle)
        app.scheduleSessionSpillPersistDebounced()
    }

    override fun onCleared() {
        syncCoordinator.unregisterUserStopHook(userStopHook)
        (appContext.applicationContext as? OneGalleryApplication)?.persistSessionCatalogForBackground()
        clearGridReturnState()
        GalleryGridScrollGate.photosContentPending = false
        GalleryGridScrollGate.albumsContentPending = false
        super.onCleared()
    }

    /**
     * Fotos ainda sem a primeira janela, ou álbuns ainda sem a lista.
     * Não inclui miniatura fora da janela nem capa que a célula pede depois.
     */
    private fun refreshGalleryContentPending() {
        val photosPending = loading.value || !galleryUsableReported
        val lists = deferredAlbumLists.value
        val albumsReady = lists.albums.isNotEmpty() ||
            lists.placeAlbums.isNotEmpty() ||
            albumListsSettled
        val libraryKnownEmpty = indexHydrated.value &&
            latestLibraryItems.isEmpty() &&
            galleryBootstrap.value?.visibleItems.isNullOrEmpty()
        val albumsPending = !albumsReady && !libraryKnownEmpty
        GalleryGridScrollGate.photosContentPending = photosPending
        GalleryGridScrollGate.albumsContentPending = albumsPending
    }

    private fun noteAlbumListsBuildStarted() {
        if (deferredAlbumLists.value.albums.isEmpty() &&
            deferredAlbumLists.value.placeAlbums.isEmpty()
        ) {
            albumListsSettled = false
        }
        refreshGalleryContentPending()
    }

    private fun noteAlbumListsBuildFinished(job: Job, cause: Throwable?) {
        if (cause == null && albumListsBuildJob === job) {
            albumListsSettled = true
        }
        refreshGalleryContentPending()
    }

    internal fun cachedLibraryGridEntries(scopeKey: String): GalleryGridEntriesHold? = gridEntriesHolds[scopeKey]

    internal fun rememberLibraryGridEntries(hold: GalleryGridEntriesHold) {
        if (hold.entries.isEmpty()) return
        gridEntriesHolds[hold.scopeKey] = hold
    }

    internal fun savedGridScroll(scopeKey: String): GalleryGridScrollHold? = gridScrollHolds[scopeKey]

    internal fun rememberGridScroll(hold: GalleryGridScrollHold) {
        gridScrollHolds[hold.scopeKey] = hold
    }

    internal fun parkVisibleGridThumbs(scopeKey: String, thumbs: Map<String, Bitmap>) {
        val previous = gridVisibleThumbParks.put(scopeKey, thumbs)
        if (previous != null && previous !== thumbs) recycleParkedGridThumbs(previous)
        if (gridVisibleThumbParks.size <= 2) return
        val evict = gridVisibleThumbParks.keys.firstOrNull { it != scopeKey } ?: return
        gridVisibleThumbParks.remove(evict)?.let { recycleParkedGridThumbs(it) }
    }

    internal fun takeVisibleGridThumbs(scopeKey: String): Map<String, Bitmap> {
        return gridVisibleThumbParks.remove(scopeKey).orEmpty()
    }

    private fun clearGridReturnState() {
        gridEntriesHolds.clear()
        gridScrollHolds.clear()
        for (thumbs in gridVisibleThumbParks.values) recycleParkedGridThumbs(thumbs)
        gridVisibleThumbParks.clear()
    }

    fun onReturningToForeground() {
        loading.value = false
    }

    fun loadMoreGridItems() {
        // A página seguinte não pode ser descartada. O flag global de rolagem
        // ainda pode estar true nesse instante (a coleta da grade roda antes)
        // e descartar o restante deixava o número do álbum certo e a lista, curta.
        gridWindowLimit.update { current ->
            current + GalleryGridPagination.pageSize
        }
    }

    /** Sobe a janela até o índice pedido pela barra, sem voltar ao limite inicial. */
    fun ensureGridWindowLimit(neededPhotos: Int) {
        gridWindowLimit.update { current ->
            GalleryGridPagination.windowLimitCovering(neededPhotos, current)
        }
    }

    private data class LibrarySnapshot(
        /** Índice completo (contagens, capas, locais). */
        val catalogItems: List<GalleryDisplayItem>,
        /** Grade Fotos / browse: local, nuvem indexada ou miniatura em cache. */
        val visibleItems: List<GalleryDisplayItem>,
        val userAlbums: List<UserAlbumEntity>,
        val fingerprint: GalleryCatalogFingerprint? = null,
        /** Falso só no valor inicial do stateIn, antes do primeiro snapshot real. */
        val assembled: Boolean = true,
    )

    private data class LibraryBuildInputs(
        val metadata: List<SyncMetadataEntity>,
        val userAlbums: List<UserAlbumEntity>,
        val localRevision: Long,
        val rebuildGeneration: Int,
    ) {
        val fingerprint: GalleryCatalogFingerprint
            get() = GalleryCatalogFingerprint.from(metadata)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private val librarySnapshotCore = combine(
        syncCoordinator.galleryMetadata,
        syncCoordinator.userAlbums,
        localMediaRepository.localGalleryRevision,
        catalogRebuildGeneration,
    ) { metadata, userAlbums, localRevision, rebuildGeneration ->
        LibraryBuildInputs(metadata, userAlbums, localRevision, rebuildGeneration)
    }.conflate()
        .distinctUntilChanged { previous, next ->
            previous.rebuildGeneration == next.rebuildGeneration &&
                previous.fingerprint.matchesIndex(next.fingerprint) &&
                previous.userAlbums == next.userAlbums &&
                previous.localRevision == next.localRevision
        }
        .flowOn(Dispatchers.IO)
        .flatMapLatest { inputs ->
            flow {
                val metadata = inputs.metadata
                val userAlbums = inputs.userAlbums
                val localRevision = inputs.localRevision
                val app = appContext.applicationContext as OneGalleryApplication
                app.awaitGallerySpillHydrated()
                val fingerprint = GalleryLibrarySession.fingerprintOf(metadata)
                if (metadata.isEmpty()) {
                    val resolved = GalleryLibrarySession.resolveFromSessionCacheWhenIndexEmpty(
                        userAlbums = userAlbums,
                        localRevision = localRevision,
                        processCache = app.galleryProcessCatalogCache,
                    )
                    if (resolved != null) {
                        catalogSession.publish(resolved.bundle, activeSort = sortOrder.value)
                        val snapshot = resolved.bundle.toLibrarySnapshot()
                        emit(snapshot)
                        galleryBootstrap.value = snapshot
                        return@flow
                    }
                    val localBootstrap = GalleryLocalBootstrap.buildSnapshotBundle(
                        localMediaRepository = localMediaRepository,
                        mediaCacheRepository = mediaCacheRepository,
                        userAlbums = userAlbums,
                        localRevision = localRevision,
                        onlyItemsWithThumbnail = galleryPreferences.browseOnlyItemsWithThumbnail,
                    )
                    if (localBootstrap != null) {
                        catalogSession.publish(localBootstrap, activeSort = sortOrder.value)
                        persistProcessCatalog(localBootstrap)
                        val snapshot = localBootstrap.toLibrarySnapshot()
                        emit(snapshot)
                        galleryBootstrap.value = snapshot
                        app.syncCoordinator.warmLocalIndexIfEmpty()
                        return@flow
                    }
                    emit(
                        LibrarySnapshot(
                            catalogItems = emptyList(),
                            visibleItems = emptyList(),
                            userAlbums = userAlbums,
                            assembled = true,
                        ),
                    )
                    app.syncCoordinator.warmLocalIndexIfEmpty()
                    return@flow
                }
                val localRevisionChanged = catalogSession.lastBundle?.localRevision
                    ?.let { it != localRevision } == true
                val sessionResolved = if (localRevisionChanged) {
                    null
                } else {
                    GalleryLibrarySession.resolveFromSessionCache(
                        metadata = metadata,
                        userAlbums = userAlbums,
                        localRevision = localRevision,
                        processCache = app.galleryProcessCatalogCache,
                    )
                }
                val preview = sessionResolved ?: if (localRevisionChanged) {
                    null
                } else {
                    GalleryLibrarySession.peekAnyRestorable(
                        userAlbums = userAlbums,
                        localRevision = localRevision,
                        processCache = app.galleryProcessCatalogCache,
                    )
                }
                preview?.let { resolved ->
                    catalogSession.publish(resolved.bundle, activeSort = sortOrder.value)
                    if (sessionResolved != null) {
                        persistProcessCatalog(resolved.bundle)
                    }
                    val snapshot = resolved.bundle.toLibrarySnapshot()
                    emit(snapshot)
                    galleryBootstrap.value = snapshot
                    loading.value = false
                    if (GalleryLibrarySession.shouldKeepSessionUntilFullIndex(
                            metadataSize = metadata.size,
                            sessionRowCount = resolved.bundle.fingerprint.rowCount,
                            sessionCatalogSize = resolved.bundle.catalogItems.size,
                        )
                    ) {
                        return@flow
                    }
                    val deferRebuild = GalleryLibrarySession.shouldDeferSynchronizedFullRebuild(
                        metadata,
                        resolved,
                    )
                    if (deferRebuild) {
                        scheduleBackgroundFullCatalogRebuildIfNeeded(inputs)
                        return@flow
                    }
                }
                if (!localRevisionChanged) GalleryLibrarySession.resolveFromInMemorySession(
                    metadata = metadata,
                    userAlbums = userAlbums,
                    localRevision = localRevision,
                    catalogSession = catalogSession,
                )?.let { resolved ->
                    catalogSession.publish(resolved.bundle, activeSort = sortOrder.value)
                    val snapshot = resolved.bundle.toLibrarySnapshot()
                    emit(snapshot)
                    galleryBootstrap.value = snapshot
                    loading.value = false
                    if (GalleryLibrarySession.shouldKeepSessionUntilFullIndex(
                            metadataSize = metadata.size,
                            sessionRowCount = resolved.bundle.fingerprint.rowCount,
                            sessionCatalogSize = resolved.bundle.catalogItems.size,
                        )
                    ) {
                        return@flow
                    }
                    if (GalleryLibrarySession.shouldDeferSynchronizedFullRebuild(metadata, resolved)) {
                        scheduleBackgroundFullCatalogRebuildIfNeeded(inputs)
                        return@flow
                    }
                }

                val snapshot = runCatching {
                    buildLibrarySnapshot(metadata, userAlbums, localRevision, fingerprint)
                }.getOrElse { error ->
                    if (error is OutOfMemoryError) {
                        errorState.value =
                            "Biblioteca muito grande para exibir de uma vez. Sincronize em partes."
                        LibrarySnapshot(
                            catalogItems = emptyList(),
                            visibleItems = emptyList(),
                            userAlbums = userAlbums,
                        )
                    } else {
                        throw error
                    }
                }
                emit(snapshot)
            }.flowOn(Dispatchers.IO)
        }.onEach {
            indexHydrated.value = true
        }.stateIn(
            viewModelScope,
            SharingStarted.Eagerly,
            // Sem valor inicial o combine da grade espera Room + álbuns.
            // O spill já hidratado ficava invisível e a abertura permanecia na bolinha.
            // assembled = false: este vazio não é galeria pronta.
            LibrarySnapshot(
                catalogItems = emptyList(),
                visibleItems = emptyList(),
                userAlbums = emptyList(),
                assembled = false,
            ),
        )

    /** Lista visível muda quando o sincronismo grava JPEG (não na rolagem). */
    private val librarySnapshotLive = combine(
        librarySnapshotCore,
        syncCoordinator.galleryDisplayRefreshEpoch.onStart { emit(0L) },
    ) { snapshot, _ ->
        if (GalleryGridScrollGate.shouldDeferCatalogThumbnailRefresh()) {
            snapshot
        } else {
            catalogSession.refreshThumbnailFlags(
                mediaCacheRepository,
                onlyItemsWithThumbnail = true,
                changedPaths = GalleryThumbRevisionBus.drainCommittedPaths(),
            )?.toLibrarySnapshot() ?: snapshot
        }
    }.distinctUntilChanged { previous, next ->
        previous.catalogItems === next.catalogItems &&
            previous.visibleItems === next.visibleItems &&
            previous.fingerprint == next.fingerprint &&
            previous.userAlbums == next.userAlbums &&
            previous.assembled == next.assembled
    }.flowOn(Dispatchers.Default)
        .shareIn(viewModelScope, SharingStarted.Eagerly, replay = 1)

    private val effectiveLibrarySnapshot = combine(
        galleryBootstrap,
        librarySnapshotLive,
        optimisticRemovedPaths,
    ) { bootstrap, live, removed ->
        val bootstrapFiltered = bootstrap?.let { filterRemovedFromLibrarySnapshot(it, removed) }
        val liveFiltered = filterRemovedFromLibrarySnapshot(live, removed)
        val bootstrapVisible = bootstrapFiltered?.visibleItems?.size ?: 0
        val liveVisible = when {
            liveFiltered.visibleItems.isNotEmpty() -> liveFiltered.visibleItems.size
            liveFiltered.catalogItems.isNotEmpty() -> liveFiltered.catalogItems.size
            else -> 0
        }
        when {
            removed.isNotEmpty() -> {
                when {
                    liveFiltered.visibleItems.isNotEmpty() || liveFiltered.catalogItems.isNotEmpty() ->
                        liveFiltered
                    bootstrapFiltered != null -> bootstrapFiltered
                    else -> liveFiltered
                }
            }
            liveFiltered.catalogItems.isNotEmpty() -> liveFiltered
            liveVisible > 0 -> liveFiltered
            else -> bootstrapFiltered ?: liveFiltered
        }
    }.shareIn(viewModelScope, SharingStarted.Eagerly, replay = 1)

    private fun filterRemovedFromLibrarySnapshot(
        snapshot: LibrarySnapshot,
        removed: Set<String>,
    ): LibrarySnapshot {
        if (removed.isEmpty()) return snapshot
        val catalogItems = snapshot.catalogItems.filter { it.canonicalPath !in removed }
        val visibleItems = snapshot.visibleItems.filter { it.canonicalPath !in removed }
        if (catalogItems.size == snapshot.catalogItems.size &&
            visibleItems.size == snapshot.visibleItems.size
        ) {
            return snapshot
        }
        val fingerprint = GalleryCatalogFingerprint.fromDisplayPaths(
            catalogItems.map { it.canonicalPath },
        )
        return snapshot.copy(
            catalogItems = catalogItems,
            visibleItems = visibleItems,
            fingerprint = fingerprint,
        )
    }

    init {
        viewModelScope.launch {
            sortOrder.collect { _ ->
                gridWindowLimit.value = GalleryGridPagination.initialLimit
            }
        }
        viewModelScope.launch {
            combine(
                syncCoordinator.galleryDisplayRefreshEpoch.onStart { emit(0L) },
                effectiveLibrarySnapshot,
                albumListSort,
            ) { epoch, snapshot, sort ->
                Triple(epoch, snapshot, sort)
            }
                .distinctUntilChanged { previous, next ->
                    previous.first == next.first &&
                        previous.third == next.third &&
                        previous.second.visibleItems.size == next.second.visibleItems.size
                }
                .collect { (_, snapshot, sort) ->
                    if (!galleryPreferences.browseOnlyItemsWithThumbnail) return@collect
                    if (snapshot.visibleItems.isEmpty()) return@collect
                    val fingerprint = snapshot.fingerprint ?: return@collect
                    scheduleAlbumListsFromLocalCatalog(
                        catalogItems = snapshot.catalogItems,
                        visibleItems = snapshot.visibleItems,
                        fingerprint = fingerprint,
                        userAlbums = snapshot.userAlbums,
                        albumSort = sort,
                        localRevision = catalogSession.lastBundle?.localRevision
                            ?: localMediaRepository.localGalleryRevision.value,
                    )
                }
        }
        viewModelScope.launch {
            combine(
                effectiveLibrarySnapshot,
                albumListSort,
                syncCoordinator.galleryMetadata,
            ) { snapshot, sort, metadata ->
                Triple(snapshot, sort, metadata)
            }
                .distinctUntilChanged { previous, next ->
                    val prevFp = previous.first.fingerprint
                    val nextFp = next.first.fingerprint
                    prevFp == nextFp &&
                        previous.first.catalogItems.size == next.first.catalogItems.size &&
                        previous.second == next.second &&
                        previous.third.size == next.third.size
                }
                .collect { (snapshot, sort, metadata) ->
                    if (metadata.isNotEmpty()) return@collect
                    val catalogItems = snapshot.catalogItems
                    if (catalogItems.isEmpty()) return@collect
                    val fingerprint = snapshot.fingerprint ?: return@collect
                    val pending = deferredAlbumLists.value
                    if (pending.albums.isNotEmpty() &&
                        pending.catalogFingerprint?.matchesIndex(fingerprint) == true
                    ) {
                        return@collect
                    }
                    scheduleAlbumListsFromLocalCatalog(
                        catalogItems = catalogItems,
                        visibleItems = snapshot.visibleItems,
                        fingerprint = fingerprint,
                        userAlbums = snapshot.userAlbums,
                        albumSort = sort,
                        localRevision = catalogSession.lastBundle?.localRevision
                            ?: localMediaRepository.localGalleryRevision.value,
                    )
                }
        }
    }

    private fun GalleryCatalogSession.SnapshotBundle.toLibrarySnapshot(): LibrarySnapshot =
        LibrarySnapshot(
            catalogItems = catalogItems,
            visibleItems = visibleItems,
            userAlbums = userAlbums,
            fingerprint = fingerprint,
        )

    private suspend fun buildLibrarySnapshot(
        metadata: List<SyncMetadataEntity>,
        userAlbums: List<UserAlbumEntity>,
        localRevision: Long,
        fingerprint: GalleryCatalogFingerprint,
    ): LibrarySnapshot {
        val indexed = dedupeGalleryDisplayItems(displayBuildCache.mapIndexed(metadata))
        val revisionChanged = catalogSession.lastBundle?.localRevision
            ?.let { it != localRevision } == true
        val overlay = if (metadata.size >= 1_500 && !revisionChanged) {
            emptyList()
        } else {
            localOverlayCache.overlayItems(
                indexed = indexed,
                localRevision = localRevision,
                localMediaRepository = localMediaRepository,
                mediaCacheRepository = mediaCacheRepository,
            )
        }
        val catalog = if (overlay.isEmpty()) {
            indexed
        } else {
            dedupeGalleryDisplayItems(indexed + overlay)
        }
        val visible = filterVisibleForGalleryBrowse(
            catalog,
            mediaCacheRepository,
            galleryPreferences.browseOnlyItemsWithThumbnail,
        )
        val bundle = GalleryCatalogSession.SnapshotBundle(
            catalogItems = catalog,
            visibleItems = visible,
            userAlbums = userAlbums,
            fingerprint = fingerprint,
            localRevision = localRevision,
        )
        catalogSession.publish(bundle, activeSort = sortOrder.value)
        persistProcessCatalog(bundle)
        return LibrarySnapshot(
            catalogItems = catalog,
            visibleItems = visible,
            userAlbums = userAlbums,
            fingerprint = fingerprint,
        )
    }

    private fun scheduleBackgroundFullCatalogRebuildIfNeeded(inputs: LibraryBuildInputs) {
        val app = appContext.applicationContext as OneGalleryApplication
        val cacheEntry = app.galleryProcessCatalogCache.peek()
        if (cacheEntry?.isCompleteCatalog == true &&
            GalleryLibrarySession.spillFingerprintMatches(cacheEntry.fingerprint, inputs.fingerprint)
        ) {
            return
        }
        backgroundFullCatalogRebuildJob?.cancel()
        backgroundFullCatalogRebuildJob = viewModelScope.launch(Dispatchers.IO) {
            syncCoordinator.awaitGalleryVisibleBeforeCompetingWork()
            delay(500)
            runCatching {
                buildLibrarySnapshot(
                    metadata = inputs.metadata,
                    userAlbums = inputs.userAlbums,
                    localRevision = inputs.localRevision,
                    fingerprint = inputs.fingerprint,
                )
            }.onSuccess { snapshot ->
                galleryBootstrap.value = snapshot
                catalogRebuildGeneration.update { it + 1 }
            }
        }
    }

    private val uiControls = combine(
        combine(browseFilter, loading, errorState) { filter, isLoading, error ->
            SelectionSlice(filter, isLoading, error)
        },
        combine(sortOrder, albumListSort) { order, albumSort ->
            SortSlice(order, albumSort)
        },
        combine(albumSelectionMode, selectedAlbumTitles) { selecting, titles ->
            selecting to titles
        },
    ) { selection, sort, albumSelection ->
        UiControls(
            browseFilter = selection.browseFilter,
            isLoading = selection.isLoading,
            error = selection.error,
            order = sort.order,
            albumSort = sort.albumSort,
            albumSelecting = albumSelection.first,
            selectedAlbums = albumSelection.second,
        )
    }

    private fun applySessionAlbumListsFromEntry(
        entry: GalleryProcessAlbumListsCache.Entry,
        fingerprint: GalleryCatalogFingerprint,
        metadataRowCount: Int,
        userAlbums: List<UserAlbumEntity>,
        albumSort: AlbumListSort,
    ) {
        val app = appContext.applicationContext as OneGalleryApplication
        val albums = sortMediaAlbums(entry.albums, albumSort)
        val placeAlbums = sortPlaceAlbums(entry.placeAlbums, albumSort)
        val catalogItems = latestCatalogItems.ifEmpty {
            galleryBootstrap.value?.catalogItems
                ?: app.galleryProcessCatalogCache.peek()?.catalogItems.orEmpty()
        }
        deferredAlbumLists.value = DeferredAlbumLists(
            albums = albums,
            placeAlbums = placeAlbums,
            catalogFingerprint = fingerprint,
            metadataRowCount = metadataRowCount,
            albumSort = albumSort,
            localRevision = entry.localRevision,
        )
        catalogSession.restoreAlbumCaches(
            albums = albums,
            placeAlbums = placeAlbums,
            catalogItems = catalogItems,
            userAlbumCount = userAlbums.size,
            albumSort = albumSort,
            deferCoverModels = metadataRowCount > 3_000,
            coverRevisionStamp = entry.coverRevisionStamp,
        )
    }

    /** Mesma regra da grade Fotos: RAM/spill por fingerprint, rebuild só se o índice mudou. */
    private fun applySessionAlbumListsIfCurrent(
        fingerprint: GalleryCatalogFingerprint,
        metadataRowCount: Int,
        userAlbums: List<UserAlbumEntity>,
        albumSort: AlbumListSort,
    ): Boolean {
        val entry = (appContext.applicationContext as OneGalleryApplication)
            .galleryProcessAlbumListsCache.peek() ?: return false
        if (!entry.fingerprint.matchesIndex(fingerprint) || !entry.isRestorable()) return false
        applySessionAlbumListsFromEntry(entry, fingerprint, metadataRowCount, userAlbums, albumSort)
        return true
    }

    /** Monta pastas/locais a partir do catálogo local (MediaStore/bootstrap) — sem Room, mesmo caminho rápido da grade Fotos. */
    private fun scheduleAlbumListsFromLocalCatalog(
        catalogItems: List<GalleryDisplayItem>,
        visibleItems: List<GalleryDisplayItem>,
        fingerprint: GalleryCatalogFingerprint,
        userAlbums: List<UserAlbumEntity>,
        albumSort: AlbumListSort,
        localRevision: Long,
    ) {
        if (catalogItems.isEmpty()) {
            albumListsSettled = true
            refreshGalleryContentPending()
            return
        }
        albumListsBuildJob?.cancel()
        noteAlbumListsBuildStarted()
        albumListsBuildJob = viewModelScope.launch(Dispatchers.Default) {
            awaitIdleGridForAlbumLists()
            val onlyThumb = galleryPreferences.browseOnlyItemsWithThumbnail
            val albumItems = itemsForAlbumListGrouping(
                catalogItems,
                visibleItems,
                mediaCacheRepository,
                onlyItemsWithThumbnail = onlyThumb,
            )
            val placeItems = itemsForPlaceAlbumGrouping(
                catalogItems,
                visibleItems,
                mediaCacheRepository,
                onlyItemsWithThumbnail = onlyThumb,
            )
            val pending = deferredAlbumLists.value
            if (!onlyThumb &&
                pending.albums.isNotEmpty() &&
                pending.catalogFingerprint?.matchesIndex(fingerprint) == true &&
                pending.albumSort == albumSort &&
                pending.localRevision == localRevision &&
                !albumListsNeedCoverPass(pending.albums, pending.placeAlbums)
            ) {
                return@launch
            }
            fun publish(
                albums: List<MediaAlbum>,
                placeAlbums: List<MediaAlbum>,
            ) {
                if (albums.isEmpty() && placeAlbums.isEmpty()) return
                applySessionAlbumListsFromEntry(
                    GalleryProcessAlbumListsCache.Entry(
                        albums = albums,
                        placeAlbums = placeAlbums,
                        fingerprint = fingerprint,
                        localRevision = localRevision,
                        albumListSort = albumSort,
                        coverRevisionStamp = 0L,
                    ),
                    fingerprint,
                    fingerprint.rowCount,
                    userAlbums,
                    albumSort,
                )
                persistProcessAlbumLists(
                    albums = albums,
                    placeAlbums = placeAlbums,
                    fingerprint = fingerprint,
                    localRevision = localRevision,
                    albumSort = albumSort,
                    coverRevisionStamp = 0L,
                )
            }
            val skeletonAlbums = buildAlbums(
                albumItems,
                userAlbums,
                albumSort,
                albumCoverLocalIndex,
                mediaCacheRepository,
                resolveCoverModels = false,
            )
            val skeletonPlaces = sortPlaceAlbums(
                buildPlaceAlbums(
                    placeItems,
                    albumCoverLocalIndex,
                    mediaCacheRepository,
                    resolveCoverModels = false,
                ),
                albumSort,
            )
            awaitIdleGridForAlbumLists()
            publish(skeletonAlbums, skeletonPlaces)
            awaitIdleGridForAlbumLists()
            publish(
                buildAlbums(
                    albumItems,
                    userAlbums,
                    albumSort,
                    albumCoverLocalIndex,
                    mediaCacheRepository,
                    resolveCoverModels = true,
                ),
                sortPlaceAlbums(
                    buildPlaceAlbums(
                        placeItems,
                        albumCoverLocalIndex,
                        mediaCacheRepository,
                        resolveCoverModels = true,
                    ),
                    albumSort,
                ),
            )
            albumCoverResolveCompleted = true
        }
        val localAlbumJob = albumListsBuildJob
        localAlbumJob?.invokeOnCompletion { cause ->
            noteAlbumListsBuildFinished(localAlbumJob, cause)
        }
    }

    /** A grade de fotos não espera. A lista de álbuns espera a rolagem parar. */
    private suspend fun awaitIdleGridForAlbumLists() {
        while (GalleryGridScrollGate.isUserScrollingGrid) {
            delay(48)
        }
    }

    /** Álbuns vêm do índice Room em paralelo ao catálogo da grade — spill/RAM só aceleram reabertura. */
    private fun scheduleAlbumListsFromMetadata(
        metadata: List<SyncMetadataEntity>,
        userAlbums: List<UserAlbumEntity>,
        albumSort: AlbumListSort,
    ) {
        val app = appContext.applicationContext as OneGalleryApplication
        if (metadata.isEmpty()) {
            val spillFingerprint = GalleryAlbumLibrarySession.resolveWhenMetadataEmpty(
                app.galleryProcessAlbumListsCache,
                app.galleryProcessCatalogCache,
            )
            if (spillFingerprint != null &&
                applySessionAlbumListsIfCurrent(
                    fingerprint = spillFingerprint,
                    metadataRowCount = spillFingerprint.rowCount,
                    userAlbums = userAlbums,
                    albumSort = albumSort,
                )
            ) {
                return
            }
            val bootstrapSnap = galleryBootstrap.value
            if (bootstrapSnap != null && bootstrapSnap.catalogItems.isNotEmpty()) {
                val fingerprint = bootstrapSnap.fingerprint
                    ?: GalleryCatalogFingerprint.fromDisplayPaths(
                        bootstrapSnap.catalogItems.map { it.canonicalPath },
                    )
                scheduleAlbumListsFromLocalCatalog(
                    catalogItems = bootstrapSnap.catalogItems,
                    visibleItems = bootstrapSnap.visibleItems,
                    fingerprint = fingerprint,
                    userAlbums = userAlbums,
                    albumSort = albumSort,
                    localRevision = catalogSession.lastBundle?.localRevision
                        ?: localMediaRepository.localGalleryRevision.value,
                )
                app.syncCoordinator.warmLocalIndexIfEmpty()
                return
            }
            val catalogEntry = app.galleryProcessCatalogCache.peek()?.takeIf { it.isRestorable() }
            if (catalogEntry != null && catalogEntry.catalogItems.isNotEmpty()) {
                scheduleAlbumListsFromLocalCatalog(
                    catalogItems = catalogEntry.catalogItems,
                    visibleItems = catalogEntry.visibleItems,
                    fingerprint = catalogEntry.fingerprint,
                    userAlbums = userAlbums,
                    albumSort = albumSort,
                    localRevision = catalogEntry.localRevision,
                )
                app.syncCoordinator.warmLocalIndexIfEmpty()
                return
            }
            albumListsBuildJob?.cancel()
            noteAlbumListsBuildStarted()
            albumListsBuildJob = viewModelScope.launch(Dispatchers.IO) {
                delay(GalleryLargeLibrary.WARM_LOCAL_INDEX_DEFER_MS)
                val localBundle = GalleryLocalBootstrap.buildSnapshotBundle(
                    localMediaRepository = localMediaRepository,
                    mediaCacheRepository = mediaCacheRepository,
                    userAlbums = userAlbums,
                    localRevision = localMediaRepository.localGalleryRevision.value,
                    onlyItemsWithThumbnail = galleryPreferences.browseOnlyItemsWithThumbnail,
                ) ?: return@launch
                scheduleAlbumListsFromLocalCatalog(
                    catalogItems = localBundle.catalogItems,
                    visibleItems = localBundle.visibleItems,
                    fingerprint = localBundle.fingerprint,
                    userAlbums = userAlbums,
                    albumSort = albumSort,
                    localRevision = localBundle.localRevision,
                )
            }
            val warmAlbumJob = albumListsBuildJob
            warmAlbumJob?.invokeOnCompletion { cause ->
                if (cause == null && albumListsBuildJob === warmAlbumJob) {
                    albumListsSettled = true
                }
                refreshGalleryContentPending()
            }
            app.syncCoordinator.warmLocalIndexIfEmpty()
            return
        }
        val fingerprint = GalleryCatalogFingerprint.from(metadata)
        GalleryAlbumLibrarySession.resolveFromProcessCache(
            metadata = metadata,
            userAlbums = userAlbums,
            albumSort = albumSort,
            albumCache = app.galleryProcessAlbumListsCache,
            catalogFingerprint = fingerprint,
        )?.let { entry ->
            applySessionAlbumListsFromEntry(entry, fingerprint, metadata.size, userAlbums, albumSort)
            if (!albumListsNeedCoverPass(entry.albums, entry.placeAlbums)) return
        }
        if (applySessionAlbumListsIfCurrent(fingerprint, metadata.size, userAlbums, albumSort)) {
            val restored = deferredAlbumLists.value
            if (!albumListsNeedCoverPass(restored.albums, restored.placeAlbums)) return
        }
        val pending = deferredAlbumLists.value
        val sessionLocalRevision = catalogSession.lastBundle?.localRevision
            ?: localMediaRepository.localGalleryRevision.value
        if (pending.catalogFingerprint?.matchesIndex(fingerprint) == true &&
            pending.metadataRowCount == metadata.size &&
            pending.albumSort == albumSort &&
            pending.localRevision == sessionLocalRevision &&
            pending.albums.isNotEmpty() &&
            !albumListsNeedCoverPass(pending.albums, pending.placeAlbums)
        ) {
            return
        }
        albumListsBuildJob?.cancel()
        noteAlbumListsBuildStarted()
        albumListsBuildJob = viewModelScope.launch(Dispatchers.Default) {
            awaitIdleGridForAlbumLists()
            val deferCovers = metadata.size > 3_000
            val catalogItems = latestCatalogItems
            fun publishLists(
                albums: List<MediaAlbum>,
                placeAlbums: List<MediaAlbum>,
                coverRevisionStamp: Long,
            ) {
                deferredAlbumLists.value = DeferredAlbumLists(
                    albums = albums,
                    placeAlbums = placeAlbums,
                    catalogFingerprint = fingerprint,
                    metadataRowCount = metadata.size,
                    albumSort = albumSort,
                    localRevision = catalogSession.lastBundle?.localRevision
                        ?: localMediaRepository.localGalleryRevision.value,
                )
                catalogSession.restoreAlbumCaches(
                    albums = albums,
                    placeAlbums = placeAlbums,
                    catalogItems = catalogItems,
                    userAlbumCount = userAlbums.size,
                    albumSort = albumSort,
                    deferCoverModels = deferCovers,
                    coverRevisionStamp = coverRevisionStamp,
                )
                persistProcessAlbumLists(
                    albums = albums,
                    placeAlbums = placeAlbums,
                    fingerprint = fingerprint,
                    localRevision = catalogSession.lastBundle?.localRevision
                        ?: localMediaRepository.localGalleryRevision.value,
                    albumSort = albumSort,
                    coverRevisionStamp = coverRevisionStamp,
                )
            }
            val coverRevisionStamp =
                syncCoordinator.albumCoverRevisions.value.values.fold(0L) { acc, stamp -> acc xor stamp }
            val onlyThumb = galleryPreferences.browseOnlyItemsWithThumbnail
            val skeletonAlbums = GalleryAlbumIndexBuilder.buildFolderAlbums(
                metadata = metadata,
                userAlbums = userAlbums,
                sort = albumSort,
                albumCoverLocalIndex = albumCoverLocalIndex,
                mediaCacheRepository = mediaCacheRepository,
                localMediaRepository = localMediaRepository,
                onlyItemsWithThumbnail = onlyThumb,
                resolveCoverModels = false,
            )
            val skeletonPlaces = GalleryAlbumIndexBuilder.buildPlaceAlbums(
                metadata = metadata,
                sort = albumSort,
                albumCoverLocalIndex = albumCoverLocalIndex,
                mediaCacheRepository = mediaCacheRepository,
                localMediaRepository = localMediaRepository,
                onlyItemsWithThumbnail = onlyThumb,
                resolveCoverModels = false,
            )
            awaitIdleGridForAlbumLists()
            publishLists(skeletonAlbums, skeletonPlaces, coverRevisionStamp)
            awaitIdleGridForAlbumLists()
            val withCovers = GalleryAlbumIndexBuilder.buildFolderAlbums(
                metadata = metadata,
                userAlbums = userAlbums,
                sort = albumSort,
                albumCoverLocalIndex = albumCoverLocalIndex,
                mediaCacheRepository = mediaCacheRepository,
                localMediaRepository = localMediaRepository,
                onlyItemsWithThumbnail = onlyThumb,
                resolveCoverModels = true,
            )
            val placesWithCovers = GalleryAlbumIndexBuilder.buildPlaceAlbums(
                metadata = metadata,
                sort = albumSort,
                albumCoverLocalIndex = albumCoverLocalIndex,
                mediaCacheRepository = mediaCacheRepository,
                localMediaRepository = localMediaRepository,
                onlyItemsWithThumbnail = onlyThumb,
                resolveCoverModels = true,
            )
            awaitIdleGridForAlbumLists()
            publishLists(withCovers, placesWithCovers, coverRevisionStamp)
            albumCoverResolveCompleted = true
        }
        val metadataAlbumJob = albumListsBuildJob
        metadataAlbumJob?.invokeOnCompletion { cause ->
            noteAlbumListsBuildFinished(metadataAlbumJob, cause)
        }
    }

    /** Lista em cache sem nenhuma foto de capa ainda precisa do passe que escolhe a miniatura. */
    private fun albumListsNeedCoverPass(
        albums: List<MediaAlbum>,
        placeAlbums: List<MediaAlbum>,
    ): Boolean {
        if (albumCoverResolveCompleted) return false
        if (albums.any { it.coverModel.isPaintableAlbumCoverModel() }) return false
        if (placeAlbums.any { it.coverModel.isPaintableAlbumCoverModel() }) return false
        return true
    }

    private fun albumListsForUi(
        albumLists: DeferredAlbumLists,
        fingerprint: GalleryCatalogFingerprint,
        catalogItems: List<GalleryDisplayItem>,
        placeCatalogItems: List<GalleryDisplayItem>,
        userAlbums: List<UserAlbumEntity>,
        albumSort: AlbumListSort,
        deferAlbumCoverModels: Boolean,
        coverRevisionStamp: Long,
    ): Pair<List<MediaAlbum>, List<MediaAlbum>> {
        val onlyThumb = galleryPreferences.browseOnlyItemsWithThumbnail
        val sessionLocalRevision = catalogSession.lastBundle?.localRevision
            ?: localMediaRepository.localGalleryRevision.value
        if (!onlyThumb &&
            albumLists.albums.isNotEmpty() &&
            albumLists.catalogFingerprint?.matchesIndex(fingerprint) == true &&
            albumLists.localRevision == sessionLocalRevision
        ) {
            if (albumLists.albumSort == albumSort) {
                return albumLists.albums to albumLists.placeAlbums
            }
            return sortMediaAlbums(albumLists.albums, albumSort) to
                sortPlaceAlbums(albumLists.placeAlbums, albumSort)
        }
        if (catalogItems.size < DEFER_ALBUM_LISTS_MIN_ITEMS || onlyThumb) {
            val folderItems = if (onlyThumb) {
                filterVisibleForGalleryBrowse(catalogItems, mediaCacheRepository, true)
            } else {
                catalogItems
            }
            val placeItems = if (onlyThumb) {
                filterVisibleForGalleryBrowse(placeCatalogItems, mediaCacheRepository, true)
            } else {
                placeCatalogItems
            }
            return catalogSession.albumsFor(
                catalogItems = folderItems,
                userAlbums = userAlbums,
                albumSort = albumSort,
                deferCoverModels = deferAlbumCoverModels,
                albumCoverLocalIndex = albumCoverLocalIndex,
                mediaCacheRepository = mediaCacheRepository,
                coverRevisionStamp = coverRevisionStamp,
            ) to catalogSession.placeAlbumsFor(
                catalogItems = placeItems,
                albumSort = albumSort,
                deferCoverModels = deferAlbumCoverModels,
                albumCoverLocalIndex = albumCoverLocalIndex,
                mediaCacheRepository = mediaCacheRepository,
                coverRevisionStamp = coverRevisionStamp,
            )
        }
        return albumLists.albums to albumLists.placeAlbums
    }

    private data class GalleryStateInputs(
        val snapshot: LibrarySnapshot,
        val controls: UiControls,
        val coverRevisions: Map<String, Long>,
        val hydrated: Boolean,
        val albumLists: DeferredAlbumLists,
    )

    private val galleryStateInputs = combine(
        effectiveLibrarySnapshot,
        uiControls,
        syncCoordinator.albumCoverRevisions,
        indexHydrated,
        deferredAlbumLists,
    ) { snapshot, controls, coverRevisions, hydrated, albumLists ->
        GalleryStateInputs(snapshot, controls, coverRevisions, hydrated, albumLists)
    }

    private val galleryUiStateCore = galleryStateInputs
        .map { inputs -> buildGalleryUiState(inputs, GalleryGridPagination.initialLimit) }
        .flowOn(Dispatchers.Default)
        .stateIn(
            viewModelScope,
            SharingStarted.Eagerly,
            initialGalleryUiState(),
        )

    val state: StateFlow<GalleryUiState> = combine(
        galleryUiStateCore,
        gridWindowLimit,
    ) { core, limit ->
        if (core.gridWindowLimit == limit) core else core.copy(gridWindowLimit = limit)
    }.stateIn(
        viewModelScope,
        SharingStarted.Eagerly,
        initialGalleryUiState(),
    )

    /**
     * Grade de fotos. O [state] continua alimentando álbuns, mapa e detalhe.
     * Esta publicação só troca quando a lista parou, num único passo.
     */
    private val publishedPhotoGridBacking = MutableStateFlow(state.value.toGridPublication())
    val publishedPhotoGrid: StateFlow<GalleryGridPublication> = publishedPhotoGridBacking.asStateFlow()

    init {
        viewModelScope.launch {
            state.collectLatest { ui ->
                publishPhotoGridFrame(ui.toGridPublication())
            }
        }
        viewModelScope.launch {
            syncCoordinator.recalledOriginalsEpoch.collect {
                publishPhotoGridFrame(state.value.toGridPublication())
            }
        }
    }

    /**
     * A primeira janela visível já foi pintada, ou a grade vazia apareceu depois do snapshot.
     * Não espera a biblioteca inteira nem os álbuns.
     */
    fun reportGalleryFirstWindowPainted() {
        if (galleryUsableReported) return
        galleryUsableReported = true
        refreshGalleryContentPending()
        syncCoordinator.markGalleryUsableForAutoSync()
    }

    private fun initialGalleryUiState(): GalleryUiState {
        val snap = galleryBootstrap.value ?: return GalleryUiState(isLoading = true)
        val libraryItems = catalogSession.sortedLibraryItems(
            snap.visibleItems,
            galleryPreferences.sortOrder,
        )
        val restoredAlbums = deferredAlbumLists.value
        return GalleryUiState(
            isLoading = false,
            libraryItems = libraryItems,
            items = libraryItems,
            albums = restoredAlbums.albums,
            placeAlbums = restoredAlbums.placeAlbums,
            userAlbums = snap.userAlbums,
            albumListSort = galleryPreferences.albumListSort,
            indexHydrated = true,
            gridWindowLimit = GalleryGridPagination.initialLimit,
        )
    }

    private fun buildGalleryUiState(
        inputs: GalleryStateInputs,
        gridLimit: Int,
    ): GalleryUiState {
        val snapshot = inputs.snapshot
        val controls = inputs.controls
        val coverRevisions = inputs.coverRevisions
        val hydrated = inputs.hydrated
        val albumLists = inputs.albumLists
        coverRevisions.forEach { (key, stamp) ->
            val previous = lastAlbumCoverRevisions[key]
            if (previous != null && previous != stamp) {
                albumCoverLocalIndex.invalidateKey(key)
            }
        }
        lastAlbumCoverRevisions = coverRevisions
        val snapshotReady = snapshot.assembled ||
            snapshot.catalogItems.isNotEmpty() ||
            snapshot.visibleItems.isNotEmpty()
        if (!initialLibrarySnapshotApplied && snapshotReady) {
            initialLibrarySnapshotApplied = true
            loading.value = false
        }
        val catalogItems = snapshot.catalogItems
        val visibleItems = snapshot.visibleItems
        latestCatalogItems = catalogItems
        latestLibraryItems = visibleItems
        albumCoverLocalIndex.saveChoicesIfDirty(albumCoverChoiceFile)
        val userAlbums = snapshot.userAlbums
        // A grade de fotos sai do snapshot. Agrupar álbuns e conferir capa
        // arquivo a arquivo fica no job de álbuns, para a bolinha não esperar isso.
        val displayAlbums = albumLists.albums
        val displayPlaceAlbums = albumLists.placeAlbums
        val libraryItems = catalogSession.sortedLibraryItems(visibleItems, controls.order)
        val items = catalogSession.browseItemsFor(
            visibleItems,
            controls.browseFilter,
            controls.order,
            mediaCacheRepository,
        )
        val albumFilter = (controls.browseFilter as? GalleryBrowseFilter.AlbumFolder)?.name
        val placeBrowse = controls.browseFilter as? GalleryBrowseFilter.Place
        val locationFilter = placeBrowse?.displayName
        val placeBrowseMatchKey = placeBrowse?.matchKey

        return GalleryUiState(
            isLoading = controls.isLoading,
            libraryItems = libraryItems,
            items = items,
            albums = displayAlbums,
            placeAlbums = displayPlaceAlbums,
            userAlbums = userAlbums,
            albumFilter = albumFilter,
            locationFilter = locationFilter,
            placeBrowseMatchKey = placeBrowseMatchKey,
            sortOrder = controls.order,
            albumListSort = controls.albumSort,
            selectionMode = selectionMode.value,
            selectedPaths = selectedPaths.value,
            albumSelectionMode = controls.albumSelecting,
            selectedAlbumTitles = controls.selectedAlbums,
            error = controls.error,
            indexHydrated = hydrated,
            geoItems = catalogSession.geoItems(),
            albumCoverRevisions = coverRevisions,
            gridWindowLimit = gridLimit,
        )
    }

    private suspend fun publishPhotoGridFrame(candidate: GalleryGridPublication) {
        val recalled = syncCoordinator.recalledOriginalFiles()
        val patched = candidate.applyingRecalledOriginals(recalled)
        val current = publishedPhotoGridBacking.value
        if (samePhotoGridFrame(current, patched)) return
        val dropped = patched.removedPhotoPaths(current)
        if (!patched.replacesPhotoGridImmediately(current)) {
            while (GalleryGridScrollGate.isUserScrollingGrid) {
                delay(48)
            }
        }
        val latest = state.value.toGridPublication()
            .applyingRecalledOriginals(syncCoordinator.recalledOriginalFiles())
            .withoutPaths(optimisticRemovedPaths.value)
            .withoutPaths(dropped)
        if (!samePhotoGridFrame(publishedPhotoGridBacking.value, latest)) {
            publishedPhotoGridBacking.value = latest
        }
    }

    /**
     * Lista que estava na grade no toque. O filtro de álbum do ViewModel é
     * compartilhado e pode ainda ser o álbum anterior quando a foto abre.
     */
    private var detailSessionAnchor: String? = null
    private var detailSessionPaths: List<String>? = null
    private var detailSessionItems: List<GalleryDisplayItem>? = null

    private var stagedGridExpand: GridExpandOrigin? = null

    fun stageGridExpand(origin: GridExpandOrigin) {
        val previous = stagedGridExpand
        stagedGridExpand = origin
        if (previous != null && previous.bitmap !== origin.bitmap) {
            releaseGridExpandBitmap(previous)
        }
    }

    fun takeGridExpand(anchorPath: String): GridExpandOrigin? {
        val staged = stagedGridExpand ?: return null
        if (staged.canonicalPath != anchorPath) return null
        stagedGridExpand = null
        return staged
    }

    fun beginDetailSession(anchorPath: String, browseItems: List<GalleryDisplayItem>) {
        if (browseItems.isEmpty() || browseItems.none { it.canonicalPath == anchorPath }) {
            detailSessionAnchor = null
            detailSessionPaths = null
            detailSessionItems = null
            return
        }
        detailSessionAnchor = anchorPath
        detailSessionItems = browseItems
        detailSessionPaths = browseItems.map { it.canonicalPath }
    }

    fun detailSessionItems(anchorPath: String): List<GalleryDisplayItem> {
        if (detailSessionAnchor != anchorPath) return emptyList()
        return detailSessionItems.orEmpty()
    }

    fun detailSessionPaths(anchorPath: String): List<String>? {
        if (detailSessionAnchor != anchorPath) return null
        return detailSessionPaths
    }

    fun clearBrowseFilters() {
        browseFilter.value = GalleryBrowseFilter.All
        detailSessionAnchor = null
        detailSessionPaths = null
        detailSessionItems = null
        clearSelection()
    }

    private fun applyBrowseFilter(next: GalleryBrowseFilter) {
        if (browseFilter.value != next && next != GalleryBrowseFilter.All) {
            gridWindowLimit.value = GalleryGridPagination.initialLimit
        }
        browseFilter.value = next
    }

    /** Aba Fotos já aberta — barra inferior tocada de novo. */
    fun requestGalleryScrollToTop() {
        _galleryScrollToTopRequests.update { it + 1 }
    }

    /** Aba Álbuns já aberta — barra inferior tocada de novo. */
    fun requestAlbumsScrollToTop() {
        _albumsScrollToTopRequests.update { it + 1 }
    }

    fun requestPlacesMapFocus(latitude: Double, longitude: Double) {
        pendingPlacesMapFocus = PlacesMapFocus(latitude, longitude)
    }

    /** Lê e limpa o foco pedido antes de abrir [com.onegallery.sync.ui.places.PlacesMapScreen]. */
    fun consumePlacesMapFocus(): PlacesMapFocus? {
        val focus = pendingPlacesMapFocus
        pendingPlacesMapFocus = null
        return focus
    }

    fun setAlbumFilter(album: String?) {
        applyBrowseFilter(
            if (album == null) GalleryBrowseFilter.All else GalleryBrowseFilter.AlbumFolder(album),
        )
        clearSelection()
        if (album != null) {
            viewModelScope.launch(Dispatchers.IO) {
                prefetchBrowseThumbnailsForFolder(album)
            }
        }
    }

    fun setPlaceFilter(displayName: String?, matchKey: String? = null) {
        val placeKey = displayName?.let { matchKey ?: PlaceMatchKey.legacyLabel(it).encode() }
        applyBrowseFilter(
            if (displayName == null || placeKey == null) {
                GalleryBrowseFilter.All
            } else {
                GalleryBrowseFilter.Place(displayName = displayName, matchKey = placeKey)
            },
        )
        clearSelection()
        if (placeKey != null) {
            viewModelScope.launch(Dispatchers.IO) {
                prefetchBrowseThumbnailsForPlace(placeKey, displayName)
            }
        }
    }

    /** Abre filtro a partir do rótulo salvo na foto (mapa / detalhes). */
    fun setPlaceFilterFromLocationLabel(locationLabel: String) {
        val components = PlaceComponents.fromGeocoderLabel(locationLabel)
        if (components != null && components.hasAnyNamedLevel()) {
            val matchKey = components.preferredBrowseKey(locationLabel).encode()
            setPlaceFilter(components.regionDisplayTitle().ifBlank { locationLabel }, matchKey)
        } else {
            setPlaceFilter(locationLabel)
        }
    }

    /** Abre o álbum de país e estado desta foto. */
    fun setPlaceFilterFromItem(item: GalleryDisplayItem) {
        val geoKey = item.preferredPlaceBrowseEncodedKey()
        if (geoKey != null) {
            setPlaceFilter(placeAlbumTitleForGroup(listOf(item), coverItem = item), geoKey)
            return
        }
        val label = item.locationLabel?.trim().orEmpty()
        if (label.isNotEmpty()) setPlaceFilterFromLocationLabel(label)
    }

    fun setSortOrder(order: GallerySortOrder) {
        if (sortOrder.value == order) return
        sortOrder.value = order
        galleryPreferences.sortOrder = order
        requestGalleryScrollToTop()
    }

    fun setAlbumListSort(sort: AlbumListSort) {
        if (albumListSort.value == sort) return
        albumListSort.value = sort
        galleryPreferences.albumListSort = sort
        requestAlbumsScrollToTop()
    }

    /** Reaplica cache/local no índice da galeria (ex.: após baixar original no detalhe). */
    fun notifyLocalDisplayChanged() {
        syncCoordinator.notifyGalleryDisplayRefresh()
    }

    private data class AlbumWarmRequest(
        val albums: List<MediaAlbum>,
        val revisions: Map<String, Long>,
    )

    /** Decodifica só as capas visíveis e a folga curta abaixo, com a grade de álbuns parada. */
    fun warmAlbumCoversInWindow(
        albums: List<MediaAlbum>,
        revisions: Map<String, Long>,
    ) {
        if (albums.isEmpty()) return
        albumWarmPending.set(AlbumWarmRequest(albums, revisions))
        if (albumWarmJob?.isActive == true) return
        albumWarmJob = viewModelScope.launch(Dispatchers.IO) {
            while (true) {
                val request = albumWarmPending.getAndSet(null) ?: break
                albumCoverWarmer.warm(request.albums, request.revisions, ::liveAlbumCoverFor)
            }
        }
    }

    /** Capa ao rolar a grade: foto ou vídeo com miniatura local mais recente (sem rede). */
    suspend fun liveAlbumCoverFor(album: MediaAlbum): LiveAlbumCover {
        val removed = optimisticRemovedPaths.value
        val items = itemsForAlbumCover(album).let { pool ->
            if (removed.isEmpty()) pool else pool.filter { it.canonicalPath !in removed }
        }
        if (items.isEmpty()) {
            if (removed.isNotEmpty()) {
                return LiveAlbumCover(displayModel = null, sourceItem = null)
            }
            return LiveAlbumCover(displayModel = album.coverModel, sourceItem = null)
        }
        val item = albumCoverLocalIndex.stickyCoverItem(
            album.bucketId,
            items,
            mediaCacheRepository,
        )
        val resolved = item?.let { resolveGalleryCoverModel(it, mediaCacheRepository) }
        val model = resolved ?: if (removed.isEmpty()) album.coverModel else null
        val primaryPath = item?.canonicalPath
        val alternates = items.asSequence()
            .filter { it.canonicalPath != primaryPath && it.hasCheapAlbumCoverSource(mediaCacheRepository) }
            .sortedByDescending { it.sortTimestamp }
            .take(6)
            .toList()
        albumCoverLocalIndex.saveChoicesIfDirty(albumCoverChoiceFile)
        return LiveAlbumCover(displayModel = model, sourceItem = item, alternates = alternates)
    }

    private fun detectAlbumCoverSignatureChanges(catalogItems: List<GalleryDisplayItem>): Set<String> {
        if (catalogItems.isEmpty()) return emptySet()
        val changed = mutableSetOf<String>()
        val onlyThumb = galleryPreferences.browseOnlyItemsWithThumbnail
        val folderPool = itemsForAlbumListGrouping(
            catalogItems,
            latestLibraryItems,
            mediaCacheRepository,
            onlyItemsWithThumbnail = onlyThumb,
        )
        folderPool.groupBy { it.albumName }.forEach { (name, browsable) ->
            val key = "album:$name"
            val signature = albumCoverLocalIndex.stickyCoverSignature(
                key,
                browsable,
                mediaCacheRepository,
            )
            val previous = folderAlbumCoverSignature.put(key, signature)
            if (previous != signature && (previous != null || signature != 0L)) {
                changed.add(key)
            }
        }
        groupDisplayItemsForPlaceAlbums(
            itemsForPlaceAlbumGrouping(
                catalogItems,
                latestLibraryItems,
                mediaCacheRepository,
                onlyItemsWithThumbnail = onlyThumb,
            ),
        ).forEach { (encoded, group) ->
            val key = "place:$encoded"
            val signature = albumCoverLocalIndex.stickyCoverSignature(
                key,
                group,
                mediaCacheRepository,
            )
            val previous = placeAlbumCoverSignature.put(key, signature)
            if (previous != signature && (previous != null || signature != 0L)) {
                changed.add(key)
            }
        }
        return changed
    }

    private suspend fun prefetchBrowseThumbnailsForFolder(albumName: String) {
        val items = latestLibraryItems.filter { it.albumName == albumName }
        prefetchBrowseThumbnails(items, coverBucketId = "album:$albumName")
    }

    private suspend fun prefetchBrowseThumbnailsForPlace(encodedMatchKey: String, albumTitle: String? = null) {
        val items = collapseItemsForPlaceAlbums(latestLibraryItems).filter { item ->
            if (encodedMatchKey.isNotBlank()) {
                item.matchesPlaceAlbumBucket(encodedMatchKey)
            } else {
                albumTitle != null && item.locationLabel == albumTitle
            }
        }
        prefetchBrowseThumbnails(items, coverBucketId = "place:$encodedMatchKey")
    }

    private suspend fun prefetchBrowseThumbnails(
        items: List<GalleryDisplayItem>,
        coverBucketId: String,
    ) {
        if (items.isEmpty()) return
        val ordered = items.sortedBy(sortOrder.value)
        val paths = linkedSetOf<String>()
        ordered.firstOrNull { itemNeedsGeneratedThumbnail(it) }?.canonicalPath?.let { paths.add(it) }
        resolveAlbumCoverItem(items, mediaCacheRepository)
            ?.takeIf { itemNeedsGeneratedThumbnail(it) }
            ?.canonicalPath
            ?.let { paths.add(it) }
        ordered
            .asSequence()
            .filter { itemNeedsGeneratedThumbnail(it) }
            .take(48)
            .forEach { paths.add(it.canonicalPath) }
        prefetchThumbnailPathsParallel(paths.toList())
        if (paths.isNotEmpty()) {
            syncCoordinator.bumpAlbumCoverRevisionsForBucketIds(setOf(coverBucketId))
        }
    }

    /** Miniaturas não são baixadas na rolagem — só o sincronismo grava JPEG. */
    fun prefetchGridThumbnails(canonicalPaths: List<String>) = Unit

    private suspend fun prefetchThumbnailPathsParallel(
        paths: List<String>,
        lightweightPrefetch: Boolean = false,
        videoAggressive: Boolean = false,
    ) {
        if (paths.isEmpty()) return
        var cachedCount = 0
        supervisorScope {
            val semaphore = Semaphore(GRID_THUMB_PREFETCH_PARALLEL)
            paths.map { path ->
                async {
                    semaphore.withPermit {
                        val row = latestCatalogItems.find { it.canonicalPath == path }
                        val cloudOnly = row != null &&
                            row.isCloudBackedGalleryItem() &&
                            row.localUri == null
                        galleryThumbnailCache.ensureThumbnailCached(
                            path,
                            preferCloudFirst = cloudOnly,
                            lightweightPrefetch = lightweightPrefetch,
                            cloudVideoAggressive = videoAggressive ||
                                row?.kind == MediaKind.VIDEO,
                        ).getOrNull()
                        if (gridThumbnailCached(path)) {
                            cachedCount++
                            GalleryThumbRevisionBus.onThumbnailCommitted(path)
                        }
                    }
                }
            }.awaitAll()
        }
        GalleryPerfLogger.log(
            "grid-thumb-prefetch count=${paths.size} cached=$cachedCount",
        )
    }

    private companion object {
        const val GRID_THUMB_PREFETCH_PARALLEL = 3
        const val GRID_THUMB_PREFETCH_BATCH = 24
        const val DEFER_ALBUM_LISTS_MIN_ITEMS = 800
    }

    private fun gridThumbnailCached(canonicalPath: String): Boolean {
        val item = latestCatalogItems.find { it.canonicalPath == canonicalPath }
        if (item == null) {
            return mediaCacheRepository.displayableThumbnailIfCached(canonicalPath) != null
        }
        if (item.kind == MediaKind.VIDEO) {
            return item.resolvedGalleryGridThumbFile(mediaCacheRepository) != null
        }
        if (item.localUri != null) return true
        return mediaCacheRepository.displayableThumbnailIfCached(
            item.canonicalPath,
            item.oneDriveItemId,
        ) != null
    }

    private fun itemNeedsGeneratedThumbnail(item: GalleryDisplayItem): Boolean {
        if (!GalleryMapper.supportsGeneratedThumbnail(item.displayName)) return false
        val isVideo = item.kind == com.onegallery.sync.data.local.MediaKind.VIDEO
        if (
            mediaCacheRepository.galleryThumbnailResolved(
                item.canonicalPath,
                item.oneDriveItemId,
                requireVideoAcceptable = isVideo,
            ) != null
        ) {
            return false
        }
        if (!isVideo && item.localUri != null) return false
        if (item.oneDriveItemId != null) return true
        if (item.localMediaId != null) return true
        if (item.localUri != null) return true
        return false
    }

    private fun itemsForAlbumCover(album: MediaAlbum): List<GalleryDisplayItem> {
        val catalog = latestCatalogItems
        if (catalog.isEmpty() && latestLibraryItems.isEmpty()) return emptyList()
        val onlyThumb = galleryPreferences.browseOnlyItemsWithThumbnail
        return when {
            album.bucketId.startsWith("place:") -> {
                val encoded = album.bucketId.removePrefix("place:")
                val matchKey = PlaceMatchKey.decode(encoded)
                itemsForPlaceAlbumGrouping(
                    catalog,
                    latestLibraryItems,
                    mediaCacheRepository,
                    onlyItemsWithThumbnail = onlyThumb,
                ).filter { item ->
                    matchKey?.let { item.matchesPlace(it, album.title) }
                        ?: (item.locationLabel == album.title)
                }
            }
            else -> itemsForAlbumListGrouping(
                catalog,
                latestLibraryItems,
                mediaCacheRepository,
                onlyItemsWithThumbnail = onlyThumb,
            ).filter { it.albumName == album.filterKey }
        }
    }

    fun refresh() {
        val app = appContext.applicationContext as? OneGalleryApplication ?: return
        app.syncTaskLauncher.runBidirectionalSync(userInitiated = true)
    }

    fun enterSelectionMode(initialPath: String? = null) {
        selectionMode.value = true
        if (initialPath != null) {
            selectedPaths.update { it + initialPath }
        }
    }

    fun toggleSelection(canonicalPath: String) {
        selectedPaths.update { current ->
            if (canonicalPath in current) current - canonicalPath else current + canonicalPath
        }
    }

    fun clearSelection() {
        selectionMode.value = false
        selectedPaths.value = emptySet()
    }

    private fun toast(message: String?) {
        message?.let { userMessages.show(it) }
    }

    fun enterAlbumSelectionMode(initialTitle: String? = null) {
        albumSelectionMode.value = true
        if (initialTitle != null) {
            selectedAlbumTitles.value = setOf(initialTitle)
        }
    }

    fun toggleAlbumSelection(title: String) {
        selectedAlbumTitles.update { current ->
            val next = if (title in current) current - title else current + title
            if (next.isEmpty()) {
                albumSelectionMode.value = false
            }
            next
        }
    }

    fun clearAlbumSelection() {
        albumSelectionMode.value = false
        selectedAlbumTitles.value = emptySet()
    }

    fun renameUserAlbum(oldTitle: String, newTitle: String, onSuccess: (String) -> Unit = {}) {
        viewModelScope.launch {
            syncCoordinator.renameUserAlbum(oldTitle, newTitle)
                .onSuccess {
                    selectedAlbumTitles.update { selected ->
                        if (oldTitle in selected) (selected - oldTitle) + newTitle else selected
                    }
                    toast("Álbum renomeado para \"$newTitle\".")
                    onSuccess(newTitle)
                }
                .onFailure { toast(it.message) }
        }
    }

    fun deleteSelectedUserAlbums() {
        val titles = selectedAlbumTitles.value.toList()
        if (titles.isEmpty()) return
        viewModelScope.launch {
            syncCoordinator.deleteUserAlbums(titles)
                .onSuccess { count ->
                    toast(
                        if (count > 0) {
                            "$count álbum(ns) personalizado(s) removido(s). As fotos foram mantidas."
                        } else {
                            "Nenhum álbum personalizado para remover."
                        },
                    )
                    clearAlbumSelection()
                }
                .onFailure { toast(it.message) }
        }
    }

    fun createUserAlbum(title: String, onSuccess: (String) -> Unit = {}) {
        viewModelScope.launch {
            syncCoordinator.createUserAlbum(title)
                .onSuccess { album ->
                    toast("Álbum \"${album.title}\" criado.")
                    onSuccess(album.title)
                }
                .onFailure { toast(it.message) }
        }
    }

    fun moveSelectedToAlbum(albumTitle: String?) {
        val paths = selectedPaths.value.toList()
        if (paths.isEmpty()) return
        viewModelScope.launch {
            syncCoordinator.moveItemsToUserAlbum(paths, albumTitle)
                .onSuccess {
                    val label = albumTitle ?: "pasta original"
                    toast("${paths.size} item(ns) movidos para \"$label\".")
                    clearSelection()
                }
                .onFailure { toast(it.message) }
        }
    }

    fun canDeleteLocallyWithoutSystemPrompt(): Boolean =
        MediaStorageAccess.hasAllFilesAccess(appContext)

    fun showMessage(message: String) {
        userMessages.show(message)
    }

    fun queueDeleteAfterAllFilesAccess(paths: List<String>, onSingleRemoved: (() -> Unit)? = null) {
        if (paths.isEmpty()) return
        pendingDeleteAfterAllFilesAccess = PendingLocalMediaRemoval(paths, onSingleRemoved)
        userMessages.show(
            "Conceda “Acesso a todos os arquivos” e volte ao app — a exclusão continua sozinha.",
        )
    }

    fun queueReleaseAfterAllFilesAccess(paths: List<String>, onSingleDone: (() -> Unit)? = null) {
        if (paths.isEmpty()) return
        pendingReleaseAfterAllFilesAccess = PendingLocalMediaRemoval(paths, onSingleDone)
        userMessages.show(
            "Conceda “Acesso a todos os arquivos” e volte ao app — liberar espaço continua sozinho.",
        )
    }

    fun resumePendingLocalRemovalIfAccessGranted() {
        if (!MediaStorageAccess.hasAllFilesAccess(appContext)) return
        pendingDeleteAfterAllFilesAccess?.let { pending ->
            pendingDeleteAfterAllFilesAccess = null
            runDeleteImmediately(pending.paths, pending.onSingleDone)
        }
        pendingReleaseAfterAllFilesAccess?.let { pending ->
            pendingReleaseAfterAllFilesAccess = null
            runReleaseImmediately(pending.paths, pending.onSingleDone)
        }
    }

    fun deleteSelected() {
        val paths = selectedPaths.value.toList()
        if (paths.isEmpty()) return
        runDeleteImmediately(paths)
    }

    fun deleteSingle(canonicalPath: String, onRemoved: () -> Unit = {}) {
        runDeleteImmediately(listOf(canonicalPath), onRemoved)
    }

    private fun runDeleteImmediately(paths: List<String>, onSingleRemoved: (() -> Unit)? = null) {
        if (paths.isEmpty()) return
        applyImmediateGalleryRemoval(paths)
        onSingleRemoved?.invoke()
        viewModelScope.launch {
            syncCoordinator.deleteItemsImmediately(paths, PendingDeleteTarget.BOTH)
                .onSuccess { count ->
                    val deleted = paths.toSet()
                    coversDroppedByDelete.entries.removeAll { it.value.canonicalPath in deleted }
                    if (onSingleRemoved != null) {
                        toast("Item excluído.")
                    } else {
                        toast("$count item(ns) excluído(s).")
                        clearSelection()
                    }
                    syncCoordinator.notifyGalleryDisplayRefresh()
                }
                .onFailure {
                    if (it is DeleteCancelledException) {
                        revertImmediateGalleryRemoval(paths)
                    } else if (onSingleRemoved == null) {
                        clearSelection()
                    }
                    toast(it.message)
                }
        }
    }

    private fun applyImmediateGalleryRemoval(paths: List<String>) {
        val removed = paths.toSet()
        optimisticRemovedPaths.update { it + removed }
        publishedPhotoGridBacking.update { frame -> frame.withoutPaths(removed) }
        displayBuildCache.invalidatePaths(removed)
        val bundle = catalogSession.removeCanonicalPaths(removed, sortOrder.value)
        if (bundle != null) {
            latestCatalogItems = bundle.catalogItems
            latestLibraryItems = bundle.visibleItems
        } else {
            latestCatalogItems = latestCatalogItems.filter { it.canonicalPath !in removed }
            latestLibraryItems = latestLibraryItems.filter { it.canonicalPath !in removed }
        }
        replaceAlbumCoversAfterDeletion(removed)
        if (bundle != null) {
            val snapshot = bundle.toLibrarySnapshot()
            galleryBootstrap.value = snapshot
            persistProcessCatalog(bundle)
            scheduleAlbumListsFromLocalCatalog(
                catalogItems = snapshot.catalogItems,
                visibleItems = snapshot.visibleItems,
                fingerprint = bundle.fingerprint,
                userAlbums = snapshot.userAlbums,
                albumSort = albumListSort.value,
                localRevision = bundle.localRevision,
            )
        }
        syncCoordinator.notifyGalleryDisplayRefresh()
    }

    private fun revertImmediateGalleryRemoval(paths: List<String>) {
        val removed = paths.toSet()
        optimisticRemovedPaths.update { it - removed }
        restoreAlbumCoversAfterCancelledDeletion(removed)
        syncCoordinator.notifyGalleryDisplayRefresh()
    }

    /** Se a mídia excluída era a capa, escolhe outra na hora e manda a grade pintar de novo. */
    private fun replaceAlbumCoversAfterDeletion(removed: Set<String>) {
        val dropped = albumCoverLocalIndex.forgetCoverPaths(removed)
        if (dropped.isEmpty()) return
        coversDroppedByDelete.putAll(dropped)
        AlbumCoverBitmapCache.drop(dropped.keys)
        albumCoverLocalIndex.saveChoicesIfDirty(albumCoverChoiceFile)
        syncCoordinator.bumpAlbumCoverRevisionsForBucketIds(dropped.keys)
    }

    private fun restoreAlbumCoversAfterCancelledDeletion(removed: Set<String>) {
        val restore = coversDroppedByDelete.filterValues { it.canonicalPath in removed }
        if (restore.isEmpty()) return
        restore.keys.forEach { coversDroppedByDelete.remove(it) }
        albumCoverLocalIndex.restoreCoverChoices(restore)
        AlbumCoverBitmapCache.drop(restore.keys)
        albumCoverLocalIndex.saveChoicesIfDirty(albumCoverChoiceFile)
        syncCoordinator.bumpAlbumCoverRevisionsForBucketIds(restore.keys)
    }

    fun releaseLocalSpaceSelected() {
        val paths = selectedPaths.value.toList()
        if (paths.isEmpty()) return
        runReleaseImmediately(paths)
    }

    fun releaseSingle(canonicalPath: String, onDone: () -> Unit = {}) {
        runReleaseImmediately(listOf(canonicalPath), onDone)
    }

    private fun runReleaseImmediately(paths: List<String>, onSingleDone: (() -> Unit)? = null) {
        viewModelScope.launch {
            syncCoordinator.releaseLocalSpace(paths)
                .onSuccess { count ->
                    if (onSingleDone != null) {
                        toast("Cópia local removida; miniatura no app e arquivo no ${syncCoordinator.cloudServiceName()} mantidos.")
                        onSingleDone()
                    } else {
                        toast(
                            "$count item(ns): só a cópia local foi removida; miniatura no app e " +
                                "arquivo no ${syncCoordinator.cloudServiceName()} mantidos.",
                        )
                        clearSelection()
                    }
                }
                .onFailure { toast(it.message) }
        }
    }

}

internal fun buildAlbums(
    mirrored: List<GalleryDisplayItem>,
    userAlbums: List<UserAlbumEntity>,
    sort: AlbumListSort,
    albumCoverLocalIndex: AlbumCoverLocalIndex,
    mediaCacheRepository: MediaCacheRepository,
    resolveCoverModels: Boolean = true,
): List<MediaAlbum> {
    val grouped = dedupeGalleryDisplayItems(mirrored).groupBy { it.albumName }
    val titles = (userAlbums.map { it.title } + grouped.keys).distinct()
    val albums = titles.mapNotNull { title ->
        val rawItems = grouped[title].orEmpty()
        val items = rawItems.filter { it.isEligibleForAlbumCover(mediaCacheRepository) }
        val userMeta = userAlbums.find { it.title == title }
        if (items.isEmpty() && userMeta == null) return@mapNotNull null
        val latest = items.maxOfOrNull { it.sortTimestamp } ?: 0L
        val photoCount = items.count { it.kind == com.onegallery.sync.data.local.MediaKind.IMAGE }
        val videoCount = items.count { it.kind == com.onegallery.sync.data.local.MediaKind.VIDEO }
        MediaAlbum(
            bucketId = "album:$title",
            title = if (userMeta != null) title else SyncPaths.albumListDisplayName(title),
            filterKey = title,
            itemCount = items.size,
            photoCount = photoCount,
            videoCount = videoCount,
            coverModel = if (resolveCoverModels) {
                albumCoverLocalIndex.coverModelForKey(
                    cacheKey = "album:$title",
                    items = items,
                    mediaCacheRepository = mediaCacheRepository,
                )
            } else {
                null
            },
            sortTimestamp = latest,
            isUserManaged = userMeta != null,
            userAlbumId = userMeta?.id,
            createdAtEpoch = userMeta?.createdAtEpoch,
        )
    }
    return sortMediaAlbums(albums, sort)
}

internal fun sortMediaAlbums(albums: List<MediaAlbum>, sort: AlbumListSort): List<MediaAlbum> {
    return when (sort) {
        AlbumListSort.NAME_A_Z -> albums.sortedBy { it.title.lowercase() }
        AlbumListSort.NAME_Z_A -> albums.sortedByDescending { it.title.lowercase() }
        AlbumListSort.DATE_NEWEST -> albums.sortedByDescending { it.sortTimestamp }
    }
}

internal fun buildPlaceAlbums(
    items: List<GalleryDisplayItem>,
    albumCoverLocalIndex: AlbumCoverLocalIndex,
    mediaCacheRepository: MediaCacheRepository,
    resolveCoverModels: Boolean = true,
): List<MediaAlbum> {
    val coverPool = dedupeGalleryDisplayItems(items)
        .filter { it.isEligibleForAlbumCover(mediaCacheRepository) }
    return groupDisplayItemsForPlaceAlbums(coverPool).mapNotNull { (encodedKey, group) ->
        if (group.isEmpty()) return@mapNotNull null
        val coverItem = if (resolveCoverModels) {
            resolveAlbumCoverItem(group, mediaCacheRepository)
        } else {
            null
        }
        val title = placeAlbumTitleForGroup(group, coverItem)
        val latest = group.maxOfOrNull { it.sortTimestamp } ?: 0L
        val photoCount = group.count { it.kind == com.onegallery.sync.data.local.MediaKind.IMAGE }
        val videoCount = group.count { it.kind == com.onegallery.sync.data.local.MediaKind.VIDEO }
        MediaAlbum(
            bucketId = "place:$encodedKey",
            title = title,
            itemCount = group.size,
            photoCount = photoCount,
            videoCount = videoCount,
            coverModel = if (resolveCoverModels) {
                albumCoverLocalIndex.coverModelForKey(
                    cacheKey = "place:$encodedKey",
                    items = group,
                    mediaCacheRepository = mediaCacheRepository,
                )
            } else {
                null
            },
            sortTimestamp = latest,
        )
    }
}

internal fun sortPlaceAlbums(albums: List<MediaAlbum>, sort: AlbumListSort): List<MediaAlbum> {
    fun hierarchyKey(album: MediaAlbum): List<String> {
        val raw = album.bucketId.removePrefix("place:")
        val match = PlaceMatchKey.decode(raw)
        if (match != null && match.level != PlaceLevel.LEGACY_LABEL) {
            return when (match.level) {
                PlaceLevel.GEO_CELL -> listOf(album.title.lowercase())
                PlaceLevel.COUNTRY -> listOf(match.parts.getOrElse(0) { "" }, "", "", "")
                PlaceLevel.ADMIN_AREA -> listOf(
                    match.parts.getOrElse(0) { "" },
                    match.parts.getOrElse(1) { "" },
                    "",
                    "",
                )
                PlaceLevel.LOCALITY -> listOf(
                    match.parts.getOrElse(0) { "" },
                    match.parts.getOrElse(1) { "" },
                    match.parts.getOrElse(2) { "" },
                    "",
                )
                PlaceLevel.SUB_LOCALITY -> listOf(
                    match.parts.getOrElse(0) { "" },
                    match.parts.getOrElse(1) { "" },
                    match.parts.getOrElse(2) { "" },
                    match.parts.getOrElse(3) { "" },
                )
                PlaceLevel.LEGACY_LABEL -> listOf(match.parts.firstOrNull().orEmpty().lowercase())
            }.map { it.lowercase() }
        }
        return listOf(album.title.lowercase())
    }
    val byHierarchy = compareBy<MediaAlbum>(
        { hierarchyKey(it).getOrElse(0) { "" } },
        { hierarchyKey(it).getOrElse(1) { "" } },
        { hierarchyKey(it).getOrElse(2) { "" } },
        { hierarchyKey(it).getOrElse(3) { "" } },
    )
    return when (sort) {
        AlbumListSort.NAME_A_Z -> albums.sortedWith(byHierarchy)
        AlbumListSort.NAME_Z_A -> albums.sortedWith(byHierarchy.reversed())
        AlbumListSort.DATE_NEWEST -> albums.sortedByDescending { it.sortTimestamp }
    }
}

class GalleryViewModelFactory(
    private val localMediaRepository: LocalMediaRepository,
    private val syncCoordinator: SyncCoordinator,
    private val galleryThumbnailCache: GalleryThumbnailCache,
    private val galleryPreferences: GalleryPreferences,
    private val mediaCacheRepository: MediaCacheRepository,
    private val userMessages: AppUserMessages,
    private val appContext: Context,
) : ViewModelProvider.Factory {
    @Suppress("UNCHECKED_CAST")
    override fun <T : ViewModel> create(modelClass: Class<T>): T {
        if (modelClass.isAssignableFrom(GalleryViewModel::class.java)) {
            return GalleryViewModel(
                localMediaRepository,
                syncCoordinator,
                galleryThumbnailCache,
                galleryPreferences,
                mediaCacheRepository,
                userMessages,
                appContext,
            ) as T
        }
        throw IllegalArgumentException("Unknown ViewModel class")
    }
}

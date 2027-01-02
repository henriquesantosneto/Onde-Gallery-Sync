package com.onegallery.sync.ui.gallery

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.DriveFileMove
import androidx.compose.material.icons.outlined.RadioButtonUnchecked
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material.icons.outlined.Sort
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.Alignment
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.layout.ContentScale
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.onegallery.sync.data.local.MediaCacheRepository
import com.onegallery.sync.data.local.MediaKind
import com.onegallery.sync.data.local.MediaStorageAccess
import com.onegallery.sync.ui.albums.formatMediaCount
import com.onegallery.sync.sync.CloudSyncState
import com.onegallery.sync.sync.SyncCoordinator
import com.onegallery.sync.ui.theme.ZeroScaffoldContentInsets
import com.onegallery.sync.sync.SyncPaths
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.withContext

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun GalleryScreen(
    viewModel: GalleryViewModel,
    syncCoordinator: SyncCoordinator,
    mediaCacheRepository: MediaCacheRepository,
    galleryPreferences: GalleryPreferences,
    onOpenItem: (String) -> Unit,
    onExitAlbumFilter: () -> Unit = {},
    /** Na rota albums/browse: sem filtro ativo, volta à lista de álbuns (evita “Fotos” com aba Álbuns). */
    requiresActiveBrowseFilter: Boolean = false,
    /** Filtro vindo da rota (evita corrida com o ViewModel antes da 1ª frame). */
    routeAlbumFolderKey: String? = null,
    routePlaceMatchKey: String? = null,
    routePlaceTitle: String? = null,
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val activeSort by viewModel.photoSortOrder.collectAsStateWithLifecycle()
    val gridFrame by viewModel.publishedPhotoGrid.collectAsStateWithLifecycle()
    val selectionMode by viewModel.photoSelectionMode.collectAsStateWithLifecycle()
    val selectedPaths by viewModel.photoSelectedPaths.collectAsStateWithLifecycle()
    LaunchedEffect(routeAlbumFolderKey) {
        routeAlbumFolderKey?.let { viewModel.setAlbumFilter(it) }
    }
    LaunchedEffect(routePlaceMatchKey, routePlaceTitle) {
        if (routePlaceMatchKey != null && routePlaceTitle != null) {
            viewModel.setPlaceFilter(routePlaceTitle, routePlaceMatchKey)
        }
    }
    val libraryForGrid = if (gridFrame.libraryItems.isNotEmpty()) {
        gridFrame.libraryItems
    } else {
        state.libraryItems
    }
    val sortOffMainThread = libraryForGrid.size >= 800 || gridFrame.items.size >= 800
    val inlineBrowseGridItems = remember(
        sortOffMainThread,
        requiresActiveBrowseFilter,
        libraryForGrid,
        gridFrame.items,
        activeSort,
        routeAlbumFolderKey,
        routePlaceMatchKey,
        routePlaceTitle,
    ) {
        if (sortOffMainThread) {
            null
        } else {
            resolveBrowseGridItems(
                requiresActiveBrowseFilter = requiresActiveBrowseFilter,
                libraryItems = libraryForGrid,
                browseItemsFromState = gridFrame.items,
                sortOrder = activeSort,
                routeAlbumFolderKey = routeAlbumFolderKey,
                routePlaceMatchKey = routePlaceMatchKey,
                routePlaceTitle = routePlaceTitle,
                mediaCacheRepository = mediaCacheRepository,
            )
        }
    }
    var deferredBrowseGridItems by remember { mutableStateOf<List<GalleryDisplayItem>?>(null) }
    LaunchedEffect(
        sortOffMainThread,
        requiresActiveBrowseFilter,
        libraryForGrid,
        gridFrame.items,
        activeSort,
        routeAlbumFolderKey,
        routePlaceMatchKey,
        routePlaceTitle,
    ) {
        if (!sortOffMainThread) {
            deferredBrowseGridItems = null
            return@LaunchedEffect
        }
        val library = libraryForGrid
        val browse = gridFrame.items
        val order = activeSort
        val needsFilter = requiresActiveBrowseFilter
        val albumKey = routeAlbumFolderKey
        val placeKey = routePlaceMatchKey
        val placeTitle = routePlaceTitle
        deferredBrowseGridItems = withContext(Dispatchers.Default) {
            resolveBrowseGridItems(
                requiresActiveBrowseFilter = needsFilter,
                libraryItems = library,
                browseItemsFromState = browse,
                sortOrder = order,
                routeAlbumFolderKey = albumKey,
                routePlaceMatchKey = placeKey,
                routePlaceTitle = placeTitle,
                mediaCacheRepository = mediaCacheRepository,
            )
        }
    }
    val resolvedBrowseGridItems = when {
        !sortOffMainThread -> inlineBrowseGridItems.orEmpty()
        deferredBrowseGridItems != null -> deferredBrowseGridItems!!
        else -> browseGridItemsUntilSorted(
            requiresActiveBrowseFilter = requiresActiveBrowseFilter,
            libraryItems = libraryForGrid,
            browseItemsFromState = gridFrame.items,
            sortOrder = activeSort,
            routeAlbumFolderKey = routeAlbumFolderKey,
            routePlaceMatchKey = routePlaceMatchKey,
            routePlaceTitle = routePlaceTitle,
            mediaCacheRepository = mediaCacheRepository,
        )
    }
    // Biblioteca grande recalcula a lista fora da tela. A exclusão já saiu da publicação
    // e não pode esperar esse recálculo para sumir da grade.
    val fullBrowseGridItems = if (gridFrame.libraryItems.isEmpty()) {
        resolvedBrowseGridItems
    } else {
        val published = HashSet<String>(gridFrame.libraryItems.size)
        for (item in gridFrame.libraryItems) published.add(item.canonicalPath)
        if (resolvedBrowseGridItems.all { it.canonicalPath in published }) {
            resolvedBrowseGridItems
        } else {
            resolvedBrowseGridItems.filter { it.canonicalPath in published }
        }
    }
    val gridItems = remember(fullBrowseGridItems, state.gridWindowLimit) {
        fullBrowseGridItems.take(state.gridWindowLimit)
    }
    val browseGridHasMore = fullBrowseGridItems.size > gridItems.size
    val emptyGalleryWindowShown = state.indexHydrated &&
        !state.isLoading &&
        gridItems.isEmpty() &&
        (
            state.error != null ||
                (gridFrame.libraryItems.isEmpty() && state.libraryItems.isEmpty()) ||
                requiresActiveBrowseFilter
            )
    LaunchedEffect(emptyGalleryWindowShown) {
        if (emptyGalleryWindowShown) viewModel.reportGalleryFirstWindowPainted()
    }
    val gridPinch = rememberGalleryGridZoom(galleryPreferences.galleryGridZoom) { scale ->
        galleryPreferences.galleryGridZoom = scale
    }
    val mediaCellMin = gridAdaptiveMinSize(baseMinDp = 120f, zoomScale = gridPinch.scale)
    val density = LocalDensity.current
    var showSortMenu by remember { mutableStateOf(false) }
    var showMoveDialog by remember { mutableStateOf(false) }
    var showMediaDetails by remember { mutableStateOf(false) }
    var showSelectionOverflow by remember { mutableStateOf(false) }
    var showDeleteConfirm by remember { mutableStateOf(false) }
    var showAllFilesForDelete by remember { mutableStateOf(false) }
    var showAllFilesForRelease by remember { mutableStateOf(false) }
    val context = LocalContext.current
    var browseFilterWasActive by remember(requiresActiveBrowseFilter) { mutableStateOf(false) }
    LaunchedEffect(
        requiresActiveBrowseFilter,
        state.albumFilter,
        state.locationFilter,
        routeAlbumFolderKey,
        routePlaceMatchKey,
    ) {
        if (!requiresActiveBrowseFilter) return@LaunchedEffect
        if (routeAlbumFolderKey != null || routePlaceMatchKey != null) {
            browseFilterWasActive = true
            return@LaunchedEffect
        }
        val hasFilter = state.albumFilter != null || state.locationFilter != null
        if (hasFilter) {
            browseFilterWasActive = true
            return@LaunchedEffect
        }
        if (browseFilterWasActive) {
            onExitAlbumFilter()
        }
    }

    LaunchedEffect(requiresActiveBrowseFilter, state.albumFilter, state.locationFilter) {
        if (requiresActiveBrowseFilter) return@LaunchedEffect
        if (state.albumFilter != null || state.locationFilter != null) {
            viewModel.clearBrowseFilters()
        }
    }
    val title = when {
        selectionMode -> "${selectedPaths.size} selecionado(s)"
        requiresActiveBrowseFilter && routePlaceTitle != null -> routePlaceTitle
        requiresActiveBrowseFilter && routeAlbumFolderKey != null ->
            SyncPaths.albumListDisplayName(routeAlbumFolderKey)
        requiresActiveBrowseFilter && state.locationFilter != null -> state.locationFilter ?: "Local"
        requiresActiveBrowseFilter && state.albumFilter != null ->
            SyncPaths.albumListDisplayName(state.albumFilter ?: "Álbum")
        else -> "Fotos"
    }
    val filteredBrowse = requiresActiveBrowseFilter &&
        (state.locationFilter != null || state.albumFilter != null ||
            routeAlbumFolderKey != null || routePlaceMatchKey != null)
    val browseMediaCountLine = if (filteredBrowse && !selectionMode) {
        val photos = fullBrowseGridItems.count { it.kind == MediaKind.IMAGE }
        val videos = fullBrowseGridItems.count { it.kind == MediaKind.VIDEO }
        formatMediaCount(photos, videos)
    } else {
        null
    }

    Scaffold(
        contentWindowInsets = ZeroScaffoldContentInsets,
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text(title)
                        browseMediaCountLine?.let { line ->
                            Text(
                                line,
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                },
                navigationIcon = {
                    if (!selectionMode && filteredBrowse) {
                        IconButton(
                            onClick = {
                                viewModel.clearBrowseFilters()
                                onExitAlbumFilter()
                            },
                        ) {
                            Icon(
                                Icons.AutoMirrored.Outlined.ArrowBack,
                                contentDescription = "Voltar aos álbuns",
                            )
                        }
                    }
                },
                actions = {
                    if (selectionMode) {
                        IconButton(onClick = { showMoveDialog = true }) {
                            Icon(Icons.Outlined.DriveFileMove, contentDescription = "Mover")
                        }
                        if (selectedPaths.isNotEmpty()) {
                            IconButton(onClick = { showDeleteConfirm = true }) {
                                Icon(Icons.Outlined.Delete, contentDescription = "Excluir")
                            }
                            IconButton(
                                onClick = {
                                    shareGalleryMedia(
                                        context,
                                        selectedPaths,
                                        listOf(state.libraryItems, state.items),
                                    )?.let(viewModel::showMessage)
                                },
                            ) {
                                Icon(Icons.Outlined.Share, contentDescription = "Compartilhar")
                            }
                            MediaGalleryOverflowMenuButton(
                                expanded = showSelectionOverflow,
                                onExpandedChange = { showSelectionOverflow = it },
                                showDetails = true,
                                onDetails = { showMediaDetails = true },
                                onFreeSpace = {
                                    if (viewModel.canDeleteLocallyWithoutSystemPrompt()) {
                                        viewModel.releaseLocalSpaceSelected()
                                    } else {
                                        showAllFilesForRelease = true
                                    }
                                },
                            )
                        }
                        TextButton(onClick = { viewModel.clearSelection() }) {
                            Text("Cancelar")
                        }
                    } else {
                        Box {
                            IconButton(onClick = { showSortMenu = true }) {
                                Icon(Icons.Outlined.Sort, contentDescription = "Ordenar")
                            }
                            DropdownMenu(
                                expanded = showSortMenu,
                                onDismissRequest = { showSortMenu = false },
                            ) {
                                GallerySortOrder.entries.forEach { order ->
                                    DropdownMenuItem(
                                        text = {
                                            Text(
                                                order.label,
                                                fontWeight = if (order == activeSort) {
                                                    FontWeight.Bold
                                                } else {
                                                    FontWeight.Normal
                                                },
                                            )
                                        },
                                        onClick = {
                                            viewModel.setSortOrder(order)
                                            showSortMenu = false
                                        },
                                    )
                                }
                            }
                        }
                    }
                },
            )
        },
    ) { padding ->
        when {
            gridItems.isEmpty() && gridFrame.libraryItems.isEmpty() && !state.indexHydrated -> {
                Box(
                    modifier = Modifier.fillMaxSize().padding(padding),
                    contentAlignment = Alignment.Center,
                ) { CircularProgressIndicator() }
            }
            state.isLoading && gridItems.isEmpty() && gridFrame.libraryItems.isEmpty() -> {
                Box(
                    modifier = Modifier.fillMaxSize().padding(padding),
                    contentAlignment = Alignment.Center,
                ) { CircularProgressIndicator() }
            }
            state.error != null && gridItems.isEmpty() -> {
                Box(
                    modifier = Modifier.fillMaxSize().padding(padding),
                    contentAlignment = Alignment.Center,
                ) { Text(state.error ?: "Erro") }
            }
            gridItems.isEmpty() -> {
                Box(
                    modifier = Modifier.fillMaxSize().padding(padding),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        if (requiresActiveBrowseFilter) {
                            "Nenhuma mídia neste álbum ainda. Sincronize ou aguarde as miniaturas."
                        } else {
                            "Nenhuma mídia encontrada. Verifique permissão de fotos ou aguarde o índice local."
                        },
                    )
                }
            }
            else -> {
                val dateTimeline = isDateTimelineSort(activeSort)
                val timelineGrouping = timelineGroupingForGridScale(gridPinch.scale)
                val galleryScrollToTop by viewModel.galleryScrollToTopRequests.collectAsStateWithLifecycle()
                val timelinePresorted = isDateTimelineSort(activeSort)
                val gridScopeKey = galleryGridScopeKey(
                    requiresActiveBrowseFilter = requiresActiveBrowseFilter,
                    routeAlbumFolderKey = routeAlbumFolderKey,
                    routePlaceMatchKey = routePlaceMatchKey,
                )
                val browsePaths = remember(fullBrowseGridItems) {
                    fullBrowseGridItems.mapTo(HashSet(fullBrowseGridItems.size)) { it.canonicalPath }
                }
                var libraryGridEntries by remember(gridScopeKey) {
                    val tabHold = viewModel.cachedLibraryGridEntries(gridScopeKey)
                    val reopenHold = if (gridScopeKey == "photos") {
                        (context.applicationContext as? com.onegallery.sync.OneGalleryApplication)
                            ?.galleryReopenGrid
                            ?.entriesHold()
                    } else {
                        null
                    }
                    mutableStateOf(
                        galleryGridEntriesReusable(
                            hold = tabHold ?: reopenHold,
                            scopeKey = gridScopeKey,
                            sort = activeSort,
                            grouping = timelineGrouping,
                            dateTimeline = dateTimeline,
                            browsePaths = browsePaths,
                        ),
                    )
                }
                // Reabrir o app começa no topo. A rolagem só volta na troca de aba de Fotos.
                // Álbum e local abrem sempre no começo.
                val restoreScroll = remember(gridScopeKey) {
                    if (galleryGridRestoresScroll(gridScopeKey)) {
                        viewModel.savedGridScroll(gridScopeKey)
                    } else {
                        null
                    }
                }
                val restoreThumbs = remember(gridScopeKey) {
                    val tabThumbs = viewModel.takeVisibleGridThumbs(gridScopeKey)
                    if (tabThumbs.isNotEmpty() || gridScopeKey != "photos") {
                        tabThumbs
                    } else {
                        (context.applicationContext as? com.onegallery.sync.OneGalleryApplication)
                            ?.galleryReopenGrid
                            ?.takeThumbs()
                            .orEmpty()
                    }
                }
                LaunchedEffect(
                    fullBrowseGridItems,
                    activeSort,
                    timelineGrouping,
                    timelinePresorted,
                    gridScopeKey,
                ) {
                    val items = fullBrowseGridItems
                    val sort = activeSort
                    val grouping = timelineGrouping
                    val presorted = timelinePresorted
                    val built = withContext(Dispatchers.Default) {
                        buildGalleryGridEntries(
                            items,
                            sort,
                            grouping,
                            itemsAlreadySortedForTimeline = presorted,
                        )
                    }
                    libraryGridEntries = built
                    viewModel.rememberLibraryGridEntries(
                        GalleryGridEntriesHold(
                            scopeKey = gridScopeKey,
                            sort = sort,
                            grouping = grouping,
                            dateTimeline = isDateTimelineSort(sort),
                            entries = built,
                        ),
                    )
                }
                val gridEntries = remember(libraryGridEntries, state.gridWindowLimit) {
                    GalleryGridPagination.takeMountedGridEntries(
                        libraryGridEntries,
                        state.gridWindowLimit,
                    )
                }
                GalleryBlitPhotoGrid(
                    entries = gridEntries,
                    libraryEntries = libraryGridEntries,
                    dateTimeline = dateTimeline,
                    gridScale = gridPinch.scale,
                    cellMinPx = with(density) { mediaCellMin.roundToPx() },
                    selectionMode = selectionMode,
                    selectedPaths = selectedPaths,
                    mediaCache = mediaCacheRepository,
                    zeroDecodeWhileScrolling = galleryPreferences.zeroDecodeWhileScrolling,
                    scrollToTopToken = galleryScrollToTop,
                    onOpen = { origin ->
                        viewModel.beginDetailSession(
                            origin.canonicalPath,
                            carouselForOpenedGrid(fullBrowseGridItems, origin.canonicalPath),
                        )
                        viewModel.stageGridExpand(origin)
                        onOpenItem(URLEncoder.encode(origin.canonicalPath, StandardCharsets.UTF_8.name()))
                    },
                    onToggle = { path -> viewModel.toggleSelection(path) },
                    onLongPress = { path -> viewModel.enterSelectionMode(path) },
                    onDragSelect = { path -> viewModel.enterSelectionMode(path) },
                    onPinchCancelSelection = { viewModel.clearSelection() },
                    onPinch = gridPinch.applyPinch,
                    onMultiTouch = gridPinch.setMultiTouch,
                    onNearEnd = {
                        if (browseGridHasMore) viewModel.loadMoreGridItems()
                    },
                    onNeedMountThrough = { entryIndex ->
                        viewModel.ensureGridWindowLimit(
                            GalleryGridPagination.photosNeededToMountEntryIndex(
                                libraryGridEntries,
                                entryIndex,
                            ),
                        )
                    },
                    onScrollEnd = {
                        syncCoordinator.flushPendingGalleryDisplayRefreshIfAny()
                    },
                    onFirstVisibleWindowPainted = {
                        viewModel.reportGalleryFirstWindowPainted()
                    },
                    restoreScrollOffset = restoreScroll?.contentOffset ?: -1,
                    restoreThumbs = restoreThumbs,
                    onParkVisibleWindow = { offset, firstVisible, thumbs ->
                        viewModel.rememberGridScroll(
                            GalleryGridScrollHold(
                                scopeKey = gridScopeKey,
                                contentOffset = offset,
                                firstVisibleIndex = firstVisible,
                            ),
                        )
                        viewModel.parkVisibleGridThumbs(gridScopeKey, thumbs)
                    },
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(padding),
                )
            }
        }
    }

    if (showMediaDetails && selectedPaths.isNotEmpty()) {
        MediaDetailsBottomSheet(
            canonicalPaths = selectedPaths.toList(),
            displayItems = gridItems,
            syncCoordinator = syncCoordinator,
            mediaCacheRepository = mediaCacheRepository,
            onDismiss = { showMediaDetails = false },
        )
    }

    if (showDeleteConfirm && selectedPaths.isNotEmpty()) {
        val selectedCount = selectedPaths.size
        DeleteSelectionDialog(
            count = selectedCount,
            cloudName = syncCoordinator.cloudServiceName(),
            onDismiss = { showDeleteConfirm = false },
            onConfirm = {
                showDeleteConfirm = false
                if (viewModel.canDeleteLocallyWithoutSystemPrompt()) {
                    viewModel.deleteSelected()
                } else {
                    showAllFilesForDelete = true
                }
            },
        )
    }

    if (showAllFilesForDelete && selectedPaths.isNotEmpty()) {
        val paths = selectedPaths.toList()
        AllFilesAccessForLocalRemovalDialog(
            count = paths.size,
            purpose = LocalMediaRemovalPrompt.DELETE,
            onDismiss = { showAllFilesForDelete = false },
            onOpenSettings = {
                showAllFilesForDelete = false
                viewModel.queueDeleteAfterAllFilesAccess(paths)
                if (!MediaStorageAccess.openAllFilesAccessSettings(context)) {
                    viewModel.showMessage(
                        "Abra Configurações → Apps → One Gallery Sync → Permissões → Arquivos.",
                    )
                }
            },
            onContinueWithSystemPrompt = {
                showAllFilesForDelete = false
                viewModel.deleteSelected()
            },
        )
    }

    if (showAllFilesForRelease && selectedPaths.isNotEmpty()) {
        val paths = selectedPaths.toList()
        AllFilesAccessForLocalRemovalDialog(
            count = paths.size,
            purpose = LocalMediaRemovalPrompt.RELEASE_SPACE,
            onDismiss = { showAllFilesForRelease = false },
            onOpenSettings = {
                showAllFilesForRelease = false
                viewModel.queueReleaseAfterAllFilesAccess(paths)
                if (!MediaStorageAccess.openAllFilesAccessSettings(context)) {
                    viewModel.showMessage(
                        "Abra Configurações → Apps → One Gallery Sync → Permissões → Arquivos.",
                    )
                }
            },
            onContinueWithSystemPrompt = {
                showAllFilesForRelease = false
            },
        )
    }

    if (showMoveDialog) {
        MoveToAlbumDialog(
            userAlbumTitles = state.userAlbums.map { it.title },
            cloudName = syncCoordinator.cloudServiceName(),
            onDismiss = { showMoveDialog = false },
            onMove = { album ->
                showMoveDialog = false
                viewModel.moveSelectedToAlbum(album)
            },
            onCreateAlbum = { name ->
                viewModel.createUserAlbum(name) { title ->
                    showMoveDialog = false
                    viewModel.moveSelectedToAlbum(title)
                }
            },
        )
    }

}


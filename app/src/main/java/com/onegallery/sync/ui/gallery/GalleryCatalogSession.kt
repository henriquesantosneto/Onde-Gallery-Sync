package com.onegallery.sync.ui.gallery

import com.onegallery.sync.data.local.MediaCacheRepository
import com.onegallery.sync.data.local.MediaKind
import com.onegallery.sync.data.local.MediaAlbum
import com.onegallery.sync.data.local.PlaceMatchKey
import com.onegallery.sync.data.local.collapseItemsForPlaceAlbums
import com.onegallery.sync.data.local.db.UserAlbumEntity
import com.onegallery.sync.data.local.matchesPlaceAlbumBucket

/** Estado derivado reutilizável entre recomposições e mudanças leves (miniaturas). */
class GalleryCatalogSession {
    data class SnapshotBundle(
        val catalogItems: List<GalleryDisplayItem>,
        val visibleItems: List<GalleryDisplayItem>,
        val userAlbums: List<UserAlbumEntity>,
        val fingerprint: GalleryCatalogFingerprint,
        val localRevision: Long,
    )

    @Volatile
    var lastBundle: SnapshotBundle? = null
        private set

    private var sortedLibraryCache: SortedLibraryKey? = null
    private var sortedLibraryItems: List<GalleryDisplayItem> = emptyList()

    private var preSortedDateNewest: List<GalleryDisplayItem> = emptyList()
    private var preSortedDateOldest: List<GalleryDisplayItem> = emptyList()
    private var preSortVisibleRef: List<GalleryDisplayItem>? = null

    private var cachedGeoItems: List<GalleryDisplayItem> = emptyList()
    private var geoCatalogRef: List<GalleryDisplayItem>? = null

    private var browseFilterCacheKey: BrowseFilterCacheKey? = null
    private var browseFilterCachedItems: List<GalleryDisplayItem> = emptyList()

    private var folderAlbumsCacheKey: AlbumsCacheKey? = null
    private var cachedAlbums: List<MediaAlbum> = emptyList()
    private var placeAlbumsCacheKey: AlbumsCacheKey? = null
    private var cachedPlaceAlbums: List<MediaAlbum> = emptyList()

    /** Remove itens da RAM da sessão (exclusão na galeria) sem esperar Room/debounce. */
    fun removeCanonicalPaths(
        paths: Set<String>,
        activeSort: GallerySortOrder = GallerySortOrder.DATE_NEWEST,
    ): SnapshotBundle? {
        if (paths.isEmpty()) return lastBundle
        val current = lastBundle ?: return null
        val catalogItems = current.catalogItems.filter { it.canonicalPath !in paths }
        val visibleItems = current.visibleItems.filter { it.canonicalPath !in paths }
        if (catalogItems.size == current.catalogItems.size &&
            visibleItems.size == current.visibleItems.size
        ) {
            return current
        }
        val fingerprint = GalleryCatalogFingerprint.fromDisplayPaths(
            catalogItems.map { it.canonicalPath },
        )
        val next = current.copy(
            catalogItems = catalogItems,
            visibleItems = visibleItems,
            fingerprint = fingerprint,
        )
        publish(next, activeSort)
        return next
    }

    fun publish(
        bundle: SnapshotBundle,
        activeSort: GallerySortOrder = GallerySortOrder.DATE_NEWEST,
        keepSortOrder: Boolean = false,
    ) {
        lastBundle = bundle
        folderAlbumsCacheKey = null
        placeAlbumsCacheKey = null
        browseFilterCacheKey = null
        if (keepSortOrder && sameVisiblePaths(preSortVisibleRef, bundle.visibleItems)) {
            val byPath = bundle.visibleItems.associateBy { it.canonicalPath }
            if (preSortedDateNewest.isNotEmpty()) {
                preSortedDateNewest = preSortedDateNewest.map { byPath[it.canonicalPath] ?: it }
            }
            if (preSortedDateOldest.isNotEmpty()) {
                preSortedDateOldest = preSortedDateOldest.map { byPath[it.canonicalPath] ?: it }
            }
            if (sortedLibraryItems.isNotEmpty()) {
                sortedLibraryItems = sortedLibraryItems.map { byPath[it.canonicalPath] ?: it }
            }
            preSortVisibleRef = bundle.visibleItems
        } else {
            sortedLibraryCache = null
            if (bundle.visibleItems !== preSortVisibleRef) {
                preSortVisibleRef = bundle.visibleItems
                val visible = bundle.visibleItems
                preSortedDateNewest = emptyList()
                preSortedDateOldest = emptyList()
                if (visible.size < 400) {
                    preSortedDateNewest = visible.sortedByDescending { it.sortTimestamp }
                    preSortedDateOldest = visible.sortedBy { it.sortTimestamp }
                } else {
                    when (activeSort) {
                        GallerySortOrder.DATE_NEWEST -> {
                            preSortedDateNewest = visible.sortedByDescending { it.sortTimestamp }
                        }
                        GallerySortOrder.DATE_OLDEST -> {
                            preSortedDateOldest = visible.sortedBy { it.sortTimestamp }
                        }
                        else -> Unit
                    }
                }
            }
        }
        if (bundle.catalogItems !== geoCatalogRef) {
            geoCatalogRef = bundle.catalogItems
            cachedGeoItems = computeGeoItems(bundle.catalogItems)
        }
    }

    fun geoItems(): List<GalleryDisplayItem> = cachedGeoItems

    /** Miniaturas atualizam células via [GalleryThumbRevisionBus] — não remonta o catálogo. */
    fun refreshThumbnailFlags(
        mediaCacheRepository: MediaCacheRepository,
        onlyItemsWithThumbnail: Boolean = false,
        changedPaths: Set<String> = emptySet(),
    ): SnapshotBundle? {
        val current = lastBundle ?: return null
        if (current.visibleItems.isNotEmpty() &&
            !GalleryLibrarySession.sessionThumbsStillOnDisk(current.visibleItems)
        ) {
            val next = current.copy(visibleItems = emptyList())
            publish(next)
            return next
        }
        val catalogItems = if (changedPaths.isEmpty()) {
            current.catalogItems
        } else {
            current.catalogItems.map { item ->
                if (item.canonicalPath !in changedPaths) {
                    item
                } else {
                    item.preparedForBrowseGrid(mediaCacheRepository)
                        ?: item.copy(showInBrowseGrid = false, cachedPlaceholderThumb = null)
                }
            }
        }
        val visible = filterVisibleForGalleryBrowse(
            catalogItems,
            mediaCacheRepository,
            onlyItemsWithThumbnail,
        )
        if (catalogItems === current.catalogItems && visible === current.visibleItems) return current
        val next = current.copy(catalogItems = catalogItems, visibleItems = visible)
        publish(next, keepSortOrder = sameVisiblePaths(current.visibleItems, visible))
        return next
    }

    private fun sameVisiblePaths(
        previous: List<GalleryDisplayItem>?,
        next: List<GalleryDisplayItem>,
    ): Boolean {
        if (previous == null || previous.size != next.size) return false
        for (index in previous.indices) {
            if (previous[index].canonicalPath != next[index].canonicalPath) return false
        }
        return true
    }

    fun sortedLibraryItems(
        visibleItems: List<GalleryDisplayItem>,
        order: GallerySortOrder,
    ): List<GalleryDisplayItem> {
        when (order) {
            GallerySortOrder.DATE_NEWEST -> {
                if (visibleItems === preSortVisibleRef &&
                    preSortedDateNewest.size == visibleItems.size &&
                    preSortedDateNewest.isNotEmpty()
                ) {
                    return preSortedDateNewest
                }
            }
            GallerySortOrder.DATE_OLDEST -> {
                if (visibleItems === preSortVisibleRef &&
                    preSortedDateOldest.size == visibleItems.size &&
                    preSortedDateOldest.isNotEmpty()
                ) {
                    return preSortedDateOldest
                }
            }
            else -> Unit
        }
        val key = SortedLibraryKey(
            order = order,
            size = visibleItems.size,
            head = visibleItems.firstOrNull()?.canonicalPath,
            tail = visibleItems.lastOrNull()?.canonicalPath,
        )
        if (sortedLibraryCache == key && sortedLibraryItems.isNotEmpty()) {
            return sortedLibraryItems
        }
        sortedLibraryItems = visibleItems.sortedBy(order)
        sortedLibraryCache = key
        return sortedLibraryItems
    }

    fun browseItemsFor(
        visibleItems: List<GalleryDisplayItem>,
        filter: GalleryBrowseFilter,
        order: GallerySortOrder,
        mediaCacheRepository: MediaCacheRepository,
    ): List<GalleryDisplayItem> {
        fun browsable(items: List<GalleryDisplayItem>): List<GalleryDisplayItem> =
            items.filter { it.hasBrowsableThumbnail(mediaCacheRepository) }

        when (filter) {
            GalleryBrowseFilter.All -> return sortedLibraryItems(visibleItems, order)
            is GalleryBrowseFilter.AlbumFolder -> {
                val cacheKey = BrowseFilterCacheKey(
                    visibleSize = visibleItems.size,
                    visibleHead = visibleItems.firstOrNull()?.canonicalPath,
                    filter = filter,
                    order = order,
                )
                if (browseFilterCacheKey == cacheKey && browseFilterCachedItems.isNotEmpty()) {
                    return browseFilterCachedItems
                }
                val filtered = browsable(
                    visibleItems.filter { it.albumName == filter.name },
                ).sortedBy(order)
                browseFilterCacheKey = cacheKey
                browseFilterCachedItems = filtered
                return filtered
            }
            is GalleryBrowseFilter.Place -> {
                val cacheKey = BrowseFilterCacheKey(
                    visibleSize = visibleItems.size,
                    visibleHead = visibleItems.firstOrNull()?.canonicalPath,
                    filter = filter,
                    order = order,
                )
                if (browseFilterCacheKey == cacheKey && browseFilterCachedItems.isNotEmpty()) {
                    return browseFilterCachedItems
                }
                val collapsed = collapseItemsForPlaceAlbums(visibleItems)
                val filtered = browsable(
                    collapsed.filter { item ->
                        if (filter.matchKey.isNotBlank()) {
                            item.matchesPlaceAlbumBucket(filter.matchKey)
                        } else {
                            item.locationLabel == filter.displayName
                        }
                    },
                ).sortedBy(order)
                browseFilterCacheKey = cacheKey
                browseFilterCachedItems = filtered
                return filtered
            }
        }
    }

    fun albumsFor(
        catalogItems: List<GalleryDisplayItem>,
        userAlbums: List<UserAlbumEntity>,
        albumSort: AlbumListSort,
        deferCoverModels: Boolean,
        albumCoverLocalIndex: AlbumCoverLocalIndex,
        mediaCacheRepository: MediaCacheRepository,
        coverRevisionStamp: Long,
    ): List<MediaAlbum> {
        val key = AlbumsCacheKey(
            catalogSize = catalogItems.size,
            userAlbumCount = userAlbums.size,
            albumSort = albumSort,
            deferCovers = deferCoverModels,
            coverRevisionStamp = coverRevisionStamp,
            catalogHead = catalogItems.firstOrNull()?.canonicalPath,
            catalogTail = catalogItems.lastOrNull()?.canonicalPath,
        )
        if (folderAlbumsCacheKey == key && cachedAlbums.isNotEmpty()) {
            return cachedAlbums
        }
        cachedAlbums = buildAlbums(
            catalogItems,
            userAlbums,
            albumSort,
            albumCoverLocalIndex,
            mediaCacheRepository,
            resolveCoverModels = !deferCoverModels,
        )
        folderAlbumsCacheKey = key
        return cachedAlbums
    }

    fun placeAlbumsFor(
        catalogItems: List<GalleryDisplayItem>,
        albumSort: AlbumListSort,
        deferCoverModels: Boolean,
        albumCoverLocalIndex: AlbumCoverLocalIndex,
        mediaCacheRepository: MediaCacheRepository,
        coverRevisionStamp: Long,
    ): List<MediaAlbum> {
        val key = AlbumsCacheKey(
            catalogSize = catalogItems.size,
            userAlbumCount = 0,
            albumSort = albumSort,
            deferCovers = deferCoverModels,
            coverRevisionStamp = coverRevisionStamp,
            catalogHead = catalogItems.firstOrNull()?.canonicalPath,
            catalogTail = catalogItems.lastOrNull()?.canonicalPath,
            locationChecksum = locationChecksumOf(catalogItems),
        )
        if (placeAlbumsCacheKey == key && cachedPlaceAlbums.isNotEmpty()) {
            return cachedPlaceAlbums
        }
        cachedPlaceAlbums = sortPlaceAlbums(
            buildPlaceAlbums(
                catalogItems,
                albumCoverLocalIndex,
                mediaCacheRepository,
                resolveCoverModels = !deferCoverModels,
            ),
            albumSort,
        )
        placeAlbumsCacheKey = key
        return cachedPlaceAlbums
    }

    /** Repõe listas de álbuns após spill / RAM de sessão (evita remontar milhares de pastas). */
    fun restoreAlbumCaches(
        albums: List<MediaAlbum>,
        placeAlbums: List<MediaAlbum>,
        catalogItems: List<GalleryDisplayItem>,
        userAlbumCount: Int,
        albumSort: AlbumListSort,
        deferCoverModels: Boolean,
        coverRevisionStamp: Long,
    ) {
        val catalogSizeForKey = catalogItems.size.takeIf { it > 0 }
            ?: albums.sumOf { it.itemCount }.coerceAtLeast(1)
        val key = AlbumsCacheKey(
            catalogSize = catalogSizeForKey,
            userAlbumCount = userAlbumCount,
            albumSort = albumSort,
            deferCovers = deferCoverModels,
            coverRevisionStamp = coverRevisionStamp,
            catalogHead = catalogItems.firstOrNull()?.canonicalPath,
            catalogTail = catalogItems.lastOrNull()?.canonicalPath,
        )
        cachedAlbums = albums
        folderAlbumsCacheKey = key
        cachedPlaceAlbums = placeAlbums
        placeAlbumsCacheKey = key.copy(userAlbumCount = 0)
    }

    private data class SortedLibraryKey(
        val order: GallerySortOrder,
        val size: Int,
        val head: String?,
        val tail: String?,
    )

    private data class BrowseFilterCacheKey(
        val visibleSize: Int,
        val visibleHead: String?,
        val filter: GalleryBrowseFilter,
        val order: GallerySortOrder,
    )

    private data class AlbumsCacheKey(
        val catalogSize: Int,
        val userAlbumCount: Int,
        val albumSort: AlbumListSort,
        val deferCovers: Boolean,
        val coverRevisionStamp: Long,
        val catalogHead: String?,
        val catalogTail: String?,
        /** Invalida cache após mudança de agrupamento de locais (~3 km / rótulo). */
        val placeGroupingVersion: Int = PLACE_ALBUM_GROUPING_VERSION,
        val locationChecksum: Long = 0L,
    )

    private fun locationChecksumOf(items: List<GalleryDisplayItem>): Long {
        var locations = 0L
        for (item in items) {
            locations = locations * 31L + (item.latitude?.toBits() ?: 0L)
            locations = locations * 31L + (item.longitude?.toBits() ?: 0L)
            locations = locations * 31L + (item.locationLabel?.hashCode()?.toLong() ?: 0L)
        }
        return locations
    }

    companion object {
        const val PLACE_ALBUM_GROUPING_VERSION = 4
    }

    private fun computeGeoItems(catalog: List<GalleryDisplayItem>): List<GalleryDisplayItem> {
        if (catalog.isEmpty()) return emptyList()
        val out = ArrayList<GalleryDisplayItem>()
        for (item in catalog) {
            if (item.latitude != null && item.longitude != null) {
                out.add(item)
            }
        }
        return out
    }
}

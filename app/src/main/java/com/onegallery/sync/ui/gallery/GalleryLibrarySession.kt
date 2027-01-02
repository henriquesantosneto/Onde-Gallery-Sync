package com.onegallery.sync.ui.gallery

import com.onegallery.sync.data.local.db.SyncMetadataEntity
import com.onegallery.sync.data.local.db.UserAlbumEntity

/**
 * Camada única de decisão: **reutilizar sessão** (RAM/spill) vs **rebuild** do catálogo.
 * Separada do sync — o índice Room só invalida quando [GalleryCatalogFingerprint.matchesIndex] falha.
 */
object GalleryLibrarySession {

    data class ResolvedCatalog(
        val bundle: GalleryCatalogSession.SnapshotBundle,
        val source: Source,
    ) {
        enum class Source {
            /** Processo ou spill hidratado na abertura. */
            SESSION_CACHE,
            /** [GalleryCatalogSession.lastBundle] na mesma VM. */
            IN_MEMORY_SESSION,
            /** Montagem completa (IO pesado). */
            REBUILT,
        }
    }

    fun fingerprintOf(metadata: List<SyncMetadataEntity>): GalleryCatalogFingerprint =
        GalleryCatalogFingerprint.from(metadata)

    /**
     * Tenta RAM/spill antes de remontar milhares de [GalleryDisplayItem].
     * Ignora `localRevision` e diferenças só de timestamp — overlay local é opcional depois.
     */
    fun resolveFromSessionCache(
        metadata: List<SyncMetadataEntity>,
        userAlbums: List<UserAlbumEntity>,
        localRevision: Long,
        processCache: GalleryProcessCatalogCache,
    ): ResolvedCatalog? {
        val entry = processCache.peek() ?: return null
        if (!entry.isRestorable()) return null
        if (!sessionThumbsStillOnDisk(entry.visibleItems)) return null
        val fingerprint = fingerprintOf(metadata)
        if (!spillFingerprintMatches(entry.fingerprint, fingerprint)) return null
        val bundle = entry.toSnapshotBundle().copy(
            userAlbums = userAlbums,
            localRevision = localRevision,
            fingerprint = fingerprint,
        )
        return ResolvedCatalog(bundle, ResolvedCatalog.Source.SESSION_CACHE)
    }

    fun resolveFromSessionCacheWhenIndexEmpty(
        userAlbums: List<UserAlbumEntity>,
        localRevision: Long,
        processCache: GalleryProcessCatalogCache,
    ): ResolvedCatalog? {
        val entry = processCache.peek()?.takeIf { it.isRestorable() } ?: return null
        if (!sessionThumbsStillOnDisk(entry.visibleItems)) return null
        val bundle = entry.toSnapshotBundle().copy(
            userAlbums = userAlbums.ifEmpty { entry.userAlbums },
            localRevision = localRevision,
        )
        return ResolvedCatalog(bundle, ResolvedCatalog.Source.SESSION_CACHE)
    }

    /** Última grade salva, mesmo se o índice Room mudou. A abertura mostra isso e atualiza em seguida. */
    fun peekAnyRestorable(
        userAlbums: List<UserAlbumEntity>,
        localRevision: Long,
        processCache: GalleryProcessCatalogCache,
    ): ResolvedCatalog? {
        val entry = processCache.peek()?.takeIf { it.isRestorable() } ?: return null
        if (!sessionThumbsStillOnDisk(entry.visibleItems)) return null
        val bundle = entry.toSnapshotBundle().copy(
            userAlbums = userAlbums.ifEmpty { entry.userAlbums },
            localRevision = localRevision,
        )
        return ResolvedCatalog(bundle, ResolvedCatalog.Source.SESSION_CACHE)
    }

    /**
     * Spill da versão 4 não gravava o GPS. Se o resto do índice casa, a lista salva vale.
     * A versão 5 grava [GalleryCatalogFingerprint.locationChecksum] e exige igualdade.
     */
    fun spillFingerprintMatches(
        spill: GalleryCatalogFingerprint,
        index: GalleryCatalogFingerprint,
    ): Boolean {
        if (spill.matchesIndex(index)) return true
        return spill.locationChecksum == 0L &&
            spill.rowCount == index.rowCount &&
            spill.pathChecksum == index.pathChecksum
    }

    /** Depois de zerar o índice o JPEG some. A sessão antiga não pode voltar só com o caminho. */
    fun sessionThumbsStillOnDisk(items: List<GalleryDisplayItem>): Boolean {
        if (items.isEmpty()) return false
        val sample = if (items.size <= 8) items else items.take(4) + items.takeLast(4)
        return sample.any { item ->
            item.cachedPlaceholderThumb?.isFile == true || item.canBrowseFromMediaStore()
        }
    }

    fun resolveFromInMemorySession(
        metadata: List<SyncMetadataEntity>,
        userAlbums: List<UserAlbumEntity>,
        localRevision: Long,
        catalogSession: GalleryCatalogSession,
    ): ResolvedCatalog? {
        val cached = catalogSession.lastBundle ?: return null
        if (!sessionThumbsStillOnDisk(cached.visibleItems)) return null
        val fingerprint = fingerprintOf(metadata)
        if (!cached.fingerprint.matchesIndex(fingerprint)) return null
        if (cached.userAlbums != userAlbums) return null
        if (cached.catalogItems.isEmpty() && cached.visibleItems.isEmpty()) return null
        val bundle = cached.copy(localRevision = localRevision)
        return ResolvedCatalog(bundle, ResolvedCatalog.Source.IN_MEMORY_SESSION)
    }

    fun shouldSkipFullRebuild(
        metadata: List<SyncMetadataEntity>,
        resolved: ResolvedCatalog,
    ): Boolean {
        if (metadata.isEmpty()) return true
        val fingerprint = fingerprintOf(metadata)
        if (!spillFingerprintMatches(resolved.bundle.fingerprint, fingerprint)) return false
        val visible = resolved.bundle.visibleItems.size
        val catalog = resolved.bundle.catalogItems.size
        if (visible >= metadata.size || catalog >= metadata.size) return true
        // Spill parcial (ex.: 8k): índice igual → não remontar 21k só para completar na abertura.
        return visible >= (metadata.size * 99) / 100
    }

    /**
     * Spill/sessão já mostra a grade; remontar tudo no cold start travaria bibliotecas enormes.
     * O rebuild completo segue em segundo plano ([GalleryViewModel]).
     */
    fun shouldDeferSynchronizedFullRebuild(
        metadata: List<SyncMetadataEntity>,
        resolved: ResolvedCatalog,
    ): Boolean {
        if (metadata.size < GalleryLargeLibrary.REBUILD_DEFER_ROW_COUNT) return false
        if (shouldSkipFullRebuild(metadata, resolved)) return true
        return resolved.bundle.visibleItems.isNotEmpty()
    }

    /**
     * A prévia recente é menor que o índice já mostrado.
     * Remontar agora esconderia as mídias da nuvem até o SELECT completo.
     */
    fun shouldKeepSessionUntilFullIndex(
        metadataSize: Int,
        sessionRowCount: Int,
        sessionCatalogSize: Int,
    ): Boolean {
        if (sessionCatalogSize <= 0 || sessionRowCount <= 0) return false
        return metadataSize < sessionRowCount
    }
}

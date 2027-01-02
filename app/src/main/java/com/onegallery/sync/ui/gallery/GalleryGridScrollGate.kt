package com.onegallery.sync.ui.gallery

import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.snapshotFlow
import com.onegallery.sync.debug.DebugCrashLog
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

/** Sinaliza rolagem da grade para adiar decode pesado e refresh do catálogo. */
object GalleryGridScrollGate {
    @Volatile
    var isUserScrollingGrid: Boolean = false

    /** Fotos, álbuns ou a mídia aberta — o sync de miniatura cede a vez. */
    @Volatile
    var galleryInUse: Boolean = false

    /** Foto aberta por cima da grade: o preview de vídeo no quadrado para. */
    @Volatile
    var inlineVideoPreviewEnabled: Boolean = true

    private val browseThumbnailPermit = Semaphore(1)
    private val idleLock = Any()
    private var idleActive = 0

    fun shouldDeferCatalogThumbnailRefresh(): Boolean = isUserScrollingGrid

    /** Na rolagem o prefetch espera. Com a galeria parada, segue em levas curtas. */
    fun shouldDeferBulkThumbnailPrefetch(): Boolean = isUserScrollingGrid

    /** Galeria aberta e lista parada: baixa miniaturas sem ocupar a tela Sync. */
    fun shouldUseQuietGalleryThumbnailPass(): Boolean =
        galleryInUse && !isUserScrollingGrid

    /** Rolagem ou foto aberta: uma miniatura por vez. */
    fun shouldUseQuietThumbnailSlot(): Boolean =
        isUserScrollingGrid || !inlineVideoPreviewEnabled

    /** Rolagem ou foto aberta: o sync e o prefetch não pegam o próximo arquivo. */
    fun galleryUseHoldsSync(): Boolean = shouldUseQuietThumbnailSlot()

    /** Galeria aberta e lista parada: o ritmo do momento. */
    fun galleryIdleParallelSlots(): Int =
        com.onegallery.sync.sync.ThumbnailPace.currentSlots().coerceIn(1, 8)

    /**
     * Na rolagem ou com a foto aberta, uma miniatura por vez.
     * Com a galeria parada, segue o ritmo do celular. Fora dela o bloco segue direto.
     */
    suspend fun <T> withGalleryFriendlyThumbnailSlot(block: suspend () -> T): T {
        while (isUserScrollingGrid) {
            delay(32)
        }
        if (!galleryInUse) return block()
        if (shouldUseQuietThumbnailSlot()) {
            return browseThumbnailPermit.withPermit {
                while (isUserScrollingGrid) {
                    delay(32)
                }
                delay(GALLERY_BROWSE_THUMB_GAP_MS)
                while (isUserScrollingGrid) {
                    delay(32)
                }
                block()
            }
        }
        acquireIdleSlot()
        return try {
            while (isUserScrollingGrid) {
                delay(32)
            }
            block()
        } finally {
            releaseIdleSlot()
        }
    }

    private suspend fun acquireIdleSlot() {
        while (true) {
            synchronized(idleLock) {
                if (idleActive < galleryIdleParallelSlots()) {
                    idleActive++
                    return
                }
            }
            delay(16)
        }
    }

    private fun releaseIdleSlot() {
        synchronized(idleLock) {
            if (idleActive > 0) idleActive--
        }
    }

    suspend fun awaitIdleIfZeroDecodeEnabled(enabled: Boolean, maxWaitMs: Long = Long.MAX_VALUE) {
        if (!enabled) return
        val started = android.os.SystemClock.uptimeMillis()
        while (isUserScrollingGrid) {
            if (maxWaitMs != Long.MAX_VALUE &&
                android.os.SystemClock.uptimeMillis() - started >= maxWaitMs
            ) {
                return
            }
            delay(16)
        }
    }

    private const val GALLERY_BROWSE_THUMB_GAP_MS = 64L
}

internal fun routeKeepsSyncQuiet(route: String?): Boolean {
    if (route.isNullOrBlank()) return false
    if (route == "settings" || route == "settings/sync") return false
    return true
}

val LocalZeroDecodeGridScroll = staticCompositionLocalOf { true }

/**
 * Atualiza [GalleryGridScrollGate] sem recomposição da grade (evita piscar miniaturas).
 */
@Composable
fun ProvideGalleryGridScrollState(
    gridState: LazyGridState,
    zeroDecodeWhileScrolling: Boolean,
    onScrollEnd: () -> Unit = {},
    content: @Composable () -> Unit,
) {
    LaunchedEffect(gridState) {
        try {
            snapshotFlow { gridState.isScrollInProgress }
                .distinctUntilChanged()
                .collect { scrolling ->
                    GalleryGridScrollGate.isUserScrollingGrid = scrolling
                    if (scrolling) {
                        com.onegallery.sync.sync.ThumbnailPace.noteInteraction()
                    }
                    DebugCrashLog.mark(if (scrolling) "rolagem-inicio" else "rolagem-fim")
                    if (!scrolling) {
                        delay(64)
                        if (!gridState.isScrollInProgress) {
                            onScrollEnd()
                        }
                    }
                }
        } finally {
            GalleryGridScrollGate.isUserScrollingGrid = false
        }
    }
    CompositionLocalProvider(LocalZeroDecodeGridScroll provides zeroDecodeWhileScrolling) {
        content()
    }
}

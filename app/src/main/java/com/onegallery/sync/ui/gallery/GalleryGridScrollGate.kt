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

    /**
     * Fotos ainda na primeira janela, ou a lista de álbuns ainda sem nome.
     * A grade e as capas sob demanda não entram aqui.
     */
    @Volatile
    var photosContentPending: Boolean = false

    @Volatile
    var albumsContentPending: Boolean = false

    /** Aba Fotos na frente. */
    @Volatile
    var photosSurfaceInUse: Boolean = false

    /** Aba Álbuns, pasta aberta ou mapa de lugares. */
    @Volatile
    var albumsSurfaceInUse: Boolean = false

    /**
     * Pausa dos processos ao lado depois do último toque na galeria.
     * Qualquer toque na galeria regenera este contador.
     */
    const val GALLERY_USE_PAUSE_MS = 120_000L

    @Volatile
    var lastGalleryTouchElapsed: Long = 0L

    /**
     * Primeiro sincronismo ainda não terminou. A pausa pelo uso não entra,
     * para a grade ter o que exibir. Depois desse sync, a pausa volta.
     */
    @Volatile
    var firstSyncPending: Boolean = false

    fun noteGalleryTouch(now: Long = com.onegallery.sync.sync.ThumbnailPace.nowMs()) {
        lastGalleryTouchElapsed = now
    }

    fun galleryTouchWithinPauseWindow(
        now: Long = com.onegallery.sync.sync.ThumbnailPace.nowMs(),
    ): Boolean =
        lastGalleryTouchElapsed > 0L && now - lastGalleryTouchElapsed < GALLERY_USE_PAUSE_MS

    /** Entra na galeria: o contador de 2 minutos começa. Toque seguinte regenera. */
    fun noteGallerySurface(inUse: Boolean) {
        if (inUse && !galleryInUse) noteGalleryTouch()
        galleryInUse = inUse
    }

    private val browseThumbnailPermit = Semaphore(1)
    private val idleLock = Any()
    private var idleActive = 0

    fun shouldDeferCatalogThumbnailRefresh(): Boolean = isUserScrollingGrid

    /** Galeria aberta e lista parada: baixa miniaturas sem ocupar a tela Sync. */
    fun shouldUseQuietGalleryThumbnailPass(): Boolean =
        galleryInUse && !isUserScrollingGrid

    /** Rolagem ou foto aberta: uma miniatura por vez. */
    fun shouldUseQuietThumbnailSlot(): Boolean =
        isUserScrollingGrid || !inlineVideoPreviewEnabled

    /**
     * Processos ao lado esperam enquanto o contador de 2 minutos corre,
     * ou enquanto a grade ainda está rolando. Na tela do sincronismo não segura.
     * A janela visível da tela aberta não chama isto.
     */
    fun galleryUseHoldsSync(): Boolean {
        if (firstSyncPending) return false
        if (com.onegallery.sync.sync.ThumbnailPace.syncQueueScreenVisible) return false
        if (!galleryInUse) return false
        return galleryTouchWithinPauseWindow() || isUserScrollingGrid
    }

    /**
     * Montagem da lista de álbuns que a tela aberta não está esperando.
     * Na aba Álbuns, com a lista ainda no indicador, a montagem segue.
     */
    fun albumListAssemblyShouldWait(): Boolean {
        if (!galleryUseHoldsSync()) return false
        if (albumsSurfaceInUse && albumsContentPending) return false
        return true
    }

    /** Galeria aberta e lista parada: o decode da grade, separado do paralelo do sync. */
    fun galleryIdleParallelSlots(): Int {
        val pace = com.onegallery.sync.sync.ThumbnailPace
        val looking = pace.appInForeground &&
            pace.nowMs() - pace.lastInteractionElapsed < pace.IDLE_AFTER_MS
        return (if (looking) pace.USER_ACTIVE else pace.APP_LOOKING).coerceIn(1, 8)
    }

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

internal fun galleryUseHoldsNextSyncFile(
    galleryInUse: Boolean,
    contentStillLoading: Boolean,
    scrolling: Boolean,
    photoOpen: Boolean,
    touching: Boolean,
): Boolean {
    val loadingForCurrentUse = galleryInUse && contentStillLoading
    val interacting = scrolling || photoOpen || touching
    return loadingForCurrentUse || interacting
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
                        GalleryGridScrollGate.noteGalleryTouch()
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

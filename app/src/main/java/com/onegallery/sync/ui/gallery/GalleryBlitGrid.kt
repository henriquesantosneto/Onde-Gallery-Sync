package com.onegallery.sync.ui.gallery

import android.app.ActivityManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.net.Uri
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.view.GestureDetector
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.widget.OverScroller
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Cloud
import androidx.compose.material.icons.outlined.CloudDone
import androidx.compose.material.icons.outlined.HideImage
import androidx.compose.material.icons.outlined.Smartphone
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import kotlinx.coroutines.delay
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.asAndroidPath
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.VectorGroup
import androidx.compose.ui.graphics.vector.VectorPath
import androidx.compose.ui.graphics.vector.toPath
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.onegallery.sync.data.local.MediaCacheRepository
import com.onegallery.sync.data.local.MediaKind
import com.onegallery.sync.sync.CloudSyncState
import com.onegallery.sync.ui.theme.OneDriveBlue
import java.io.File
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** A célula pede pelo menos isto, e no máximo isto, para não ampliar um JPEG minúsculo. */
internal fun blitThumbTargetPx(cellPx: Int): Int = cellPx.coerceIn(360, 640)

/** Miniatura da grade: sem alpha. Cabe o dobro na mesma memória e o desenho fica mais leve. */
internal fun blitGridBitmapConfig(): Bitmap.Config = Bitmap.Config.RGB_565

internal fun asBlitGridBitmap(decoded: Bitmap): Bitmap {
    val rgb = if (decoded.config == blitGridBitmapConfig()) {
        decoded
    } else {
        val copy = decoded.copy(blitGridBitmapConfig(), false)
        if (copy != null && copy !== decoded) decoded.recycle()
        copy ?: decoded
    }
    if (rgb.config == Bitmap.Config.HARDWARE) return rgb
    val hardware = runCatching { rgb.copy(Bitmap.Config.HARDWARE, false) }.getOrNull()
    if (hardware != null && hardware !== rgb) {
        if (!rgb.isRecycled) rgb.recycle()
        return hardware
    }
    return rgb
}

internal fun blitBitmapBytes(bitmap: Bitmap): Int {
    val allocated = bitmap.allocationByteCount
    if (allocated > 0) return allocated
    val pixels = bitmap.width.toLong() * bitmap.height.toLong()
    val bytesPerPixel = if (bitmap.config == Bitmap.Config.RGB_565) 2L else 4L
    return (pixels * bytesPerPixel).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
}

/**
 * Durante o embalo a barra de data não acompanha cada linha.
 * Com o dedo parado, cada mudança de índice publica na hora.
 */
internal fun shouldPublishBlitScrollIndex(
    scrolling: Boolean,
    index: Int,
    lastPublished: Int,
    nowMs: Long,
    lastPublishMs: Long,
    minIntervalMs: Long = BLIT_SCROLL_INDEX_INTERVAL_MS,
): Boolean {
    if (index == lastPublished) return false
    if (!scrolling) return true
    return nowMs - lastPublishMs >= minIntervalMs
}

/**
 * A pinça não pode deixar a seleção que este mesmo gesto acabou de abrir.
 * Seleção que já existia antes do dedo descer continua.
 */
internal fun pinchAbortsSelectionOpenedByThisGesture(
    pointerCount: Int,
    openedSelectionThisGesture: Boolean,
): Boolean = pointerCount >= 2 && openedSelectionThisGesture

/**
 * Dois terços do large heap, entre 128 e 384 MB.
 * Reserva 160 MB para o resto do app, para a grade não travar o telefone.
 */
internal fun blitSessionCacheBytes(largeHeapMb: Int): Int {
    val heap = largeHeapMb.coerceAtLeast(0)
    val roomMb = (heap - BLIT_HEAP_RESERVE_MB).coerceAtLeast(BLIT_CACHE_FLOOR_MB)
    val wantedMb = (heap * 2 / 3).coerceIn(BLIT_CACHE_MIN_MB, BLIT_CACHE_MAX_MB)
    val mb = min(wantedMb, roomMb)
    return mb * 1024 * 1024
}

/**
 * Quem está mais longe da tela sai primeiro.
 * O intervalo [protectFrom, protectTo] é a janela visível e a vizinhança, e não entra na lista.
 */
internal fun blitThumbEvictOrder(
    indexes: Map<String, Int>,
    anchor: Int,
    protectFrom: Int,
    protectTo: Int,
): List<String> {
    return indexes.entries
        .filter { it.value !in protectFrom..protectTo }
        .sortedByDescending { abs(it.value - anchor) }
        .map { it.key }
}

/**
 * Primeira janela visível: altura da biblioteca reservada, fotos visíveis montadas
 * e miniaturas já na memória. Célula sem origem de decode conta como resolvida
 * depois que a leva visível termina, para o auto-sync não ficar preso.
 */
internal fun blitFirstVisibleWindowPainted(
    width: Int,
    height: Int,
    libraryCount: Int,
    slotCount: Int,
    visiblePhotoCount: Int,
    visiblePhotosMounted: Boolean,
    visibleThumbsInMemory: Boolean,
    visibleDecodeSettled: Boolean,
): Boolean {
    if (width <= 0 || height <= 0) return false
    if (libraryCount <= 0 || slotCount != libraryCount) return false
    if (visiblePhotoCount > 0 && !visiblePhotosMounted) return false
    if (visibleThumbsInMemory) return true
    return visibleDecodeSettled
}

/** Já está perto do tamanho da célula: não decodifica de novo. */
internal fun blitThumbCoversTarget(bitmapEdge: Int, targetPx: Int): Boolean =
    bitmapEdge >= targetPx - 32

/** O máximo já reservado não reinicia o embalo. Só um máximo novo pede outro fling. */
internal fun blitFlingMaxChanged(previousMax: Int, nextMax: Int): Boolean = previousMax != nextMax

/**
 * Página nova preenche só os slots que acabaram de entrar.
 * Sem página nova, atualiza o prefixo montado no lugar e limpa o que saiu.
 * Não copia a lista inteira de slots reservados.
 */
internal fun fillMountedBlitSlotPaths(
    slots: MutableList<BlitSlot>,
    entries: List<GalleryGridEntry>,
    previousMounted: Int,
) {
    if (slots.isEmpty()) return
    val mounted = entries.size.coerceAtMost(slots.size)
    val grew = entries.size > previousMounted
    val start = if (grew) previousMounted.coerceAtLeast(0) else 0
    for (index in start until mounted) {
        val path = (entries[index] as? GalleryGridEntry.Photo)?.item?.canonicalPath
        val slot = slots[index]
        if (slot.path != path) slots[index] = slot.copy(path = path)
    }
    if (!grew) {
        for (index in mounted until slots.size) {
            val slot = slots[index]
            if (slot.path != null) slots[index] = slot.copy(path = null)
        }
    }
}

private const val BLIT_SESSION_PROTECT_SLOTS = 36
private const val BLIT_PREFETCH_WAVE = 32
private const val BLIT_SCROLL_AHEAD_SLOTS = 48
private const val BLIT_SCROLL_INDEX_INTERVAL_MS = 48L
private const val BLIT_HEAP_RESERVE_MB = 160
private const val BLIT_CACHE_MIN_MB = 128
private const val BLIT_CACHE_FLOOR_MB = 48
private const val BLIT_CACHE_MAX_MB = 384
private const val BLIT_DECODE_THREADS = 2

/**
 * Ordem de pré-carga: o que está na tela, depois as páginas abaixo, e só então o que ficou para cima.
 * [startStep] continua de onde a leva anterior parou.
 */
internal fun blitPrefetchScan(
    slotCount: Int,
    visibleFrom: Int,
    visibleTo: Int,
    startStep: Int,
    maxIndexes: Int,
    scrollingDown: Boolean = true,
): BlitPrefetchScan {
    if (slotCount <= 0 || maxIndexes <= 0) {
        return BlitPrefetchScan(emptyList(), startStep.coerceAtLeast(0), false)
    }
    val from = visibleFrom.coerceIn(0, slotCount - 1)
    val to = visibleTo.coerceIn(from, slotCount - 1)
    val indexes = ArrayList<Int>(maxIndexes)
    var seen = 0
    val skip = startStep.coerceAtLeast(0)
    fun offer(index: Int): Boolean {
        if (seen >= skip) indexes.add(index)
        seen++
        return indexes.size >= maxIndexes
    }
    for (index in from..to) {
        if (offer(index)) return BlitPrefetchScan(indexes, seen, true)
    }
    fun walkBelow(): BlitPrefetchScan? {
        var below = to + 1
        while (below < slotCount) {
            if (offer(below)) return BlitPrefetchScan(indexes, seen, true)
            below++
        }
        return null
    }
    fun walkAbove(): BlitPrefetchScan? {
        var above = from - 1
        while (above >= 0) {
            if (offer(above)) return BlitPrefetchScan(indexes, seen, true)
            above--
        }
        return null
    }
    if (scrollingDown) {
        walkBelow()?.let { return it }
        walkAbove()?.let { return it }
    } else {
        walkAbove()?.let { return it }
        walkBelow()?.let { return it }
    }
    return BlitPrefetchScan(indexes, seen, false)
}

/**
 * Na rolagem: a janela visível primeiro, depois o sentido do movimento, e um pouco atrás.
 * Não percorre a biblioteca inteira enquanto o dedo ainda está na tela.
 */
internal fun blitScrollDecodeIndexes(
    slotCount: Int,
    visibleFrom: Int,
    visibleTo: Int,
    scrollingDown: Boolean,
    aheadSlots: Int,
    maxIndexes: Int,
): List<Int> {
    if (slotCount <= 0 || maxIndexes <= 0) return emptyList()
    val from = visibleFrom.coerceIn(0, slotCount - 1)
    val to = visibleTo.coerceIn(from, slotCount - 1)
    val indexes = ArrayList<Int>(maxIndexes)
    fun offer(index: Int): Boolean {
        if (index in 0 until slotCount) indexes.add(index)
        return indexes.size >= maxIndexes
    }
    for (index in from..to) {
        if (offer(index)) return indexes
    }
    val ahead = aheadSlots.coerceAtLeast(0)
    if (scrollingDown) {
        for (step in 1..ahead) {
            if (offer(to + step)) return indexes
        }
        for (step in 1..ahead) {
            if (offer(from - step)) return indexes
        }
    } else {
        for (step in 1..ahead) {
            if (offer(from - step)) return indexes
        }
        for (step in 1..ahead) {
            if (offer(to + step)) return indexes
        }
    }
    return indexes
}

internal data class BlitPrefetchScan(
    val indexes: List<Int>,
    val nextStep: Int,
    val more: Boolean,
)

private class DecodeJob(
    val path: String,
    val item: GalleryDisplayItem,
    val savedThumbOnly: Boolean,
    val visible: Boolean,
    var file: File? = null,
    var uri: Uri? = null,
    var fallbackFile: File? = null,
) {
    fun withSource(file: File?, uri: Uri?): DecodeJob {
        return DecodeJob(
            path = path,
            item = item,
            savedThumbOnly = savedThumbOnly,
            visible = visible,
            file = file,
            uri = uri,
            fallbackFile = fallbackFile,
        )
    }
}

/**
 * O dedo que chega no meio do embalo trava o offset atual.
 * [onFingerDown] devolve true só quando o OverScroller precisa de forceFinished —
 * abortAnimation pularia para o fim do fling.
 */
internal class BlitCoast {
    var fingerDown: Boolean = false
        private set
    var flinging: Boolean = false
        private set
    var ignoreTapAfterCoast: Boolean = false
        private set
    private var lastHaltTime: Long = Long.MIN_VALUE

    fun onFlingStarted() {
        flinging = true
    }

    fun onFlingSettled() {
        flinging = false
    }

    fun onFingerDown(eventTimeMs: Long, scrollerActive: Boolean): Boolean {
        fingerDown = true
        val moving = flinging || scrollerActive
        if (moving) {
            flinging = false
            ignoreTapAfterCoast = true
            lastHaltTime = eventTimeMs
            return true
        }
        val justHalted = ignoreTapAfterCoast &&
            eventTimeMs != lastHaltTime &&
            eventTimeMs - lastHaltTime in 0..48
        if (eventTimeMs != lastHaltTime && !justHalted) {
            ignoreTapAfterCoast = false
        }
        lastHaltTime = eventTimeMs
        return false
    }

    fun onFingerUp() {
        fingerDown = false
    }
}

/** Enquanto o dedo está na tela o offset não acompanha o scroller. */
internal fun blitContentOffset(fingerDown: Boolean, offset: Int, scrollerY: Int): Int {
    return if (fingerDown) offset else scrollerY
}

/**
 * A grade inteira é uma view. O dedo só move o scroll e o [onDraw] copia
 * miniaturas que já estão na memória — o mesmo desenho da galeria Samsung.
 */
internal class GalleryBlitGridView(
    context: Context,
    private val mediaCache: MediaCacheRepository,
) : View(context) {
    var onOpenPath: (GridExpandOrigin) -> Unit = {}
    var onTogglePath: (String) -> Unit = {}
    var onLongPressPath: (String) -> Unit = {}
    var onDragPath: (String) -> Unit = {}
    var onPinchCancelSelection: () -> Unit = {}
    var onPinch: (Float) -> Unit = {}
    var onMultiTouch: (Boolean) -> Unit = {}
    var onFirstIndex: (Int) -> Unit = {}
    var onEdges: (Boolean, Boolean) -> Unit = { _, _ -> }
    var onScrollEnd: () -> Unit = {}
    var onUserScrollActive: (Boolean) -> Unit = {}
    var onNearEnd: () -> Unit = {}
    var onNeedMountThrough: (Int) -> Unit = {}
    var onFirstVisibleWindowPainted: () -> Unit = {}
    /** Ligado: na rolagem só desenha o que já está na memória. Desligado: lê a miniatura salva na hora. */
    var zeroDecodeWhileScrolling: Boolean = true

    var pageColor: Int = 0xFF000000.toInt()
    var placeholderColor: Int = 0xFF2A2A2A.toInt()
    var headerBackground: Int = 0xFF111111.toInt()
    var headerTextColor: Int = 0xFFFFFFFF.toInt()
    var selectionColor: Int = 0xFF0078D4.toInt()

    var cellMinPx: Int = 300
    var gapPx: Int = 8
    var padStartPx: Int = 16
    var padEndPx: Int = 16
    var padTopPx: Int = 8
    var padBottomPx: Int = 8
    var headerHeightPx: Int = 80
    var yearHeaderHeightPx: Int = 100
    var timeline: Boolean = true

    private var entries: List<GalleryGridEntry> = emptyList()
    private var libraryEntries: List<GalleryGridEntry> = emptyList()
    private var pendingScrollIndex: Int = -1
    private var slots: List<BlitSlot> = emptyList()
    private var contentHeight: Int = 0
    private var cellSize: Int = 1
    private var contentOffset: Int = 0
    private var firstVisible: Int = 0
    private var pendingRestoreOffset: Int = -1
    private var atStart: Boolean = true
    private var atEnd: Boolean = false
    private var selectionMode: Boolean = false
    private var selectedPaths: Set<String> = emptySet()
    private var scrollActive: Boolean = false
    private var scrollingDown: Boolean = true
    private var decodeInFlight: Boolean = false
    private var decodeAgain: Boolean = false
    private var firstVisibleWindowPaintedReported: Boolean = false
    private var visibleDecodeSettled: Boolean = false
    private var loadMoreArmedForCount: Int = -1
    private val coast = BlitCoast()
    private var selecting: Boolean = false
    private var lastDragPath: String? = null
    private var iconCloud: Bitmap? = null
    private var iconSynced: Bitmap? = null
    private var iconLocal: Bitmap? = null
    private var iconMissingThumb: Bitmap? = null
    private var pinchDistance: Float = 0f
    private var pinchLocked: Boolean = false
    private var pinchActive: Boolean = false
    private var ignoreTapAfterPinch: Boolean = false
    private var openedSelectionThisGesture: Boolean = false
    private var downX: Float = 0f
    private var downY: Float = 0f
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private val longPressTimeout = ViewConfiguration.getLongPressTimeout().toLong()
    private val longPressTask = Runnable { fireLongPress() }

    private val scroller = OverScroller(context)
    private var flingMaxScroll: Int = -1
    private val bitmapPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val fillPaint = Paint()
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val badgeFill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val badgeText = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFFFFFF.toInt()
        textAlign = Paint.Align.CENTER
    }
    private val dst = Rect()
    private val src = Rect()
    private val cacheLock = Any()
    private val session = HashMap<String, Bitmap>()
    private var sessionByteCount: Int = 0
    private val sessionBudgetBytes: Int = blitSessionCacheBytes(
        (context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager)?.largeMemoryClass ?: 192,
    )
    @Volatile private var released: Boolean = false
    private val decodeThreads = List(BLIT_DECODE_THREADS) { index ->
        HandlerThread("gallery-blit-$index", android.os.Process.THREAD_PRIORITY_DISPLAY).apply { start() }
    }
    private val decodeHandlers = decodeThreads.map { Handler(it.looper) }
    private val badgeThread = HandlerThread(
        "gallery-badge",
        android.os.Process.THREAD_PRIORITY_BACKGROUND,
    ).apply { start() }
    private val badgeHandler = Handler(badgeThread.looper)
    private val badgeState = HashMap<String, CloudSyncState?>()
    private val badgeReady = HashSet<String>()
    private val badgeSignature = HashMap<String, String>()
    private val mainHandler = Handler(Looper.getMainLooper())
    @Volatile private var decodeGeneration: Int = 0
    @Volatile private var badgeGeneration: Int = 0
    private val decodeRunnable = Runnable { enqueueVisible() }
    private val scrubEnd = Runnable { finishScroll() }

    private val gestures = GestureDetector(
        context,
        object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent): Boolean {
                haltCoast(e.eventTime)
                return true
            }

            override fun onSingleTapUp(e: MotionEvent): Boolean {
                if (selecting || pinchLocked || ignoreTapAfterPinch || coast.ignoreTapAfterCoast) return true
                val path = hit(e.x, e.y) ?: return true
                if (selectionMode) onTogglePath(path) else onOpenPath(expandOrigin(path))
                return true
            }

            override fun onLongPress(e: MotionEvent) {
                // O timer próprio é cancelado quando entra o segundo dedo.
            }

            override fun onScroll(
                e1: MotionEvent?,
                e2: MotionEvent,
                distanceX: Float,
                distanceY: Float,
            ): Boolean {
                if (selecting) {
                    val path = hit(e2.x, e2.y) ?: return true
                    if (path != lastDragPath) {
                        lastDragPath = path
                        onDragPath(path)
                    }
                    return true
                }
                beginScroll()
                scrollBy(distanceY.roundToInt())
                return true
            }

            override fun onFling(
                e1: MotionEvent?,
                e2: MotionEvent,
                velocityX: Float,
                velocityY: Float,
            ): Boolean {
                if (selecting) return true
                beginScroll()
                coast.onFlingStarted()
                scroller.forceFinished(true)
                flingMaxScroll = maxScroll()
                scroller.fling(
                    0,
                    contentOffset,
                    0,
                    (-velocityY * 1.15f).roundToInt(),
                    0,
                    0,
                    0,
                    flingMaxScroll,
                )
                postInvalidateOnAnimation()
                return true
            }
        },
    )

    fun bindLibraryEntries(next: List<GalleryGridEntry>) {
        if (next === libraryEntries && slots.isNotEmpty()) {
            applyPendingScrollRestore()
            return
        }
        if (slots.isNotEmpty() && sameBlitEntryLayout(libraryEntries, next)) {
            libraryEntries = next
            applyPendingScrollRestore()
            return
        }
        val offset = contentOffset
        libraryEntries = next
        rebuild()
        contentOffset = offset.coerceIn(0, maxScroll())
        updateFirstIndex()
        applyPendingScrollRestore()
        invalidate()
        refreshFlingMax()
        maybeLoadMore()
        applyPendingScroll()
        maybeReportFirstVisibleWindowPainted()
    }

    fun bindEntries(next: List<GalleryGridEntry>) {
        if (next === entries && slots.isNotEmpty()) {
            applyPendingScrollRestore()
            applyPendingScroll()
            return
        }
        if (slots.isNotEmpty() && sameBlitEntryLayout(entries, next)) {
            val previousMounted = entries.size
            dropChangedThumbs(entries, next)
            entries = next
            fillMountedSlotPaths(previousMounted)
            applyPendingScrollRestore()
            invalidate()
            scheduleDecode()
            scheduleBadgeResolve()
            maybeLoadMore()
            applyPendingScroll()
            maybeReportFirstVisibleWindowPainted()
            return
        }
        val reserved = libraryEntries.isNotEmpty() &&
            slots.size == libraryEntries.size &&
            next.size <= libraryEntries.size
        if (reserved) {
            val previousMounted = entries.size
            dropChangedThumbs(entries, next)
            entries = next
            retainMountedBadges()
            fillMountedSlotPaths(previousMounted)
            updateFirstIndex()
            applyPendingScrollRestore()
            invalidate()
            scheduleDecode()
            scheduleBadgeResolve()
            refreshFlingMax()
            maybeLoadMore()
            applyPendingScroll()
            if (!scrollActive && !pinchActive) trimSession()
            maybeReportFirstVisibleWindowPainted()
            return
        }
        val offset = contentOffset
        decodeGeneration++
        decodeInFlight = false
        decodeAgain = false
        visibleDecodeSettled = false
        for (handler in decodeHandlers) handler.removeCallbacksAndMessages(null)
        entries = next
        retainMountedBadges()
        rebuild()
        contentOffset = offset.coerceIn(0, maxScroll())
        updateFirstIndex()
        applyPendingScrollRestore()
        invalidate()
        scheduleDecode()
        scheduleBadgeResolve()
        refreshFlingMax()
        maybeLoadMore()
        applyPendingScroll()
        if (!scrollActive && !pinchActive) trimSession()
        maybeReportFirstVisibleWindowPainted()
    }

    private fun applyPendingScrollRestore() {
        if (pendingRestoreOffset < 0 || slots.isEmpty() || width <= 0 || height <= 0) return
        contentOffset = pendingRestoreOffset.coerceIn(0, maxScroll())
        pendingRestoreOffset = -1
        updateFirstIndex()
        invalidate()
    }

    fun bindMetrics(
        cellMin: Int,
        gap: Int,
        padStart: Int,
        padEnd: Int,
        padTop: Int,
        padBottom: Int,
        headerHeight: Int,
        yearHeaderHeight: Int,
        showTimeline: Boolean,
    ) {
        if (cellMin == cellMinPx && gap == gapPx && padStart == padStartPx && padEnd == padEndPx &&
            padTop == padTopPx && padBottom == padBottomPx && headerHeight == headerHeightPx &&
            yearHeaderHeight == yearHeaderHeightPx && showTimeline == timeline
        ) {
            return
        }
        val keep = firstVisible
        cellMinPx = cellMin
        gapPx = gap
        padStartPx = padStart
        padEndPx = padEnd
        padTopPx = padTop
        padBottomPx = padBottom
        headerHeightPx = headerHeight
        yearHeaderHeightPx = yearHeaderHeight
        timeline = showTimeline
        rebuild()
        if (pendingRestoreOffset >= 0) {
            applyPendingScrollRestore()
        } else if (slots.isNotEmpty()) {
            contentOffset = slots[keep.coerceIn(0, slots.lastIndex)].top.coerceIn(0, maxScroll())
        }
        updateFirstIndex()
        invalidate()
        scheduleDecode()
        maybeReportFirstVisibleWindowPainted()
    }

    fun bindSelection(mode: Boolean, paths: Set<String>) {
        if (mode == selectionMode && paths == selectedPaths) return
        selectionMode = mode
        selectedPaths = paths
        invalidate()
    }

    fun bindIcons(cloud: Bitmap, synced: Bitmap, local: Bitmap, missingThumb: Bitmap) {
        if (cloud === iconCloud && synced === iconSynced && local === iconLocal &&
            missingThumb === iconMissingThumb
        ) {
            return
        }
        iconCloud = cloud
        iconSynced = synced
        iconLocal = local
        iconMissingThumb = missingThumb
        invalidate()
    }

    /**
     * Para o embalo no lugar. O mesmo toque não abre a foto nem inicia seleção.
     * Vários despachos do mesmo ACTION_DOWN (Compose e a view) compartilham o tempo.
     */
    fun haltCoast(eventTimeMs: Long) {
        if (!coast.onFingerDown(eventTimeMs, !scroller.isFinished)) return
        scroller.forceFinished(true)
        invalidate()
    }

    fun currentContentOffset(): Int = contentOffset

    fun currentFirstVisibleIndex(): Int = firstVisible

    /** Volta à posição guardada depois que os slots e a altura existem. */
    fun requestScrollRestore(offset: Int) {
        pendingRestoreOffset = offset.coerceAtLeast(0)
        applyPendingScrollRestore()
    }

    /**
     * Tira da sessão só as miniaturas da janela visível, sem reciclá-las.
     * O resto continua na sessão e [release] recicla.
     */
    fun detachVisibleThumbs(): Map<String, Bitmap> {
        if (slots.isEmpty() || width <= 0 || height <= 0) return emptyMap()
        val first = blitFirstVisibleIndex(slots, contentOffset)
        var last = first
        val bottom = contentOffset + height
        while (last < slots.lastIndex && slots[last + 1].top < bottom) last++
        val parked = LinkedHashMap<String, Bitmap>()
        synchronized(cacheLock) {
            for (index in first..last) {
                val path = slots[index].path ?: continue
                val bitmap = session.remove(path) ?: continue
                if (bitmap.isRecycled) continue
                sessionByteCount = (sessionByteCount - blitBitmapBytes(bitmap)).coerceAtLeast(0)
                parked[path] = bitmap
            }
        }
        return parked
    }

    fun adoptThumbs(thumbs: Map<String, Bitmap>) {
        if (thumbs.isEmpty() || released) return
        synchronized(cacheLock) {
            for ((path, bitmap) in thumbs) {
                if (bitmap.isRecycled) continue
                val previous = session.put(path, bitmap)
                if (previous != null && previous !== bitmap && !previous.isRecycled) {
                    sessionByteCount = (sessionByteCount - blitBitmapBytes(previous)).coerceAtLeast(0)
                    GridOpenBitmapPin.retire(previous)
                }
                if (previous !== bitmap) sessionByteCount += blitBitmapBytes(bitmap)
            }
        }
    }

    fun scrollToEntry(index: Int) {
        pendingRestoreOffset = -1
        val library = layoutEntries()
        if (library.isEmpty()) return
        val target = index.coerceIn(0, library.lastIndex)
        if (target >= entries.size && entries.size < library.size) {
            pendingScrollIndex = target
            onNeedMountThrough(target)
            return
        }
        pendingScrollIndex = -1
        scroller.forceFinished(true)
        coast.onFlingSettled()
        if (slots.isEmpty()) return
        val slot = slots[target.coerceIn(0, slots.lastIndex)]
        contentOffset = slot.top.coerceIn(0, maxScroll())
        updateFirstIndex()
        invalidate()
        beginScroll()
        mainHandler.removeCallbacks(scrubEnd)
        mainHandler.postDelayed(scrubEnd, 120)
    }

    fun release() {
        released = true
        decodeGeneration++
        badgeGeneration++
        mainHandler.removeCallbacks(decodeRunnable)
        mainHandler.removeCallbacks(longPressTask)
        for (handler in decodeHandlers) handler.removeCallbacksAndMessages(null)
        badgeHandler.removeCallbacksAndMessages(null)
        for (thread in decodeThreads) thread.quitSafely()
        badgeThread.quitSafely()
        synchronized(cacheLock) {
            for (bitmap in session.values) {
                if (!bitmap.isRecycled) bitmap.recycle()
            }
            session.clear()
            sessionByteCount = 0
        }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        val keep = firstVisible
        rebuild()
        if (pendingRestoreOffset >= 0) {
            applyPendingScrollRestore()
        } else if (slots.isNotEmpty()) {
            contentOffset = slots[keep.coerceIn(0, slots.lastIndex)].top.coerceIn(0, maxScroll())
        }
        updateFirstIndex()
        scheduleDecode()
        scheduleBadgeResolve()
        maybeLoadMore()
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            parent?.requestDisallowInterceptTouchEvent(true)
            haltCoast(event.eventTime)
        }
        return super.dispatchTouchEvent(event)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                haltCoast(event.eventTime)
                beginSingleFinger(event)
            }
            MotionEvent.ACTION_POINTER_DOWN -> haltCoast(event.eventTime)
            MotionEvent.ACTION_MOVE -> {
                if (coast.flinging || !scroller.isFinished) haltCoast(event.eventTime)
                if (!pinchLocked &&
                    (abs(event.x - downX) > touchSlop || abs(event.y - downY) > touchSlop)
                ) {
                    mainHandler.removeCallbacks(longPressTask)
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> coast.onFingerUp()
        }
        if (event.pointerCount >= 2 || event.actionMasked == MotionEvent.ACTION_POINTER_DOWN) {
            haltCoast(event.eventTime)
            lockPinch()
            pinch(event)
            return true
        }
        if (event.actionMasked == MotionEvent.ACTION_POINTER_UP) {
            pinchDistance = 0f
            onMultiTouch(false)
        }
        gestures.onTouchEvent(event)
        if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) {
            coast.onFingerUp()
            mainHandler.removeCallbacks(longPressTask)
            selecting = false
            lastDragPath = null
            pinchDistance = 0f
            pinchLocked = false
            if (pinchActive) {
                pinchActive = false
                scheduleDecode()
            }
            if (scroller.isFinished) finishScroll()
        }
        return true
    }

    override fun computeScroll() {
        if (coast.fingerDown) {
            if (!scroller.isFinished) scroller.forceFinished(true)
            coast.onFlingSettled()
            return
        }
        if (!scroller.computeScrollOffset()) {
            if (coast.flinging) {
                coast.onFlingSettled()
                finishScroll()
            }
            return
        }
        val next = blitContentOffset(
            fingerDown = false,
            offset = contentOffset,
            scrollerY = scroller.currY,
        ).coerceIn(0, maxScroll())
        if (next != contentOffset) scrollingDown = next > contentOffset
        contentOffset = next
        updateFirstIndex()
        scheduleDecode()
        postInvalidateOnAnimation()
    }

    override fun onDraw(canvas: Canvas) {
        bitmapPaint.isFilterBitmap = !scrollActive
        canvas.drawColor(pageColor)
        if (slots.isEmpty()) return
        val bottom = contentOffset + height
        var index = blitFirstVisibleIndex(slots, contentOffset)
        canvas.save()
        canvas.translate(0f, -contentOffset.toFloat())
        synchronized(cacheLock) {
            while (index <= slots.lastIndex) {
                val slot = slots[index]
                if (slot.top >= bottom) break
                when {
                    slot.path != null -> drawPhoto(canvas, slot)
                    slot.title != null -> drawHeader(canvas, slot)
                    else -> drawReservedPhoto(canvas, slot)
                }
                index++
            }
        }
        canvas.restore()
        maybeReportFirstVisibleWindowPainted()
    }

    private fun drawHeader(canvas: Canvas, slot: BlitSlot) {
        fillPaint.color = headerBackground
        canvas.drawRect(
            0f,
            slot.top.toFloat(),
            width.toFloat(),
            (slot.top + slot.height).toFloat(),
            fillPaint,
        )
        val title = slot.title ?: return
        textPaint.color = headerTextColor
        val textScale = resources.displayMetrics.density
        textPaint.textSize = if (slot.height >= yearHeaderHeightPx) 22f * textScale else 16f * textScale
        val metrics = textPaint.fontMetrics
        val baseline = slot.top + slot.height / 2f - (metrics.ascent + metrics.descent) / 2f
        canvas.drawText(title, padStartPx + 12f * resources.displayMetrics.density, baseline, textPaint)
    }

    private fun drawPhoto(canvas: Canvas, slot: BlitSlot) {
        val entry = entries.getOrNull(slot.entryIndex) as? GalleryGridEntry.Photo ?: return
        val item = entry.item
        dst.set(slot.left, slot.top, slot.left + slot.width, slot.top + slot.height)
        val bitmap = bitmapFor(item)
        if (bitmap == null || bitmap.isRecycled) {
            if (item.missingThumbnail && !item.canBrowseFromMediaStore()) {
                drawMissingThumbnail(canvas, slot)
                drawBadge(canvas, slot, item)
                if (item.kind == MediaKind.VIDEO) {
                    drawDuration(canvas, slot, item.videoDurationMs)
                }
            }
            return
        }
        centerCrop(bitmap, dst)
        canvas.drawBitmap(bitmap, src, dst, bitmapPaint)
        if (selectionMode) {
            drawSelection(canvas, slot, item.canonicalPath)
        }
        drawBadge(canvas, slot, item)
        if (item.kind == MediaKind.VIDEO) {
            drawDuration(canvas, slot, item.videoDurationMs)
        }
    }

    private fun centerCrop(bitmap: Bitmap, destination: Rect) {
        val scale = max(
            destination.width().toFloat() / bitmap.width.coerceAtLeast(1),
            destination.height().toFloat() / bitmap.height.coerceAtLeast(1),
        )
        val srcW = (destination.width() / scale).roundToInt().coerceAtMost(bitmap.width)
        val srcH = (destination.height() / scale).roundToInt().coerceAtMost(bitmap.height)
        val left = ((bitmap.width - srcW) / 2).coerceAtLeast(0)
        val top = ((bitmap.height - srcH) / 2).coerceAtLeast(0)
        src.set(left, top, left + srcW, top + srcH)
    }

    private fun drawSelection(canvas: Canvas, slot: BlitSlot, path: String) {
        val selected = path in selectedPaths
        val radius = (slot.width * 0.07f).coerceIn(12f, 22f)
        val cx = slot.left + radius + 8f
        val cy = slot.top + radius + 8f
        badgeFill.style = Paint.Style.FILL
        badgeFill.color = if (selected) selectionColor else 0x66000000
        canvas.drawCircle(cx, cy, radius, badgeFill)
        badgeFill.style = Paint.Style.STROKE
        badgeFill.strokeWidth = 2f
        badgeFill.color = 0xFFFFFFFF.toInt()
        canvas.drawCircle(cx, cy, radius - 1f, badgeFill)
        badgeFill.style = Paint.Style.FILL
        if (selected) {
        badgeText.textAlign = Paint.Align.CENTER
        badgeText.color = 0xFFFFFFFF.toInt()
        badgeText.textSize = radius
        canvas.drawText("✓", cx, cy - (badgeText.ascent() + badgeText.descent()) / 2f, badgeText)
        }
    }

    private fun drawMissingThumbnail(canvas: Canvas, slot: BlitSlot) {
        fillPaint.color = placeholderColor
        canvas.drawRect(dst, fillPaint)
        val icon = iconMissingThumb ?: return
        val iconPx = (slot.width * 0.38f).coerceIn(28f, 72f)
        val left = slot.left + (slot.width - iconPx) / 2f
        val top = slot.top + (slot.height - iconPx) / 2f
        dst.set(left.toInt(), top.toInt(), (left + iconPx).toInt(), (top + iconPx).toInt())
        canvas.drawBitmap(icon, null, dst, bitmapPaint)
        dst.set(slot.left, slot.top, slot.left + slot.width, slot.top + slot.height)
    }

    private fun drawBadge(canvas: Canvas, slot: BlitSlot, item: GalleryDisplayItem) {
        val state = badgeForDraw(item) ?: return
        val icon = when (state) {
            CloudSyncState.LOCAL_ONLY -> iconLocal
            CloudSyncState.SYNCED -> iconSynced
            else -> iconCloud
        } ?: return
        val density = resources.displayMetrics.density
        val preferred = 22f * density
        val iconPx = preferred.coerceAtMost(slot.width * 0.34f).coerceAtLeast(12f)
        val pad = 6f * density
        val left = slot.left + slot.width - iconPx - pad
        val top = slot.top + pad
        dst.set(left.toInt(), top.toInt(), (left + iconPx).toInt(), (top + iconPx).toInt())
        canvas.drawBitmap(icon, null, dst, bitmapPaint)
    }

    private fun drawDuration(canvas: Canvas, slot: BlitSlot, durationMs: Long?) {
        val label = durationMs?.let { formatVideoDuration(it) }.orEmpty()
        val text = if (label.isEmpty()) "▶" else "▶ $label"
        badgeText.textAlign = Paint.Align.LEFT
        badgeText.color = 0xFFFFFFFF.toInt()
        badgeText.textSize = 11f * resources.displayMetrics.density
        val pad = 6f * resources.displayMetrics.density
        val textWidth = badgeText.measureText(text)
        val left = slot.left + pad
        val bottom = slot.top + slot.height - pad
        val top = bottom - badgeText.textSize - pad
        fillPaint.color = 0x99000000.toInt()
        canvas.drawRoundRect(left, top, left + textWidth + pad * 2, bottom, 8f, 8f, fillPaint)
        canvas.drawText(
            text,
            left + pad,
            bottom - pad / 2f - badgeText.descent(),
            badgeText,
        )
    }

    private fun layoutEntries(): List<GalleryGridEntry> =
        if (libraryEntries.isNotEmpty()) libraryEntries else entries

    private fun rebuild() {
        val source = layoutEntries()
        if (width <= 0 || source.isEmpty()) {
            slots = emptyList()
            contentHeight = 0
            return
        }
        val layout = buildBlitLayout(
            count = source.size,
            isHeader = { source[it] is GalleryGridEntry.Header },
            isYear = { (source[it] as? GalleryGridEntry.Header)?.header?.kind == TimelineHeaderKind.YEAR },
            pathAt = { index ->
                if (index >= entries.size) null
                else (entries[index] as? GalleryGridEntry.Photo)?.item?.canonicalPath
            },
            titleAt = { (source[it] as? GalleryGridEntry.Header)?.header?.title },
            width = width,
            cellMin = cellMinPx.coerceAtLeast(1),
            gap = gapPx,
            padStart = padStartPx,
            padEnd = padEndPx,
            padTop = if (timeline) padTopPx else gapPx,
            padBottom = padBottomPx,
            headerHeight = headerHeightPx,
            yearHeaderHeight = yearHeaderHeightPx,
        )
        slots = ArrayList(layout.slots)
        contentHeight = layout.contentHeight
        cellSize = layout.cellSize
    }

    private fun fillMountedSlotPaths(previousMounted: Int) {
        val mutable = slots as? ArrayList<BlitSlot> ?: return
        fillMountedBlitSlotPaths(mutable, entries, previousMounted)
    }

    private fun retainMountedBadges() {
        val live = HashSet<String>()
        for (entry in entries) {
            val path = (entry as? GalleryGridEntry.Photo)?.item?.canonicalPath ?: continue
            live.add(path)
        }
        badgeReady.retainAll(live)
        badgeState.keys.retainAll(live)
        badgeSignature.keys.retainAll(live)
    }

    private fun applyPendingScroll() {
        val target = pendingScrollIndex
        if (target < 0) return
        if (target >= entries.size) {
            onNeedMountThrough(target)
            return
        }
        scrollToEntry(target)
    }

    /**
     * A altura já está reservada. Página nova não muda o máximo e não reinicia o fling:
     * o flywheel somaria a velocidade que ainda corre.
     */
    private fun refreshFlingMax() {
        if (coast.fingerDown || scroller.isFinished) return
        val max = maxScroll()
        if (!blitFlingMaxChanged(flingMaxScroll, max)) return
        val speed = scroller.currVelocity.roundToInt().coerceAtLeast(0)
        val signed = if (scrollingDown) speed else -speed
        scroller.forceFinished(true)
        flingMaxScroll = max
        scroller.fling(
            0,
            contentOffset,
            0,
            signed,
            0,
            0,
            0,
            max,
        )
        postInvalidateOnAnimation()
    }

    private fun drawReservedPhoto(canvas: Canvas, slot: BlitSlot) {
        fillPaint.color = placeholderColor
        canvas.drawRect(
            slot.left.toFloat(),
            slot.top.toFloat(),
            (slot.left + slot.width).toFloat(),
            (slot.top + slot.height).toFloat(),
            fillPaint,
        )
    }

    private fun scrollBy(dy: Int) {
        if (dy == 0) return
        val next = (contentOffset + dy).coerceIn(0, maxScroll())
        if (next == contentOffset) return
        scrollingDown = next > contentOffset
        contentOffset = next
        updateFirstIndex()
        invalidate()
        scheduleDecode()
    }

    private fun maxScroll(): Int = (contentHeight - height).coerceAtLeast(0)

    private fun beginScroll() {
        if (scrollActive) return
        scrollActive = true
        if (zeroDecodeWhileScrolling) {
            decodeGeneration++
            decodeInFlight = false
            decodeAgain = false
            mainHandler.removeCallbacks(decodeRunnable)
            for (handler in decodeHandlers) handler.removeCallbacksAndMessages(null)
        } else {
            scheduleDecode()
        }
        badgeGeneration++
        badgeHandler.removeCallbacksAndMessages(null)
        GalleryGridScrollGate.isUserScrollingGrid = true
        onUserScrollActive(true)
    }

    private fun finishScroll() {
        val idleAlready = !scrollActive && !coast.flinging
        if (!idleAlready) {
            scrollActive = false
            coast.onFlingSettled()
            GalleryGridScrollGate.isUserScrollingGrid = false
            onScrollEnd()
            onUserScrollActive(false)
        }
        trimSession()
        publishFirstIndex(force = true)
        scheduleDecode()
        scheduleBadgeResolve()
        maybeLoadMore()
    }

    private fun updateFirstIndex() {
        val index = blitFirstVisibleIndex(slots, contentOffset)
        if (index != firstVisible) {
            firstVisible = index
            publishFirstIndex(force = false)
        }
        val start = contentOffset <= 0
        val end = blitAtLibraryEnd(
            contentOffset = contentOffset,
            maxScroll = maxScroll(),
            laidOutCount = slots.size,
            libraryCount = layoutEntries().size,
        )
        if (start != atStart || end != atEnd) {
            atStart = start
            atEnd = end
            onEdges(start, end)
        }
        maybeLoadMore()
    }

    private var lastPublishedFirstIndex: Int = Int.MIN_VALUE
    private var lastFirstIndexPublishMs: Long = Long.MIN_VALUE

    private fun publishFirstIndex(force: Boolean) {
        val now = android.os.SystemClock.uptimeMillis()
        val scrolling = scrollActive || coast.flinging
        if (!force && !shouldPublishBlitScrollIndex(
                scrolling = scrolling,
                index = firstVisible,
                lastPublished = lastPublishedFirstIndex,
                nowMs = now,
                lastPublishMs = lastFirstIndexPublishMs,
            )
        ) {
            return
        }
        lastPublishedFirstIndex = firstVisible
        lastFirstIndexPublishMs = now
        onFirstIndex(firstVisible)
    }

    private fun maybeLoadMore() {
        // A página seguinte entra ainda na rolagem, com folga abaixo da tela.
        // Esperar a lista parar deixava o fim da janela vazio no meio do embalo.
        if (pinchActive || slots.isEmpty()) return
        val count = entries.size.coerceAtMost(slots.size)
        if (count <= 0 || count == loadMoreArmedForCount) return
        if (libraryEntries.isNotEmpty() && count >= libraryEntries.size) return
        val last = blitFirstVisibleIndex(slots, contentOffset + height)
        if (!GalleryGridPagination.needsAnotherPage(count, last)) return
        loadMoreArmedForCount = count
        onNearEnd()
    }

    private fun hit(x: Float, y: Float): String? {
        return blitPathAt(slots, x.roundToInt(), (y + contentOffset).roundToInt())
    }

    /** Vídeos locais cujo centro está na tela, na ordem da grade. */
    internal fun localVideosOnScreen(): List<GridVideoPreviewTarget> {
        if (height <= 0 || slots.isEmpty()) return emptyList()
        val viewportTop = contentOffset
        val viewportBottom = contentOffset + height
        val targets = ArrayList<GridVideoPreviewTarget>()
        for (slot in slots) {
            val center = slot.top + slot.height / 2
            if (center < viewportTop || center >= viewportBottom) continue
            val item = (entries.getOrNull(slot.entryIndex) as? GalleryGridEntry.Photo)?.item ?: continue
            if (!item.playsInlineLocalVideo()) continue
            val uri = item.playbackUri() ?: continue
            if (slot.width <= 0 || slot.height <= 0) continue
            targets.add(
                GridVideoPreviewTarget(
                    canonicalPath = item.canonicalPath,
                    uri = uri,
                    left = slot.left,
                    top = slot.top - contentOffset,
                    width = slot.width,
                    height = slot.height,
                ),
            )
        }
        return targets
    }

    /** Quadrado visível da foto, para o fechamento voltar ao mesmo lugar da grade. */
    fun visibleExpandOrigin(path: String): GridExpandOrigin? {
        val origin = expandOrigin(path)
        if (origin.bitmap == null || origin.width <= 0 || origin.height <= 0) {
            releaseGridExpandBitmap(origin)
            return null
        }
        val viewRight = locRight()
        val viewBottom = locBottom()
        val visible = origin.left < viewRight &&
            origin.top < viewBottom &&
            origin.left + origin.width > locLeft() &&
            origin.top + origin.height > locTop()
        if (!visible) {
            releaseGridExpandBitmap(origin)
            return null
        }
        return origin
    }

    private fun locLeft(): Int {
        val loc = IntArray(2)
        getLocationInWindow(loc)
        return loc[0]
    }

    private fun locTop(): Int {
        val loc = IntArray(2)
        getLocationInWindow(loc)
        return loc[1]
    }

    private fun locRight(): Int = locLeft() + width

    private fun locBottom(): Int = locTop() + height

    /** Cópia do quadrado já desenhado, para a foto abrir crescendo desse lugar. */
    private fun expandOrigin(path: String): GridExpandOrigin {
        val slot = slots.firstOrNull { it.path == path }
        val item = entries.firstOrNull { entry ->
            (entry as? GalleryGridEntry.Photo)?.item?.canonicalPath == path
        } as? GalleryGridEntry.Photo
        val kind = item?.item?.kind ?: MediaKind.IMAGE
        if (slot == null) {
            return GridExpandOrigin(path, kind, 0, 0, 0, 0, null)
        }
        val loc = IntArray(2)
        getLocationInWindow(loc)
        val source = item?.item?.let { bitmapFor(it) }?.takeUnless { it.isRecycled }
        if (source != null) {
            GridOpenBitmapPin.pin(source)
        }
        return GridExpandOrigin(
            canonicalPath = path,
            kind = kind,
            left = loc[0] + slot.left,
            top = loc[1] + slot.top - contentOffset,
            width = slot.width,
            height = slot.height,
            bitmap = source,
            ownsBitmap = false,
        )
    }

    private fun beginSingleFinger(event: MotionEvent) {
        pinchLocked = false
        // A pinça anterior não pode engolir os toques seguintes.
        ignoreTapAfterPinch = false
        openedSelectionThisGesture = false
        downX = event.x
        downY = event.y
        mainHandler.removeCallbacks(longPressTask)
        if (!coast.ignoreTapAfterCoast) {
            mainHandler.postDelayed(longPressTask, longPressTimeout)
        }
    }

    private fun fireLongPress() {
        if (pinchLocked || pinchActive) return
        val path = hit(downX, downY) ?: return
        selecting = true
        openedSelectionThisGesture = !selectionMode
        lastDragPath = path
        performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        onLongPressPath(path)
    }

    private fun lockPinch() {
        beginScroll()
        val pointers = 2
        mainHandler.removeCallbacks(longPressTask)
        pinchLocked = true
        pinchActive = true
        ignoreTapAfterPinch = true
        selecting = false
        lastDragPath = null
        decodeGeneration++
        for (handler in decodeHandlers) handler.removeCallbacksAndMessages(null)
        decodeInFlight = false
        decodeAgain = false
        if (pinchAbortsSelectionOpenedByThisGesture(pointers, openedSelectionThisGesture)) {
            openedSelectionThisGesture = false
            onPinchCancelSelection()
        }
    }

    private fun pinch(event: MotionEvent) {
        if (event.pointerCount < 2) return
        scroller.forceFinished(true)
        coast.onFlingSettled()
        selecting = false
        val dx = event.getX(0) - event.getX(1)
        val dy = event.getY(0) - event.getY(1)
        val distance = kotlin.math.hypot(dx.toDouble(), dy.toDouble()).toFloat()
        when (event.actionMasked) {
            MotionEvent.ACTION_POINTER_DOWN -> {
                pinchDistance = distance
                onMultiTouch(true)
                finishScroll()
            }
            MotionEvent.ACTION_MOVE -> {
                val previous = pinchDistance
                if (previous > 1f && distance > 1f) {
                    val zoom = distance / previous
                    if (zoom.isFinite() && abs(zoom - 1f) > 0.001f) onPinch(zoom)
                }
                pinchDistance = distance
            }
            MotionEvent.ACTION_POINTER_UP, MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                pinchDistance = 0f
                onMultiTouch(false)
            }
        }
    }

    private fun badgeForDraw(item: GalleryDisplayItem): CloudSyncState? {
        val deviceOnly = galleryDeviceLibraryOnly(context)
        val instant = galleryGridCloudBadge(item, deviceOnly)
        val signature = badgeSignatureOf(item, deviceOnly)
        if (item.canonicalPath !in badgeReady || badgeSignature[item.canonicalPath] != signature) {
            return instant
        }
        return mergeGalleryGridBadge(instant, badgeState[item.canonicalPath])
    }

    private fun scheduleBadgeResolve() {
        if (scrollActive || slots.isEmpty() || width == 0) return
        val generation = ++badgeGeneration
        val first = blitFirstVisibleIndex(slots, contentOffset)
        val bottom = contentOffset + height
        var last = first
        while (last < slots.lastIndex && slots[last].top < bottom) last++
        val from = (first - 24).coerceAtLeast(0)
        val to = (last + 36).coerceAtMost(slots.lastIndex)
        val jobs = ArrayList<GalleryDisplayItem>()
        val signatures = ArrayList<String>()
        for (index in from..to) {
            val item = (entries.getOrNull(slots[index].entryIndex) as? GalleryGridEntry.Photo)?.item ?: continue
            val signature = badgeSignatureOf(item, galleryDeviceLibraryOnly(context))
            if (badgeReady.contains(item.canonicalPath) && badgeSignature[item.canonicalPath] == signature) {
                continue
            }
            jobs.add(item)
            signatures.add(signature)
        }
        if (jobs.isEmpty()) return
        badgeHandler.post badgeResolve@{
            val resolved = ArrayList<Triple<String, String, CloudSyncState?>>(jobs.size)
            for (index in jobs.indices) {
                if (generation != badgeGeneration || GalleryGridScrollGate.isUserScrollingGrid) return@badgeResolve
                val item = jobs[index]
                val deviceOnly = galleryDeviceLibraryOnly(context)
                val state = try {
                    mergeGalleryGridBadge(
                        galleryGridCloudBadge(item, deviceOnly),
                        galleryCloudOverlayState(item, context, deviceOnly),
                    )
                } catch (_: Exception) {
                    galleryGridCloudBadge(item, deviceOnly)
                }
                resolved.add(Triple(item.canonicalPath, signatures[index], state))
            }
            mainHandler.post {
                if (generation != badgeGeneration) return@post
                for ((path, signature, state) in resolved) {
                    badgeSignature[path] = signature
                    badgeState[path] = state
                    badgeReady.add(path)
                }
                if (!scrollActive) invalidate()
            }
        }
    }

    private fun maybeReportFirstVisibleWindowPainted() {
        if (released || firstVisibleWindowPaintedReported) return
        if (!firstVisibleWindowReady()) return
        firstVisibleWindowPaintedReported = true
        onFirstVisibleWindowPainted()
    }

    private fun firstVisibleWindowReady(): Boolean {
        val library = layoutEntries()
        if (slots.isEmpty() || width <= 0 || height <= 0) {
            return blitFirstVisibleWindowPainted(
                width = width,
                height = height,
                libraryCount = library.size,
                slotCount = slots.size,
                visiblePhotoCount = 0,
                visiblePhotosMounted = false,
                visibleThumbsInMemory = false,
                visibleDecodeSettled = visibleDecodeSettled,
            )
        }
        val first = blitFirstVisibleIndex(slots, contentOffset)
        var last = first
        val bottom = contentOffset + height
        while (last < slots.lastIndex && slots[last + 1].top < bottom) last++
        var visiblePhotoCount = 0
        var mounted = true
        var thumbsInMemory = true
        for (index in first..last) {
            val slot = slots[index]
            if (slot.title != null) continue
            visiblePhotoCount++
            val path = slot.path
            if (path == null) {
                mounted = false
                thumbsInMemory = false
                continue
            }
            val item = (entries.getOrNull(slot.entryIndex) as? GalleryGridEntry.Photo)?.item
            if (item == null) {
                mounted = false
                thumbsInMemory = false
                continue
            }
            if (bitmapFor(item) != null) continue
            if (item.missingThumbnail && !item.canBrowseFromMediaStore()) continue
            thumbsInMemory = false
        }
        return blitFirstVisibleWindowPainted(
            width = width,
            height = height,
            libraryCount = library.size,
            slotCount = slots.size,
            visiblePhotoCount = visiblePhotoCount,
            visiblePhotosMounted = mounted,
            visibleThumbsInMemory = thumbsInMemory,
            visibleDecodeSettled = visibleDecodeSettled,
        )
    }

    private fun scheduleDecode() {
        if (released || pinchActive) return
        if (scrollActive && zeroDecodeWhileScrolling) return
        if (decodeInFlight) {
            decodeAgain = true
            return
        }
        mainHandler.removeCallbacks(decodeRunnable)
        mainHandler.post(decodeRunnable)
    }

    private fun bitmapFor(item: GalleryDisplayItem): Bitmap? {
        val bitmap = session[item.canonicalPath] ?: return null
        if (bitmap.isRecycled) return null
        return bitmap
    }

    private fun enqueueVisible() {
        if (pinchActive || released || slots.isEmpty() || width == 0) return
        if (scrollActive && zeroDecodeWhileScrolling) return
        if (decodeInFlight) {
            decodeAgain = true
            return
        }
        val generation = ++decodeGeneration
        val target = blitThumbTargetPx(cellSize.coerceAtLeast(cellMinPx))
        val estimate = target.toLong() * target.toLong() * 2L
        val jobs = ArrayList<DecodeJob>(BLIT_PREFETCH_WAVE)
        val first = blitFirstVisibleIndex(slots, contentOffset)
        var last = first
        val bottom = contentOffset + height
        while (last < slots.lastIndex && slots[last + 1].top < bottom) last++
        var more = false
        if (scrollActive) {
            val mountedCount = entries.size.coerceAtMost(slots.size)
            val mountedLast = last.coerceAtMost((mountedCount - 1).coerceAtLeast(0))
            val indexes = blitScrollDecodeIndexes(
                slotCount = mountedCount,
                visibleFrom = first.coerceAtMost(mountedLast),
                visibleTo = mountedLast,
                scrollingDown = scrollingDown,
                aheadSlots = BLIT_SCROLL_AHEAD_SLOTS,
                maxIndexes = (mountedLast - first.coerceAtMost(mountedLast) + 1) + BLIT_SCROLL_AHEAD_SLOTS * 2,
            )
            for (index in indexes) {
                val visible = index in first..last
                val queuedBytes = sessionByteCount + jobs.size * estimate
                if (!visible && queuedBytes >= sessionBudgetBytes) break
                offerSlot(index, target, jobs, visible, savedThumbOnly = true)
            }
        } else {
            // Com a lista parada, decodifica a janela visível e a folga curta.
            // Não percorre o lote montado inteiro no primeiro idle.
            val mountedCount = entries.size.coerceAtMost(slots.size)
            val mountedLast = last.coerceAtMost((mountedCount - 1).coerceAtLeast(0))
            val indexes = blitScrollDecodeIndexes(
                slotCount = mountedCount,
                visibleFrom = first.coerceAtMost(mountedLast),
                visibleTo = mountedLast,
                scrollingDown = scrollingDown,
                aheadSlots = BLIT_SCROLL_AHEAD_SLOTS,
                maxIndexes = (mountedLast - first.coerceAtMost(mountedLast) + 1) + BLIT_SCROLL_AHEAD_SLOTS * 2,
            )
            var visited = 0
            var budgetStop = false
            for (index in indexes) {
                visited++
                val visible = index in first..last
                val queuedBytes = sessionByteCount + jobs.size * estimate
                if (!visible && queuedBytes >= sessionBudgetBytes) {
                    budgetStop = true
                    break
                }
                offerSlot(index, target, jobs, visible, savedThumbOnly = false)
                if (jobs.size >= BLIT_PREFETCH_WAVE) break
            }
            more = !budgetStop && visited < indexes.size
        }
        if (jobs.isEmpty()) {
            if (more) {
                scheduleDecode()
            } else {
                visibleDecodeSettled = true
                maybeReportFirstVisibleWindowPainted()
            }
            return
        }
        visibleDecodeSettled = false
        decodeInFlight = true
        val continueAfter = more
        val remaining = java.util.concurrent.atomic.AtomicInteger(jobs.size)
        for ((jobIndex, job) in jobs.withIndex()) {
            val handler = decodeHandlers[jobIndex % decodeHandlers.size]
            handler.post {
                if (released || generation != decodeGeneration) {
                    finishDecodeJob(remaining, generation, continueAfter)
                    return@post
                }
                resolveDecodeSources(job)
                val bitmap = if (job.file == null && job.uri == null) {
                    null
                } else {
                    decodeJob(job)
                }
                    ?: job.fallbackFile?.let { file ->
                        decodeJob(job.withSource(file, null))
                    }
                    ?: fullThumbFallback(job)?.let { file ->
                        decodeJob(job.withSource(file, null))
                    }
                    ?: mediaStoreFallback(job)?.let { uri ->
                        decodeJob(job.withSource(null, uri))
                    }
                val stillMatches = bitmap != null && decodeStillMatches(job)
                if (bitmap != null) {
                    if (released) {
                        if (!bitmap.isRecycled) bitmap.recycle()
                    } else {
                        mainHandler.post {
                            if (released || generation != decodeGeneration || bitmap.isRecycled) {
                                if (!bitmap.isRecycled) bitmap.recycle()
                            } else if (!stillMatches) {
                                if (!bitmap.isRecycled) bitmap.recycle()
                            } else {
                                rememberThumb(job.path, bitmap)
                                if (!pinchActive) invalidate()
                            }
                        }
                    }
                }
                finishDecodeJob(remaining, generation, continueAfter)
            }
        }
    }

    private fun finishDecodeJob(
        remaining: java.util.concurrent.atomic.AtomicInteger,
        generation: Int,
        continueAfter: Boolean,
    ) {
        if (remaining.decrementAndGet() != 0) return
        mainHandler.post {
            if (generation != decodeGeneration) return@post
            decodeInFlight = false
            val again = decodeAgain || continueAfter || scrollActive
            decodeAgain = false
            if (!released && !pinchActive && again) {
                scheduleDecode()
            } else if (!released) {
                visibleDecodeSettled = true
                maybeReportFirstVisibleWindowPainted()
            }
        }
    }

    private fun offerSlot(
        index: Int,
        target: Int,
        jobs: ArrayList<DecodeJob>,
        visible: Boolean,
        savedThumbOnly: Boolean,
    ) {
        val slot = slots.getOrNull(index) ?: return
        val item = (entries.getOrNull(slot.entryIndex) as? GalleryGridEntry.Photo)?.item ?: return
        if (jobs.any { it.path == item.canonicalPath }) return
        val held = synchronized(cacheLock) { session[item.canonicalPath] }
        if (held != null && !held.isRecycled &&
            blitThumbCoversTarget(min(held.width, held.height), target)
        ) {
            return
        }
        if (item.missingThumbnail && !item.canBrowseFromMediaStore()) return
        jobs.add(
            DecodeJob(
                path = item.canonicalPath,
                item = item,
                savedThumbOnly = savedThumbOnly,
                visible = visible,
            ),
        )
    }

    /** Disco e tamanho do JPEG ficam na thread de decode, fora da principal. */
    private fun resolveDecodeSources(job: DecodeJob) {
        if (job.savedThumbOnly) {
            val thumb = savedThumbFile(job.item)
            if (thumb != null) {
                job.file = thumb
                job.uri = null
                return
            }
            val uri = job.item.localUri
            if (job.item.canBrowseFromMediaStore() && uri != null) {
                job.file = null
                job.uri = uri
            }
            return
        }
        val source = (if (job.visible) blitDecodeSource(job.item) else blitAheadDecodeSource(job.item))
            ?: return
        job.file = source.first
        job.uri = source.second
        job.fallbackFile = if (source.second != null) savedThumbFile(job.item) else null
    }

    /** Uma bitmap por foto. A anterior só sai quando a nova já está no lugar, na thread principal. */
    private fun rememberThumb(path: String, bitmap: Bitmap) {
        synchronized(cacheLock) {
            val previous = session.put(path, bitmap)
            if (previous != null && previous !== bitmap && !previous.isRecycled) {
                sessionByteCount = (sessionByteCount - blitBitmapBytes(previous)).coerceAtLeast(0)
                GridOpenBitmapPin.retire(previous)
            }
            if (previous !== bitmap) sessionByteCount += blitBitmapBytes(bitmap)
        }
        trimSession()
    }

    /**
     * Só corre com o dedo parado. A janela visível fica. O que está longe, ou fora da lista, sai.
     * Se a própria janela passar do orçamento, ela permanece — a tela não fica cinza.
     */
    private fun trimSession() {
        if (pinchActive || released) return
        synchronized(cacheLock) {
            if (sessionByteCount <= sessionBudgetBytes || slots.isEmpty()) return
            val indexes = HashMap<String, Int>(slots.size)
            for (index in slots.indices) {
                val path = slots[index].path ?: continue
                if (path !in indexes) indexes[path] = index
            }
            val first = if (slots.isEmpty()) 0 else blitFirstVisibleIndex(slots, contentOffset)
            var last = first
            if (slots.isNotEmpty()) {
                val bottom = contentOffset + height
                while (last < slots.lastIndex && slots[last + 1].top < bottom) last++
            }
            val protectFrom = (first - BLIT_SESSION_PROTECT_SLOTS).coerceAtLeast(0)
            val protectTo = last + BLIT_SESSION_PROTECT_SLOTS
            val anchor = (first + last) / 2
            val orphans = session.keys.filter { it !in indexes }
            val order = orphans + blitThumbEvictOrder(indexes, anchor, protectFrom, protectTo)
            for (path in order) {
                if (sessionByteCount <= sessionBudgetBytes) return
                val bitmap = session.remove(path) ?: continue
                if (!bitmap.isRecycled) {
                    sessionByteCount = (sessionByteCount - blitBitmapBytes(bitmap)).coerceAtLeast(0)
                    GridOpenBitmapPin.retire(bitmap)
                }
            }
        }
    }

    private fun decodeJob(job: DecodeJob): Bitmap? {
        return runCatching {
            if (job.file == null) {
                val uri = job.uri ?: return null
                val item = entries.firstNotNullOfOrNull { entry ->
                    (entry as? GalleryGridEntry.Photo)?.item?.takeIf { it.canonicalPath == job.path }
                }
                val system = GalleryThumbnailModels.loadGridSystemThumbnail(
                    context = context,
                    uri = uri,
                    localMediaId = item?.localMediaId,
                    kind = item?.kind ?: MediaKind.IMAGE,
                    sizePx = blitThumbTargetPx(cellSize.coerceAtLeast(cellMinPx)),
                )
                if (system != null) return asBlitGridBitmap(system)
            }
            val file = job.file
            val gridThumb = file?.parentFile?.name == MediaCacheRepository.GRID_THUMBS_DIR
            val sample = if (gridThumb) {
                1
            } else {
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                if (file != null) {
                    BitmapFactory.decodeFile(file.absolutePath, bounds)
                } else {
                    val uri = job.uri ?: return null
                    context.contentResolver.openInputStream(uri)?.use { input ->
                        BitmapFactory.decodeStream(input, null, bounds)
                    }
                }
                if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
                val edge = blitThumbTargetPx(cellSize.coerceAtLeast(cellMinPx))
                sampleSize(bounds.outWidth, bounds.outHeight, edge)
            }
            val options = BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = blitGridBitmapConfig()
                inScaled = false
                inDither = true
            }
            val decoded = if (file != null) {
                BitmapFactory.decodeFile(file.absolutePath, options)
            } else {
                val uri = job.uri ?: return null
                context.contentResolver.openInputStream(uri)?.use { input ->
                    BitmapFactory.decodeStream(input, null, options)
                }
            } ?: return null
            asBlitGridBitmap(decoded)
        }.getOrNull()
    }

    init {
        setWillNotDraw(false)
        isClickable = true
        gestures.setIsLongpressEnabled(false)
    }

    /**
     * Página ainda fora da tela: a miniatura já gravada, que decodifica rápido.
     * A célula visível continua no arquivo local, em [blitDecodeSource].
     */
    private fun blitAheadDecodeSource(item: GalleryDisplayItem): Pair<File?, Uri?>? {
        savedThumbFile(item)?.let { return it to null }
        return blitDecodeSource(item)
    }

    private fun savedThumbFile(item: GalleryDisplayItem): File? {
        if (item.missingThumbnail) return null
        mediaCache.gridThumbIfReady(item.canonicalPath)?.let { grid ->
            if (!mediaCache.isSyncFailurePlaceholderThumbnail(grid)) return grid
        }
        val full = (gridPaintModel(item, mediaCache) as? DiskThumb)?.file?.takeIf { it.isFile }
            ?: return null
        if (mediaCache.isSyncFailurePlaceholderThumbnail(full)) return null
        mediaCache.scheduleGridThumb(item.canonicalPath, full)
        return full
    }

    private fun mediaStoreFallback(job: DecodeJob): Uri? {
        if (job.uri != null) return null
        val item = entries.firstNotNullOfOrNull { entry ->
            (entry as? GalleryGridEntry.Photo)?.item?.takeIf { it.canonicalPath == job.path }
        } ?: return null
        if (item.localReleasedForSpace) return null
        if (item.cloudState == CloudSyncState.CLOUD_ONLY ||
            item.cloudState == CloudSyncState.PENDING_DOWNLOAD
        ) {
            return null
        }
        return item.localUri
    }

    private fun fullThumbFallback(job: DecodeJob): File? {
        val item = entries.firstNotNullOfOrNull { entry ->
            (entry as? GalleryGridEntry.Photo)?.item?.takeIf { it.canonicalPath == job.path }
        } ?: return null
        val full = (gridPaintModel(item, mediaCache) as? DiskThumb)?.file?.takeIf { it.isFile }
            ?: return null
        if (full.absolutePath == job.file?.absolutePath) return null
        return full
    }

    private fun decodeStillMatches(job: DecodeJob): Boolean {
        val item = entries.firstNotNullOfOrNull { entry ->
            (entry as? GalleryGridEntry.Photo)?.item?.takeIf { it.canonicalPath == job.path }
        } ?: return false
        val decoded = job.file?.absolutePath ?: return true
        val grid = mediaCache.gridThumbIfReady(item.canonicalPath)?.absolutePath
        val full = (gridPaintModel(item, mediaCache) as? DiskThumb)?.file?.absolutePath
        return decoded == grid ||
            decoded == full ||
            decoded == job.fallbackFile?.absolutePath
    }

    private fun dropChangedThumbs(previous: List<GalleryGridEntry>, next: List<GalleryGridEntry>) {
        val before = HashMap<String, GalleryDisplayItem>(previous.size)
        for (entry in previous) {
            val item = (entry as? GalleryGridEntry.Photo)?.item ?: continue
            before[item.canonicalPath] = item
        }
        for (entry in next) {
            val item = (entry as? GalleryGridEntry.Photo)?.item ?: continue
            val old = before[item.canonicalPath] ?: continue
            if (old.cachedPlaceholderThumb?.path == item.cachedPlaceholderThumb?.path &&
                old.localUri == item.localUri
            ) {
                continue
            }
            val stillPaintable = item.cachedPlaceholderThumb != null ||
                (item.localUri != null && !item.localReleasedForSpace)
            if (stillPaintable) continue
            dropSessionThumb(item.canonicalPath)
        }
    }

    private fun dropSessionThumb(path: String) {
        synchronized(cacheLock) {
            val previous = session.remove(path) ?: return
            if (!previous.isRecycled) {
                sessionByteCount = (sessionByteCount - blitBitmapBytes(previous)).coerceAtLeast(0)
                GridOpenBitmapPin.retire(previous)
            }
        }
    }

    /** JPEG da grade, ou a miniatura do MediaStore enquanto esse arquivo não existe. */
    private fun blitDecodeSource(item: GalleryDisplayItem): Pair<File?, Uri?>? {
        savedThumbFile(item)?.let { return it to null }
        val uri = item.localUri
        if (uri != null && !item.localReleasedForSpace &&
            item.cloudState != CloudSyncState.CLOUD_ONLY &&
            item.cloudState != CloudSyncState.PENDING_DOWNLOAD
        ) {
            return null to uri
        }
        val model = gridPaintModel(item, mediaCache) ?: return null
        val file = (model as? DiskThumb)?.file?.takeIf { it.isFile }
        if (file == null) return null
        if (mediaCache.isSyncFailurePlaceholderThumbnail(file)) return null
        return file to null
    }
}

/** Mesma ordem de cabeçalhos e fotos. A miniatura pode ter mudado; a grade não remonta. */
internal fun sameBlitEntryLayout(
    previous: List<GalleryGridEntry>,
    next: List<GalleryGridEntry>,
): Boolean {
    if (previous.size != next.size) return false
    for (index in previous.indices) {
        val left = previous[index]
        val right = next[index]
        when {
            left is GalleryGridEntry.Header && right is GalleryGridEntry.Header -> {
                if (left.key != right.key || left.header.title != right.header.title) return false
            }
            left is GalleryGridEntry.Photo && right is GalleryGridEntry.Photo -> {
                if (left.item.canonicalPath != right.item.canonicalPath) return false
            }
            else -> return false
        }
    }
    return true
}

private fun sampleSize(width: Int, height: Int, target: Int): Int {
    val longest = max(width, height).coerceAtLeast(1)
    var sample = 1
    while (longest / (sample * 2) >= target && sample < 32) sample *= 2
    return sample
}

@Composable
internal fun GalleryBlitPhotoGrid(
    entries: List<GalleryGridEntry>,
    libraryEntries: List<GalleryGridEntry> = entries,
    dateTimeline: Boolean,
    gridScale: Float,
    cellMinPx: Int,
    selectionMode: Boolean,
    selectedPaths: Set<String>,
    mediaCache: MediaCacheRepository,
    zeroDecodeWhileScrolling: Boolean,
    scrollToTopToken: Int,
    onOpen: (GridExpandOrigin) -> Unit,
    onToggle: (String) -> Unit,
    onLongPress: (String) -> Unit,
    onDragSelect: (String) -> Unit,
    onPinchCancelSelection: () -> Unit,
    onPinch: (Float) -> Unit,
    onMultiTouch: (Boolean) -> Unit,
    onNearEnd: () -> Unit,
    onNeedMountThrough: (Int) -> Unit = {},
    onScrollEnd: () -> Unit,
    onFirstVisibleWindowPainted: () -> Unit = {},
    restoreScrollOffset: Int = -1,
    restoreThumbs: Map<String, Bitmap> = emptyMap(),
    onParkVisibleWindow: (contentOffset: Int, firstVisibleIndex: Int, thumbs: Map<String, Bitmap>) -> Unit =
        { _, _, _ -> },
    modifier: Modifier = Modifier,
) {
    val viewRef = remember { arrayOfNulls<GalleryBlitGridView>(1) }
    val bridge = remember { BlitScrollBridge() }
    var scrollGeneration by remember { mutableIntStateOf(0) }
    var userScrolling by remember { mutableStateOf(false) }
    var inlinePreview by remember { mutableStateOf<GridVideoPreviewTarget?>(null) }
    LaunchedEffect(scrollGeneration, selectionMode) {
        inlinePreview = null
        if (userScrolling || selectionMode || scrollGeneration == 0) return@LaunchedEffect
        if (!holdGridVideoPreview(GRID_INLINE_VIDEO_IDLE_MS)) return@LaunchedEffect
        val targets = viewRef[0]?.localVideosOnScreen().orEmpty()
        for (target in targets) {
            if (!GalleryGridScrollGate.inlineVideoPreviewEnabled) break
            inlinePreview = target
            if (!holdGridVideoPreview(GRID_INLINE_VIDEO_PLAY_MS)) break
        }
        inlinePreview = null
    }
    DisposableEffect(Unit) {
        onDispose {
            if (GalleryGridExpandHost.view === viewRef[0]) GalleryGridExpandHost.view = null
            val view = viewRef[0]
            if (view != null) {
                onParkVisibleWindow(
                    view.currentContentOffset(),
                    view.currentFirstVisibleIndex(),
                    view.detachVisibleThumbs(),
                )
                view.release()
            }
        }
    }
    val background = MaterialTheme.colorScheme.background.toArgb()
    val placeholder = MaterialTheme.colorScheme.surfaceVariant.toArgb()
    val headerBackground = MaterialTheme.colorScheme.surfaceContainerLow.toArgb()
    val headerText = MaterialTheme.colorScheme.onSurface.toArgb()
    val selection = MaterialTheme.colorScheme.primary.toArgb()
    val localTint = MaterialTheme.colorScheme.onSurfaceVariant
    val cloudIcon = rememberBadgeIcon(Icons.Outlined.Cloud, OneDriveBlue)
    val syncedIcon = rememberBadgeIcon(Icons.Outlined.CloudDone, OneDriveBlue)
    val localIcon = rememberBadgeIcon(Icons.Outlined.Smartphone, localTint)
    val missingThumbIcon = rememberBadgeIcon(Icons.Outlined.HideImage, localTint)
    val density = androidx.compose.ui.platform.LocalDensity.current
    val gapPx = with(density) { 4.dp.roundToPx() }
    val padStart = with(density) { 8.dp.roundToPx() }
    val padEnd = with(density) {
        (8.dp + if (dateTimeline) GalleryFastScrollRailReservedWidth else 0.dp).roundToPx()
    }
    val padTop = with(density) { GalleryStickyTimelineBarHeight.roundToPx() }
    val headerHeight = with(density) { 44.dp.roundToPx() }
    val yearHeader = with(density) { 56.dp.roundToPx() }
    Box(
        modifier.pointerInput(Unit) {
            awaitEachGesture {
                val down = awaitFirstDown(
                    requireUnconsumed = false,
                    pass = PointerEventPass.Initial,
                )
                viewRef[0]?.haltCoast(down.uptimeMillis)
            }
        },
    ) {
        AndroidView(
            modifier = Modifier.fillMaxSize(),
            factory = { context ->
                GalleryBlitGridView(context, mediaCache).also { view ->
                    viewRef[0] = view
                    bridge.view = view
                    GalleryGridExpandHost.view = view
                    view.adoptThumbs(restoreThumbs)
                    if (restoreScrollOffset >= 0) view.requestScrollRestore(restoreScrollOffset)
                    view.onFirstIndex = { index -> bridge.firstIndex = index }
                    view.onEdges = { start, end ->
                        bridge.atStart = start
                        bridge.atEnd = end
                    }
                }
            },
            update = { view ->
                view.pageColor = background
                view.placeholderColor = placeholder
                view.headerBackground = headerBackground
                view.headerTextColor = headerText
                view.selectionColor = selection
                view.bindIcons(cloudIcon, syncedIcon, localIcon, missingThumbIcon)
                view.onOpenPath = onOpen
                view.onTogglePath = onToggle
                view.onLongPressPath = onLongPress
                view.onDragPath = onDragSelect
                view.onPinchCancelSelection = onPinchCancelSelection
                view.onPinch = onPinch
                view.onMultiTouch = onMultiTouch
                view.onScrollEnd = onScrollEnd
                view.onUserScrollActive = { active ->
                    userScrolling = active
                    scrollGeneration++
                    if (active) inlinePreview = null
                }
                view.onNearEnd = onNearEnd
                view.onNeedMountThrough = onNeedMountThrough
                view.onFirstVisibleWindowPainted = onFirstVisibleWindowPainted
                view.bindMetrics(
                    cellMin = cellMinPx,
                    gap = gapPx,
                    padStart = padStart,
                    padEnd = padEnd,
                    padTop = padTop,
                    padBottom = gapPx,
                    headerHeight = headerHeight,
                    yearHeaderHeight = yearHeader,
                    showTimeline = dateTimeline,
                )
                view.zeroDecodeWhileScrolling = zeroDecodeWhileScrolling
                view.bindSelection(selectionMode, selectedPaths)
                view.bindLibraryEntries(libraryEntries)
                view.bindEntries(entries)
            },
        )
        inlinePreview?.let { target ->
            GridInlineVideoPreview(target = target)
        }
        if (dateTimeline) {
            BlitGridChrome(
                bridge = bridge,
                entries = libraryEntries,
                gridScale = gridScale,
                modifier = Modifier.fillMaxSize(),
            )
        }
    }
    if (!bridge.acceptedInitialToken) {
        bridge.handledScrollToTop = scrollToTopToken
        bridge.acceptedInitialToken = true
    }
    androidx.compose.runtime.LaunchedEffect(scrollToTopToken) {
        if (scrollToTopToken > bridge.handledScrollToTop) {
            bridge.handledScrollToTop = scrollToTopToken
            viewRef[0]?.scrollToEntry(0)
        }
    }
}

@Composable
private fun rememberBadgeIcon(icon: ImageVector, tint: Color): Bitmap {
    val argb = tint.toArgb()
    return remember(icon, argb) { rasterizeBadgeIcon(icon, argb) }
}

/** Mesmo traço de [GalleryCloudBadge]: nuvem, nuvem com visto, ou celular. */
internal fun rasterizeBadgeIcon(icon: ImageVector, argb: Int): Bitmap {
    val sizePx = 128
    val bitmap = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(bitmap)
    canvas.scale(sizePx / icon.viewportWidth, sizePx / icon.viewportHeight)
    val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = argb }
    drawBadgeGroup(canvas, icon.root, paint)
    if (!bitmap.isMutable) return bitmap
    val frozen = bitmap.copy(Bitmap.Config.ARGB_8888, false) ?: return bitmap
    bitmap.recycle()
    return frozen
}

private fun drawBadgeGroup(canvas: Canvas, group: VectorGroup, paint: Paint) {
    canvas.save()
    canvas.translate(group.translationX + group.pivotX, group.translationY + group.pivotY)
    canvas.rotate(group.rotation)
    canvas.scale(group.scaleX, group.scaleY)
    canvas.translate(-group.pivotX, -group.pivotY)
    if (group.clipPathData.isNotEmpty()) {
        canvas.clipPath(group.clipPathData.toPath().asAndroidPath())
    }
    for (index in 0 until group.size) {
        when (val node = group[index]) {
            is VectorPath -> drawBadgePath(canvas, node, paint)
            is VectorGroup -> drawBadgeGroup(canvas, node, paint)
        }
    }
    canvas.restore()
}

private fun drawBadgePath(canvas: Canvas, path: VectorPath, paint: Paint) {
    if (path.pathData.isEmpty()) return
    val androidPath = path.pathData.toPath().asAndroidPath()
    androidPath.fillType = if (path.pathFillType == PathFillType.EvenOdd) {
        android.graphics.Path.FillType.EVEN_ODD
    } else {
        android.graphics.Path.FillType.WINDING
    }
    val base = paint.color
    if (path.fill != null && path.fillAlpha > 0f) {
        paint.style = Paint.Style.FILL
        paint.color = base
        paint.alpha = (path.fillAlpha * 255f).roundToInt().coerceIn(0, 255)
        canvas.drawPath(androidPath, paint)
    }
    if (path.stroke != null && path.strokeLineWidth > 0f && path.strokeAlpha > 0f) {
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = path.strokeLineWidth
        paint.strokeCap = when (path.strokeLineCap) {
            StrokeCap.Round -> Paint.Cap.ROUND
            StrokeCap.Square -> Paint.Cap.SQUARE
            else -> Paint.Cap.BUTT
        }
        paint.strokeJoin = when (path.strokeLineJoin) {
            StrokeJoin.Round -> Paint.Join.ROUND
            StrokeJoin.Bevel -> Paint.Join.BEVEL
            else -> Paint.Join.MITER
        }
        paint.strokeMiter = path.strokeLineMiter
        paint.color = base
        paint.alpha = (path.strokeAlpha * 255f).roundToInt().coerceIn(0, 255)
        canvas.drawPath(androidPath, paint)
    }
    paint.color = base
}

private fun badgeSignatureOf(item: GalleryDisplayItem, deviceLibraryOnly: Boolean): String {
    return item.cloudState.ordinal.toString() + '|' +
        item.oneDriveItemId + '|' +
        item.localUri + '|' +
        item.localMediaId + '|' +
        item.localReleasedForSpace + '|' +
        item.cachedOriginal?.path + '|' +
        deviceLibraryOnly
}

private class BlitScrollBridge {
    var firstIndex by mutableIntStateOf(0)
    var atStart by androidx.compose.runtime.mutableStateOf(true)
    var atEnd by androidx.compose.runtime.mutableStateOf(false)
    var handledScrollToTop: Int = -1
    var acceptedInitialToken: Boolean = false
    var view: GalleryBlitGridView? = null
}

@Composable
private fun BlitGridChrome(
    bridge: BlitScrollBridge,
    entries: List<GalleryGridEntry>,
    gridScale: Float,
    modifier: Modifier = Modifier,
) {
    val first = bridge.firstIndex
    val label = stickyLabelForGridIndex(entries, first, gridScale)
    val markers = remember(entries, gridScale) {
        buildGalleryFastScrollMarkers(entries, timelineGroupingForGridScale(gridScale))
    }
    val fraction = blitLibraryScrollFraction(
        firstIndex = first,
        libraryCount = entries.size,
        atStart = bridge.atStart,
        atEnd = bridge.atEnd,
    )
    Box(modifier) {
        GalleryStickyTimelineBar(
            title = label,
            modifier = Modifier.align(androidx.compose.ui.Alignment.TopCenter),
        )
        if (entries.size >= 6 && markers.isNotEmpty()) {
            GridFastScrollRail(
                gridState = null,
                itemCount = entries.size,
                lastIndex = entries.lastIndex,
                markers = markers,
                labelForScrollIndex = { index ->
                    labelForFastScrollGridPosition(entries, index, gridScale)
                },
                modifier = Modifier.align(androidx.compose.ui.Alignment.CenterEnd),
                externalFraction = fraction,
                onScrollToIndex = { index -> bridge.view?.scrollToEntry(index) },
            )
        }
    }
}

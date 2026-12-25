package com.onegallery.sync.ui.gallery

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.pager.PagerState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import com.onegallery.sync.OneGalleryApplication
import com.onegallery.sync.data.local.MediaKind
import com.onegallery.sync.sync.SyncCoordinator
import kotlin.math.abs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext

/** Miniatura da faixa, no tamanho compacto da galeria Samsung. */
internal val FilmstripThumbSize = 40.dp

/** A foto da vez fica um pouco maior que as vizinhas. */
internal val FilmstripSelectedSize = 50.dp

internal val FilmstripBarHeight = 62.dp

private val FilmstripGap = 4.dp

/** Miniaturas do álbum / local / lista atual (estilo faixa Samsung). */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun MediaDetailFilmstrip(
    items: List<GalleryDisplayItem>,
    pagerState: PagerState,
    onSelectPath: (String) -> Unit,
    syncCoordinator: SyncCoordinator,
    modifier: Modifier = Modifier,
) {
    if (items.size <= 1) return

    val density = LocalDensity.current
    val selectedPx = with(density) { FilmstripSelectedSize.roundToPx() }
    val estimatedViewportPx = with(density) {
        LocalConfiguration.current.screenWidthDp.dp.roundToPx()
    }
    val selectedIndex = pagerState.currentPage.coerceIn(0, items.lastIndex)
    val currentCanonicalPath = items[selectedIndex].canonicalPath
    val listState = rememberLazyListState(initialFirstVisibleItemIndex = selectedIndex)
    val thumbPx = remember { 120 }
    val context = LocalContext.current
    val thumbCache = remember(context) {
        (context.applicationContext as OneGalleryApplication).galleryThumbnailCache
    }

    var filmstripThumbNonce by remember { mutableIntStateOf(0) }
    var stripCentered by remember { mutableStateOf(false) }
    var viewportPx by remember { mutableIntStateOf(estimatedViewportPx) }

    LaunchedEffect(items, currentCanonicalPath) {
        val center = items.indexOfFirst { it.canonicalPath == currentCanonicalPath }
        if (center < 0) return@LaunchedEffect
        val from = (center - 24).coerceAtLeast(0)
        val to = (center + 24).coerceAtMost(items.lastIndex)
        withContext(Dispatchers.IO) {
            for (index in from..to) {
                val item = items[index]
                val isVideo = item.kind == MediaKind.VIDEO
                thumbCache.ensureThumbnailCached(
                    item.canonicalPath,
                    preferCloudFirst = item.localUri == null && item.oneDriveItemId != null,
                    cloudVideoAggressive = isVideo,
                    lightweightPrefetch = false,
                    localSourcesOnly = isVideo && item.localUri != null,
                )
            }
        }
        filmstripThumbNonce++
    }

    LaunchedEffect(items, viewportPx) {
        val index = pagerState.currentPage.coerceIn(0, items.lastIndex)
        snapshotFlow { listState.layoutInfo.viewportSize.width }.first { it > 0 }
        listState.scrollToItem(index)
        snapshotFlow { listState.layoutInfo.visibleItemsInfo.any { it.index == index } }.first { it }
        val width = listState.layoutInfo.viewportSize.width
        if (width != viewportPx) {
            viewportPx = width
            return@LaunchedEffect
        }
        listState.centerFilmstripItem(index, animate = false)
        listState.revealFilmstripEdgeItems(index, items.lastIndex)
        stripCentered = true
    }

    LaunchedEffect(stripCentered, items, pagerState) {
        if (!stripCentered) return@LaunchedEffect
        snapshotFlow {
            pagerState.currentPage to pagerState.currentPageOffsetFraction
        }.collect { (page, fraction) ->
            listState.followFilmstripPager(page, fraction, items.lastIndex)
        }
    }

    val sidePadding = with(density) { filmstripSidePaddingPx(viewportPx, selectedPx).toDp() }

    LazyRow(
        state = listState,
        modifier = modifier
            .zIndex(2f)
            .fillMaxWidth()
            .graphicsLayer { alpha = 1f }
            .background(
                Brush.verticalGradient(
                    colors = listOf(
                        Color.Transparent,
                        Color.Black.copy(alpha = 0.28f),
                        Color.Black.copy(alpha = 0.52f),
                    ),
                ),
            )
            .navigationBarsPadding()
            .height(FilmstripBarHeight),
        contentPadding = PaddingValues(horizontal = sidePadding, vertical = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(FilmstripGap),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        items(items, key = { it.canonicalPath }) { item ->
            val selected = item.canonicalPath == currentCanonicalPath
            val shape = RoundedCornerShape(4.dp)
            Box(
                modifier = Modifier
                    .size(if (selected) FilmstripSelectedSize else FilmstripThumbSize)
                    .clip(shape)
                    .clickable { onSelectPath(item.canonicalPath) },
            ) {
                GalleryThumbnailImage(
                    item = item,
                    contentDescription = item.displayName,
                    modifier = Modifier.fillMaxSize(),
                    contentScale = ContentScale.Crop,
                    style = GalleryThumbnailStyle.Filmstrip,
                    sizePx = thumbPx,
                    refreshNonce = filmstripThumbNonce,
                )
            }
        }
    }
}

/** Espaço nas pontas para a primeira e a última foto também ficarem no centro. */
internal fun filmstripSidePaddingPx(viewportPx: Int, itemPx: Int): Int {
    if (viewportPx <= itemPx || itemPx <= 0) return 0
    return (viewportPx - itemPx) / 2
}

/**
 * A faixa anda junto com o deslize da foto, como na galeria Samsung.
 * [fraction] positivo vai para a foto seguinte; negativo, para a anterior.
 */
internal suspend fun LazyListState.followFilmstripPager(
    page: Int,
    fraction: Float,
    lastIndex: Int,
) {
    val current = page.coerceIn(0, lastIndex)
    val neighbor = when {
        fraction > 0f -> (current + 1).takeIf { it <= lastIndex }
        fraction < 0f -> (current - 1).takeIf { it >= 0 }
        else -> null
    }
    if (layoutInfo.visibleItemsInfo.none { it.index == current }) {
        scrollToItem(current)
    }
    val currentItem = layoutInfo.visibleItemsInfo.firstOrNull { it.index == current } ?: return
    val currentCenter = currentItem.offset + currentItem.size / 2f
    val neighborCenter = neighbor?.let { index ->
        layoutInfo.visibleItemsInfo.firstOrNull { it.index == index }?.let { item ->
            item.offset + item.size / 2f
        }
    }
    val targetCenter = filmstripFollowCenter(currentCenter, neighborCenter, fraction)
    val viewportCenter = (layoutInfo.viewportStartOffset + layoutInfo.viewportEndOffset) / 2f
    val delta = targetCenter - viewportCenter
    if (abs(delta) < 1f) return
    scroll { scrollBy(delta) }
}

/** Centro da faixa entre a foto atual e a vizinha, na mesma fração do deslize. */
internal fun filmstripFollowCenter(
    currentCenter: Float,
    neighborCenter: Float?,
    fraction: Float,
): Float {
    if (neighborCenter == null || fraction == 0f) return currentCenter
    val progress = abs(fraction).coerceIn(0f, 1f)
    return currentCenter + (neighborCenter - currentCenter) * progress
}

/**
 * Com a foto do centro parada, a vizinha da ponta precisa ficar inteira na faixa.
 * Sem isso a última foto some quando a penúltima está aberta.
 */
internal suspend fun LazyListState.revealFilmstripEdgeItems(index: Int, lastIndex: Int) {
    revealFilmstripItem(index + 1, lastIndex, towardEnd = true)
    revealFilmstripItem(index - 1, lastIndex, towardEnd = false)
}

private suspend fun LazyListState.revealFilmstripItem(
    index: Int,
    lastIndex: Int,
    towardEnd: Boolean,
) {
    if (index !in 0..lastIndex) return
    if (layoutInfo.visibleItemsInfo.none { it.index == index }) {
        scrollToItem(if (towardEnd) (index - 1).coerceAtLeast(0) else index)
    }
    val item = layoutInfo.visibleItemsInfo.firstOrNull { it.index == index } ?: return
    val overflow = if (towardEnd) {
        item.offset + item.size - layoutInfo.viewportEndOffset
    } else {
        layoutInfo.viewportStartOffset - item.offset
    }
    if (overflow > 1) {
        scroll { scrollBy(if (towardEnd) overflow.toFloat() else -overflow.toFloat()) }
    }
}

/** Leva o item já medido até o centro da faixa. */
internal suspend fun LazyListState.centerFilmstripItem(index: Int, animate: Boolean) {
    if (layoutInfo.visibleItemsInfo.none { it.index == index }) {
        scrollToItem(index)
    }
    val item = layoutInfo.visibleItemsInfo.firstOrNull { it.index == index } ?: return
    val viewportCenter = (layoutInfo.viewportStartOffset + layoutInfo.viewportEndOffset) / 2f
    val itemCenter = item.offset + item.size / 2f
    val delta = itemCenter - viewportCenter
    if (abs(delta) < 1f) return
    if (animate) {
        animateScrollBy(delta)
    } else {
        scroll { scrollBy(delta) }
    }
}

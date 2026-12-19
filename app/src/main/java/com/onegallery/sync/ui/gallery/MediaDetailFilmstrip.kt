package com.onegallery.sync.ui.gallery

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext

private val FilmstripItemSize = 72.dp
private val FilmstripGap = 6.dp

/** Miniaturas do álbum / local / lista atual (estilo faixa Samsung). */
@Composable
fun MediaDetailFilmstrip(
    items: List<GalleryDisplayItem>,
    currentCanonicalPath: String?,
    onSelectPath: (String) -> Unit,
    syncCoordinator: SyncCoordinator,
    modifier: Modifier = Modifier,
) {
    if (items.size <= 1) return

    val density = LocalDensity.current
    val itemPx = with(density) { FilmstripItemSize.roundToPx() }
    val estimatedViewportPx = with(density) {
        LocalConfiguration.current.screenWidthDp.dp.roundToPx()
    }
    val selectedIndex = items.indexOfFirst { it.canonicalPath == currentCanonicalPath }
        .coerceAtLeast(0)
    val listState = rememberLazyListState(
        initialFirstVisibleItemIndex = selectedIndex,
        initialFirstVisibleItemScrollOffset = filmstripCenterScrollOffset(
            estimatedViewportPx,
            itemPx,
        ),
    )
    val thumbPx = remember { 144 }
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

    LaunchedEffect(currentCanonicalPath, items) {
        val index = items.indexOfFirst { it.canonicalPath == currentCanonicalPath }
        if (index < 0) return@LaunchedEffect
        val width = snapshotFlow { listState.layoutInfo.viewportSize.width }.first { it > 0 }
        viewportPx = width
        val measuredItem = listState.layoutInfo.visibleItemsInfo
            .firstOrNull { it.index == index }
            ?.size
            ?: itemPx
        val offset = filmstripCenterScrollOffset(width, measuredItem)
        if (!stripCentered) {
            listState.scrollToItem(index, offset)
            stripCentered = true
        } else {
            listState.animateScrollToItem(index, offset)
        }
    }

    val sidePadding = with(density) { filmstripSidePaddingPx(viewportPx, itemPx).toDp() }

    LazyRow(
        state = listState,
        modifier = modifier
            .zIndex(2f)
            .fillMaxWidth()
            .height(88.dp)
            .graphicsLayer { alpha = if (stripCentered) 1f else 0f }
            .background(Color.Black.copy(alpha = 0.92f)),
        contentPadding = PaddingValues(horizontal = sidePadding, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(FilmstripGap),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        items(items, key = { it.canonicalPath }) { item ->
            val selected = item.canonicalPath == currentCanonicalPath
            val shape = RoundedCornerShape(6.dp)
            Box(
                modifier = Modifier
                    .size(FilmstripItemSize)
                    .clip(shape)
                    .then(
                        if (selected) {
                            Modifier.border(2.dp, Color.White, shape)
                        } else {
                            Modifier.border(
                                1.dp,
                                MaterialTheme.colorScheme.outline.copy(alpha = 0.35f),
                                shape,
                            )
                        },
                    )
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

/** Offset negativo: o item aberto fica no centro, com as vizinhas dos dois lados. */
internal fun filmstripCenterScrollOffset(viewportPx: Int, itemPx: Int): Int {
    return -filmstripSidePaddingPx(viewportPx, itemPx)
}

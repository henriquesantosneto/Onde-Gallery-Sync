package com.onegallery.sync.ui.gallery

import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.PhotoAlbum
import androidx.compose.material.icons.outlined.Place
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.onegallery.sync.OneGalleryApplication
import com.onegallery.sync.data.local.MediaAlbum
import com.onegallery.sync.data.local.MediaKind
import com.onegallery.sync.debug.DebugCrashLog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlin.coroutines.coroutineContext

/**
 * Capa na grade de álbuns e de locais. Usa a miniatura do MediaStore,
 * a mesma da grade de Fotos. Só a escolha da foto fica salva.
 */
@Composable
fun AlbumGridCoverImage(
    album: MediaAlbum,
    isPlace: Boolean,
    fallbackCover: Any?,
    coverRevision: Long,
    resolveLiveCover: suspend (MediaAlbum) -> LiveAlbumCover,
    contentDescription: String,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val mediaCache = remember(context) {
        (context.applicationContext as OneGalleryApplication).mediaCacheRepository
    }
    val cached = AlbumCoverBitmapCache.get(album.bucketId)?.model as? Bitmap
    var coverBitmap by remember(album.bucketId, coverRevision, fallbackCover) {
        mutableStateOf(cached?.takeIf { !it.isRecycled })
    }
    var coverIsVideo by remember(album.bucketId, coverRevision) {
        mutableStateOf(AlbumCoverBitmapCache.get(album.bucketId)?.isVideo == true)
    }

    LaunchedEffect(album.bucketId, coverRevision, fallbackCover) {
        try {
            val hit = AlbumCoverBitmapCache.get(album.bucketId)
            val hitBitmap = hit?.model as? Bitmap
            if (hit != null && hitBitmap != null && !hitBitmap.isRecycled &&
                (coverRevision == 0L || hit.revision == coverRevision)
            ) {
                coverBitmap = hitBitmap
                coverIsVideo = hit.isVideo
                return@LaunchedEffect
            }
            var misses = 0
            while (coroutineContext.isActive) {
                while (GalleryGridScrollGate.isUserScrollingGrid) {
                    kotlinx.coroutines.delay(48)
                }
                val live = withContext(Dispatchers.IO) { resolveLiveCover(album) }
                val item = live.sourceItem
                if (item == null) {
                    kotlinx.coroutines.delay(240)
                    continue
                }
                val loaded = withContext(Dispatchers.IO) {
                    albumCoverMediaStoreBitmap(context, item, mediaCache, sizePx = 320)
                }
                if (loaded == null) {
                    misses++
                    if (misses >= 8) return@LaunchedEffect
                    kotlinx.coroutines.delay(240)
                    continue
                }
                AlbumCoverBitmapCache.put(
                    album.bucketId,
                    loaded,
                    item.kind == MediaKind.VIDEO,
                    item.canonicalPath,
                    coverRevision,
                )
                coverBitmap = loaded
                coverIsVideo = item.kind == MediaKind.VIDEO
                return@LaunchedEffect
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            DebugCrashLog.mark("capa ${album.bucketId} ${error.javaClass.simpleName}")
        }
    }

    val shown = coverBitmap?.takeIf { !it.isRecycled }
    Box(modifier = modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        if (shown != null) {
            Image(
                bitmap = shown.asImageBitmap(),
                contentDescription = contentDescription,
                modifier = Modifier
                    .fillMaxSize()
                    .galleryGridThumbnailLayer(GalleryThumbnailStyle.Grid),
                contentScale = ContentScale.Crop,
            )
        } else {
            Icon(
                imageVector = if (isPlace) Icons.Outlined.Place else Icons.Outlined.PhotoAlbum,
                contentDescription = null,
                modifier = Modifier.padding(32.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (coverIsVideo && shown != null) {
            Icon(
                imageVector = Icons.Outlined.PlayArrow,
                contentDescription = null,
                tint = Color.White,
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(6.dp)
                    .size(22.dp),
            )
        }
    }
}

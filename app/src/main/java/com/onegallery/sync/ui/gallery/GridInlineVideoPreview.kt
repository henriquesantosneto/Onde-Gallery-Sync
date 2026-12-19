package com.onegallery.sync.ui.gallery

import android.graphics.Matrix
import android.net.Uri
import android.view.TextureView
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.input.pointer.pointerInteropFilter
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.foundation.layout.offset
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.exoplayer.ExoPlayer
import kotlinx.coroutines.delay

/** A grade precisa ficar parada esse tempo antes do primeiro vídeo. */
internal const val GRID_INLINE_VIDEO_IDLE_MS = 2_000L

/** Cada vídeo local visível toca esse trecho, um de cada vez. */
internal const val GRID_INLINE_VIDEO_PLAY_MS = 5_000L

internal data class GridVideoPreviewTarget(
    val canonicalPath: String,
    val uri: Uri,
    val left: Int,
    val top: Int,
    val width: Int,
    val height: Int,
)

internal fun localVideosInPreviewOrder(items: List<GalleryDisplayItem>): List<String> {
    return items.mapNotNull { item ->
        if (item.playsInlineLocalVideo()) item.canonicalPath else null
    }
}

internal suspend fun holdGridVideoPreview(durationMs: Long): Boolean {
    var waited = 0L
    while (waited < durationMs) {
        val step = minOf(100L, durationMs - waited)
        delay(step)
        waited += step
        if (!GalleryGridScrollGate.inlineVideoPreviewEnabled) return false
    }
    return GalleryGridScrollGate.inlineVideoPreviewEnabled
}

@OptIn(ExperimentalComposeUiApi::class)
@Composable
internal fun GridInlineVideoPreview(
    target: GridVideoPreviewTarget,
    onFirstFrame: () -> Unit = {},
) {
    val context = LocalContext.current
    val player = remember(target.canonicalPath, target.uri) {
        ExoPlayer.Builder(context).build().apply {
            setMediaItem(MediaItem.fromUri(target.uri))
            volume = 0f
            videoScalingMode = C.VIDEO_SCALING_MODE_SCALE_TO_FIT_WITH_CROPPING
            repeatMode = Player.REPEAT_MODE_OFF
            playWhenReady = true
            prepare()
        }
    }
    var texture by remember(target.canonicalPath) { mutableStateOf<TextureView?>(null) }
    DisposableEffect(player) {
        val listener = object : Player.Listener {
            override fun onVideoSizeChanged(videoSize: VideoSize) {
                texture?.cropVideoToThumbSquare(videoSize.width, videoSize.height)
            }

            override fun onRenderedFirstFrame() {
                onFirstFrame()
            }
        }
        player.addListener(listener)
        onDispose {
            player.removeListener(listener)
            player.release()
        }
    }
    Box(
        modifier = Modifier
            .offset { IntOffset(target.left, target.top) }
            .layout { measurable, _ ->
                val widthPx = target.width.coerceAtLeast(1)
                val heightPx = target.height.coerceAtLeast(1)
                val placeable = measurable.measure(Constraints.fixed(widthPx, heightPx))
                layout(widthPx, heightPx) {
                    placeable.place(0, 0)
                }
            }
            .clipToBounds()
            .pointerInteropFilter { false },
    ) {
        AndroidView(
            factory = { viewContext ->
                TextureView(viewContext).also { texture = it }
            },
            update = { view ->
                texture = view
                player.setVideoTextureView(view)
                val size = player.videoSize
                view.cropVideoToThumbSquare(size.width, size.height)
            },
            modifier = Modifier
                .matchParentSize()
                .pointerInteropFilter { false },
        )
    }
}

/** Mesmo recorte central da miniatura: o vídeo preenche o quadrado, sem mudar o tamanho. */
internal fun inlineVideoCenterCropScale(
    viewWidth: Int,
    viewHeight: Int,
    videoWidth: Int,
    videoHeight: Int,
): Pair<Float, Float> {
    if (viewWidth <= 0 || viewHeight <= 0 || videoWidth <= 0 || videoHeight <= 0) {
        return 1f to 1f
    }
    val viewAspect = viewWidth.toFloat() / viewHeight.toFloat()
    val videoAspect = videoWidth.toFloat() / videoHeight.toFloat()
    return if (videoAspect > viewAspect) {
        (videoAspect / viewAspect) to 1f
    } else {
        1f to (viewAspect / videoAspect)
    }
}

private fun TextureView.cropVideoToThumbSquare(videoWidth: Int, videoHeight: Int) {
    if (width <= 0 || height <= 0) {
        if (isAttachedToWindow) post { cropVideoToThumbSquare(videoWidth, videoHeight) }
        return
    }
    val (scaleX, scaleY) = inlineVideoCenterCropScale(width, height, videoWidth, videoHeight)
    val matrix = Matrix()
    matrix.setScale(scaleX, scaleY, width / 2f, height / 2f)
    setTransform(matrix)
}

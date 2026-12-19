package com.onegallery.sync.ui.gallery

import android.graphics.Matrix
import android.net.Uri
import android.view.TextureView
import android.view.View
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
import kotlin.math.roundToInt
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
                texture?.inlineSurface()?.onVideoSize(videoSize)
            }

            override fun onRenderedFirstFrame() {
                texture?.inlineSurface()?.onFirstFrame()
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
                TextureView(viewContext).also { view ->
                    view.alpha = 0f
                    view.isOpaque = false
                    val surface = InlinePreviewSurface(view)
                    view.tag = surface
                    view.addOnLayoutChangeListener(surface.layoutListener)
                    texture = view
                }
            },
            update = { view ->
                texture = view
                val surface = view.inlineSurface() ?: InlinePreviewSurface(view).also {
                    view.tag = it
                    view.alpha = 0f
                    view.isOpaque = false
                    view.addOnLayoutChangeListener(it.layoutListener)
                }
                if (!surface.attached) {
                    player.setVideoTextureView(view)
                    surface.attached = true
                }
                val size = player.videoSize
                if (size.width > 0 && size.height > 0) {
                    surface.onVideoSize(size)
                } else {
                    surface.sync()
                }
            },
            modifier = Modifier
                .matchParentSize()
                .pointerInteropFilter { false },
        )
    }
}

/**
 * Tamanho em que o quadro aparece, já com rotação e proporção de pixel.
 * O recorte da grade usa esse tamanho, igual à miniatura.
 */
internal fun inlineVideoDisplaySize(
    videoWidth: Int,
    videoHeight: Int,
    unappliedRotationDegrees: Int,
    pixelWidthHeightRatio: Float,
): Pair<Int, Int> {
    if (videoWidth <= 0 || videoHeight <= 0) return 0 to 0
    val ratio = if (pixelWidthHeightRatio > 0f) pixelWidthHeightRatio else 1f
    var width = (videoWidth * ratio).roundToInt().coerceAtLeast(1)
    var height = videoHeight
    val rotation = ((unappliedRotationDegrees % 360) + 360) % 360
    if (rotation == 90 || rotation == 270) {
        val swapped = width
        width = height
        height = swapped
    }
    return width to height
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

private fun TextureView.inlineSurface(): InlinePreviewSurface? = tag as? InlinePreviewSurface

/**
 * O TextureView estica o vídeo até o quadrado. O recorte só entra depois que o
 * tamanho do vídeo e da célula existem. Até lá a miniatura continua visível.
 */
private class InlinePreviewSurface(
    private val view: TextureView,
) {
    var attached: Boolean = false
    private var displayWidth: Int = 0
    private var displayHeight: Int = 0
    private var firstFrame: Boolean = false
    private var revealed: Boolean = false
    private var revealPosted: Boolean = false

    val layoutListener = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
        sync()
    }

    fun onVideoSize(videoSize: VideoSize) {
        val (width, height) = inlineVideoDisplaySize(
            videoWidth = videoSize.width,
            videoHeight = videoSize.height,
            unappliedRotationDegrees = videoSize.unappliedRotationDegrees,
            pixelWidthHeightRatio = videoSize.pixelWidthHeightRatio,
        )
        displayWidth = width
        displayHeight = height
        sync()
    }

    fun onFirstFrame() {
        firstFrame = true
        sync()
    }

    fun sync() {
        if (displayWidth <= 0 || displayHeight <= 0) return
        if (view.width <= 0 || view.height <= 0) return
        view.cropVideoToThumbSquare(displayWidth, displayHeight)
        maybeReveal()
    }

    private fun maybeReveal() {
        if (revealed || revealPosted || !firstFrame) return
        if (displayWidth <= 0 || displayHeight <= 0) return
        if (view.width <= 0 || view.height <= 0) return
        revealPosted = true
        view.postOnAnimation {
            revealPosted = false
            if (revealed || !firstFrame) return@postOnAnimation
            if (displayWidth <= 0 || view.width <= 0 || view.height <= 0) return@postOnAnimation
            view.cropVideoToThumbSquare(displayWidth, displayHeight)
            view.alpha = 1f
            revealed = true
            view.postOnAnimation {
                if (revealed && displayWidth > 0 && view.width > 0 && view.height > 0) {
                    view.cropVideoToThumbSquare(displayWidth, displayHeight)
                }
            }
        }
    }
}

private fun TextureView.cropVideoToThumbSquare(videoWidth: Int, videoHeight: Int) {
    if (width <= 0 || height <= 0 || videoWidth <= 0 || videoHeight <= 0) return
    val (scaleX, scaleY) = inlineVideoCenterCropScale(width, height, videoWidth, videoHeight)
    val matrix = Matrix()
    matrix.setScale(scaleX, scaleY, width / 2f, height / 2f)
    setTransform(matrix)
}

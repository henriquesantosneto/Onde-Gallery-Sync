package com.onegallery.sync.ui.gallery

import android.graphics.Bitmap
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.view.View
import android.view.animation.PathInterpolator
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.viewinterop.AndroidView
import kotlin.math.min
import kotlin.math.roundToInt

private const val GRID_EXPAND_MS = 320

/**
 * O quadrado visível cresce até o lugar da foto aberta, e no fechamento volta ao quadrado.
 * A grade continua atrás no primeiro quadro, sem tela preta antes do movimento.
 */
@Composable
internal fun GridCellExpandOverlay(
    origin: GridExpandOrigin,
    revealContent: Boolean,
    onFinished: () -> Unit,
    modifier: Modifier = Modifier,
    closing: Boolean = false,
) {
    val bitmap = origin.bitmap
    if (bitmap == null || bitmap.isRecycled || origin.width <= 0 || origin.height <= 0) {
        LaunchedEffect(origin.canonicalPath, closing) { onFinished() }
        return
    }
    AndroidView(
        modifier = modifier.fillMaxSize(),
        factory = { context -> CellExpandView(context) },
        update = { view ->
            view.bitmap = bitmap
            view.originLeft = origin.left.toFloat()
            view.originTop = origin.top.toFloat()
            view.originRight = (origin.left + origin.width).toFloat()
            view.originBottom = (origin.top + origin.height).toFloat()
            view.onAnimationEnd = onFinished
            view.play(origin.canonicalPath, closing)
        },
    )
}

/**
 * A miniatura da grade é bitmap de hardware. O Canvas do Compose não desenha
 * esse tipo e a tela abria preta. A view do Android desenha os dois.
 */
@Composable
internal fun OpeningBitmapPreview(
    bitmap: Bitmap,
    modifier: Modifier = Modifier,
) {
    if (bitmap.isRecycled) return
    if (bitmap.config != Bitmap.Config.HARDWARE) {
        Image(
            bitmap = bitmap.asImageBitmap(),
            contentDescription = null,
            contentScale = ContentScale.Fit,
            modifier = modifier,
        )
        return
    }
    AndroidView(
        modifier = modifier,
        factory = { context -> FitBitmapView(context) },
        update = { view ->
            view.bitmap = bitmap
            view.invalidate()
        },
    )
}

private class CellExpandView(context: android.content.Context) : View(context) {
    var bitmap: Bitmap? = null
    var fraction: Float = 0f
    var originLeft: Float = 0f
    var originTop: Float = 0f
    var originRight: Float = 0f
    var originBottom: Float = 0f
    var onAnimationEnd: (() -> Unit)? = null
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val dst = RectF()
    private val src = Rect()
    private val easing = PathInterpolator(0.4f, 0f, 0.2f, 1f)
    private var playingKey: String? = null
    private var closing: Boolean = false
    private var startNs: Long = 0L
    private var running: Boolean = false
    private var ended: Boolean = false

    fun play(path: String, closing: Boolean) {
        val key = "$path:$closing"
        if (playingKey == key) return
        playingKey = key
        this.closing = closing
        fraction = if (closing) 1f else 0f
        startNs = 0L
        running = true
        ended = false
        postInvalidateOnAnimation()
    }

    override fun onDraw(canvas: android.graphics.Canvas) {
        if (running) {
            val now = System.nanoTime()
            if (startNs == 0L) startNs = now
            val raw = ((now - startNs) / 1_000_000f / GRID_EXPAND_MS).coerceIn(0f, 1f)
            val eased = easing.getInterpolation(raw)
            fraction = if (closing) 1f - eased else eased
            if (raw < 1f) {
                postInvalidateOnAnimation()
            } else if (!ended) {
                ended = true
                running = false
                post { onAnimationEnd?.invoke() }
            }
        }
        val bmp = bitmap
        val widthPx = width.toFloat()
        val heightPx = height.toFloat()
        val veil = (fraction.coerceIn(0f, 1f) * 255f).roundToInt()
        canvas.drawARGB(veil, 0, 0, 0)
        if (bmp == null || bmp.isRecycled || widthPx <= 0f || heightPx <= 0f) return
        val t = fraction.coerceIn(0f, 1f)
        val fitted = fittedExpandRect(
            contentWidth = bmp.width.toFloat(),
            contentHeight = bmp.height.toFloat(),
            boundsWidth = widthPx,
            boundsHeight = heightPx,
        )
        dst.set(
            originLeft + (fitted.left - originLeft) * t,
            originTop + (fitted.top - originTop) * t,
            originRight + (fitted.right - originRight) * t,
            originBottom + (fitted.bottom - originBottom) * t,
        )
        val (offset, size) = centerCropSourceOffsetSize(
            contentWidth = bmp.width,
            contentHeight = bmp.height,
            dstWidth = (originRight - originLeft).roundToInt().coerceAtLeast(1),
            dstHeight = (originBottom - originTop).roundToInt().coerceAtLeast(1),
        )
        val srcLeft = offset.x + (0 - offset.x) * t
        val srcTop = offset.y + (0 - offset.y) * t
        val srcRight = offset.x + size.width + (bmp.width - (offset.x + size.width)) * t
        val srcBottom = offset.y + size.height + (bmp.height - (offset.y + size.height)) * t
        src.set(
            srcLeft.roundToInt().coerceIn(0, bmp.width - 1),
            srcTop.roundToInt().coerceIn(0, bmp.height - 1),
            srcRight.roundToInt().coerceIn(1, bmp.width),
            srcBottom.roundToInt().coerceIn(1, bmp.height),
        )
        canvas.drawBitmap(bmp, src, dst, paint)
    }
}

private class FitBitmapView(context: android.content.Context) : View(context) {
    var bitmap: Bitmap? = null
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val dst = RectF()

    override fun onDraw(canvas: android.graphics.Canvas) {
        val bmp = bitmap ?: return
        if (bmp.isRecycled || width <= 0 || height <= 0 || bmp.width <= 0 || bmp.height <= 0) return
        val scale = min(width.toFloat() / bmp.width.toFloat(), height.toFloat() / bmp.height.toFloat())
        val drawnWidth = bmp.width * scale
        val drawnHeight = bmp.height * scale
        val left = (width - drawnWidth) / 2f
        val top = (height - drawnHeight) / 2f
        dst.set(left, top, left + drawnWidth, top + drawnHeight)
        canvas.drawBitmap(bmp, null, dst, paint)
    }
}

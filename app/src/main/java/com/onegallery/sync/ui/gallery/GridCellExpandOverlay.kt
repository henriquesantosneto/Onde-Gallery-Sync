package com.onegallery.sync.ui.gallery

import android.graphics.Bitmap
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.view.View
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.viewinterop.AndroidView
import kotlin.math.min
import kotlin.math.roundToInt

private const val GRID_EXPAND_MS = 120

/**
 * O quadrado visível cresce até o lugar da foto aberta.
 * A grade continua atrás no primeiro quadro, sem tela preta antes do movimento.
 */
@Composable
internal fun GridCellExpandOverlay(
    origin: GridExpandOrigin,
    revealContent: Boolean,
    onFinished: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val bitmap = origin.bitmap
    if (bitmap == null || bitmap.isRecycled || origin.width <= 0 || origin.height <= 0) {
        LaunchedEffect(origin.canonicalPath) { onFinished() }
        return
    }
    val motion = remember(origin.canonicalPath) { Animatable(0f) }
    LaunchedEffect(origin.canonicalPath) {
        motion.snapTo(0f)
        motion.animateTo(
            1f,
            tween(durationMillis = GRID_EXPAND_MS, easing = FastOutSlowInEasing),
        )
    }
    val progress = motion.value
    LaunchedEffect(progress, revealContent) {
        if (progress >= 1f && revealContent) {
            withFrameNanos { }
            onFinished()
        }
    }
    AndroidView(
        modifier = modifier.fillMaxSize(),
        factory = { context -> CellExpandView(context) },
        update = { view ->
            view.bitmap = bitmap
            view.fraction = progress
            view.originLeft = origin.left.toFloat()
            view.originTop = origin.top.toFloat()
            view.originRight = (origin.left + origin.width).toFloat()
            view.originBottom = (origin.top + origin.height).toFloat()
            view.invalidate()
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
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val dst = RectF()
    private val src = Rect()

    override fun onDraw(canvas: android.graphics.Canvas) {
        val bmp = bitmap
        val widthPx = width.toFloat()
        val heightPx = height.toFloat()
        val veil = (fraction.coerceIn(0f, 1f) * 140f).roundToInt()
        canvas.drawARGB(veil, 0, 0, 0)
        if (bmp == null || bmp.isRecycled || widthPx <= 0f || heightPx <= 0f) return
        val left = originLeft + (0f - originLeft) * fraction
        val top = originTop + (0f - originTop) * fraction
        val right = originRight + (widthPx - originRight) * fraction
        val bottom = originBottom + (heightPx - originBottom) * fraction
        dst.set(left, top, right, bottom)
        val (offset, size) = centerCropSourceOffsetSize(
            contentWidth = bmp.width,
            contentHeight = bmp.height,
            dstWidth = dst.width().roundToInt().coerceAtLeast(1),
            dstHeight = dst.height().roundToInt().coerceAtLeast(1),
        )
        src.set(offset.x, offset.y, offset.x + size.width, offset.y + size.height)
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

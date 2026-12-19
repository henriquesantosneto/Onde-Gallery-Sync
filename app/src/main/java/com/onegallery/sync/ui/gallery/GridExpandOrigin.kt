package com.onegallery.sync.ui.gallery

import android.graphics.Bitmap
import com.onegallery.sync.data.local.MediaKind
import kotlin.math.roundToInt

/** Quadrado da grade no instante do toque, já em coordenadas da janela. */
data class GridExpandOrigin(
    val canonicalPath: String,
    val kind: MediaKind,
    val left: Int,
    val top: Int,
    val width: Int,
    val height: Int,
    val bitmap: Bitmap?,
    /** Falso quando o bitmap ainda é o da grade e não pode ser reciclado aqui. */
    val ownsBitmap: Boolean = true,
)

/** Segura a miniatura da grade enquanto a foto abre, sem copiar o bitmap no toque. */
internal object GridOpenBitmapPin {
    private val counts = HashMap<Bitmap, Int>()
    private val retired = HashSet<Bitmap>()

    @Synchronized
    fun pin(bitmap: Bitmap) {
        counts[bitmap] = (counts[bitmap] ?: 0) + 1
    }

    @Synchronized
    fun isPinned(bitmap: Bitmap): Boolean = (counts[bitmap] ?: 0) > 0

    /** A grade tirou o bitmap da sessão. Recicla só quando a abertura soltar. */
    @Synchronized
    fun retire(bitmap: Bitmap) {
        if (isPinned(bitmap)) {
            retired.add(bitmap)
        } else if (!bitmap.isRecycled) {
            bitmap.recycle()
        }
    }

    @Synchronized
    fun release(bitmap: Bitmap) {
        val next = (counts[bitmap] ?: 1) - 1
        if (next > 0) {
            counts[bitmap] = next
            return
        }
        counts.remove(bitmap)
        if (retired.remove(bitmap) && !bitmap.isRecycled) {
            bitmap.recycle()
        }
    }
}

/** A grade aberta responde onde está o quadrado da foto, para abrir e fechar animando. */
internal object GalleryGridExpandHost {
    var view: GalleryBlitGridView? = null

    fun originForVisiblePath(path: String): GridExpandOrigin? =
        view?.visibleExpandOrigin(path)
}

internal fun releaseGridExpandBitmap(origin: GridExpandOrigin?) {
    val bitmap = origin?.bitmap ?: return
    if (bitmap.isRecycled) return
    if (origin.ownsBitmap) {
        bitmap.recycle()
    } else {
        GridOpenBitmapPin.release(bitmap)
    }
}

internal data class ExpandRect(
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float,
) {
    val width: Float get() = right - left
    val height: Float get() = bottom - top
}

/** Mesmo recorte da grade: a célula cresce até preencher a tela. */
internal fun fullscreenExpandEnd(boundsWidth: Float, boundsHeight: Float): ExpandRect {
    return ExpandRect(0f, 0f, boundsWidth.coerceAtLeast(0f), boundsHeight.coerceAtLeast(0f))
}

/** Recorte central igual ao [GalleryBlitGridView.centerCrop]. */
internal fun centerCropSourceOffsetSize(
    contentWidth: Int,
    contentHeight: Int,
    dstWidth: Int,
    dstHeight: Int,
): Pair<androidx.compose.ui.unit.IntOffset, androidx.compose.ui.unit.IntSize> {
    if (contentWidth <= 0 || contentHeight <= 0 || dstWidth <= 0 || dstHeight <= 0) {
        return androidx.compose.ui.unit.IntOffset.Zero to androidx.compose.ui.unit.IntSize(
            contentWidth.coerceAtLeast(1),
            contentHeight.coerceAtLeast(1),
        )
    }
    val scale = maxOf(
        dstWidth.toFloat() / contentWidth.toFloat(),
        dstHeight.toFloat() / contentHeight.toFloat(),
    )
    val srcW = (dstWidth / scale).toDouble().roundToInt().coerceIn(1, contentWidth)
    val srcH = (dstHeight / scale).toDouble().roundToInt().coerceIn(1, contentHeight)
    val left = ((contentWidth - srcW) / 2).coerceAtLeast(0)
    val top = ((contentHeight - srcH) / 2).coerceAtLeast(0)
    return androidx.compose.ui.unit.IntOffset(left, top) to androidx.compose.ui.unit.IntSize(srcW, srcH)
}

/** Retângulo em que a foto cabe inteira, centrada (legado / testes). */
internal fun fittedExpandRect(
    contentWidth: Float,
    contentHeight: Float,
    boundsWidth: Float,
    boundsHeight: Float,
): ExpandRect {
    if (contentWidth <= 0f || contentHeight <= 0f || boundsWidth <= 0f || boundsHeight <= 0f) {
        return ExpandRect(0f, 0f, boundsWidth.coerceAtLeast(0f), boundsHeight.coerceAtLeast(0f))
    }
    val scale = minOf(boundsWidth / contentWidth, boundsHeight / contentHeight)
    val width = contentWidth * scale
    val height = contentHeight * scale
    val left = (boundsWidth - width) / 2f
    val top = (boundsHeight - height) / 2f
    return ExpandRect(left, top, left + width, top + height)
}

internal fun lerpExpandRect(start: ExpandRect, end: ExpandRect, fraction: Float): ExpandRect {
    val t = fraction.coerceIn(0f, 1f)
    return ExpandRect(
        left = start.left + (end.left - start.left) * t,
        top = start.top + (end.top - start.top) * t,
        right = start.right + (end.right - start.right) * t,
        bottom = start.bottom + (end.bottom - start.bottom) * t,
    )
}

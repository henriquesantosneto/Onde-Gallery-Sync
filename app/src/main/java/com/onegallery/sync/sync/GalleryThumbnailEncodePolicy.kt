package com.onegallery.sync.sync

/** Política de tamanho ao gravar JPEG de miniatura no disco. */
object GalleryThumbnailEncodePolicy {
    const val GRID_MAX_SIDE_PX = 512
    const val GRID_JPEG_QUALITY = 80
    const val FULL_MAX_SIDE_PX = 1280
}

/** Amostra para caber a miniatura da grade em 512 px. */
internal object CloudThumbnailSample {
    fun forSide(width: Int, height: Int, target: Int = GalleryThumbnailEncodePolicy.GRID_MAX_SIDE_PX): Int {
        val longest = maxOf(width, height).coerceAtLeast(1)
        var sample = 1
        while (longest / (sample * 2) >= target && sample < 32) sample *= 2
        return sample
    }
}

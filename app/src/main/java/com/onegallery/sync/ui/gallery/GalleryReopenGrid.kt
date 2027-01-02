package com.onegallery.sync.ui.gallery

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import com.onegallery.sync.data.local.MediaKind

/**
 * Na reabertura, a lista do spill e as miniaturas da janela visível ficam prontas
 * antes da grade aparecer. Bitmaps não vão para o disco. A rolagem recomeça no topo.
 */
internal class GalleryReopenGrid {
    @Volatile
    private var hold: GalleryGridEntriesHold? = null

    @Volatile
    private var thumbs: Map<String, Bitmap> = emptyMap()

    fun prepare(context: Context, entry: GalleryProcessCatalogCache.Entry?, preferences: GalleryPreferences) {
        clear()
        if (entry == null || !entry.isRestorable()) return
        if (!GalleryLibrarySession.sessionThumbsStillOnDisk(entry.visibleItems)) return
        val sort = preferences.sortOrder
        val grouping = timelineGroupingForGridScale(preferences.galleryGridZoom)
        val sorted = entry.visibleItems.sortedBy(sort)
        val entries = buildGalleryGridEntries(
            items = sorted,
            sortOrder = sort,
            grouping = grouping,
            itemsAlreadySortedForTimeline = isDateTimelineSort(sort),
        )
        hold = GalleryGridEntriesHold(
            scopeKey = "photos",
            sort = sort,
            grouping = grouping,
            dateTimeline = isDateTimelineSort(sort),
            entries = entries,
        )
        thumbs = decodeVisibleWindow(context, sorted)
    }

    fun entriesHold(): GalleryGridEntriesHold? = hold

    fun takeThumbs(): Map<String, Bitmap> {
        val taken = thumbs
        thumbs = emptyMap()
        return taken
    }

    fun clear() {
        hold = null
        recycleParkedGridThumbs(thumbs)
        thumbs = emptyMap()
    }

    private fun decodeVisibleWindow(
        context: Context,
        items: List<GalleryDisplayItem>,
    ): Map<String, Bitmap> {
        val metrics = context.resources.displayMetrics
        val cell = (120f * metrics.density).toInt().coerceAtLeast(1)
        val columns = (metrics.widthPixels / cell).coerceAtLeast(2)
        val rows = (metrics.heightPixels / cell).coerceAtLeast(3)
        val limit = (columns * rows).coerceAtMost(items.size)
        val target = blitThumbTargetPx(cell)
        val decoded = LinkedHashMap<String, Bitmap>(limit)
        for (index in 0 until limit) {
            val item = items[index]
            val bitmap = decodeItem(context, item, target) ?: continue
            decoded[item.canonicalPath] = bitmap
        }
        return decoded
    }

    private fun decodeItem(context: Context, item: GalleryDisplayItem, target: Int): Bitmap? {
        val file = item.cachedPlaceholderThumb?.takeIf { it.isFile && it.length() > 0L }
        val fromFile = file?.let { decodeFile(it.absolutePath, target) }
        if (fromFile != null) return fromFile
        val uri = item.localUri ?: return null
        if (!item.canBrowseFromMediaStore()) return null
        val system = GalleryThumbnailModels.loadGridSystemThumbnail(
            context = context,
            uri = uri,
            localMediaId = item.localMediaId,
            kind = item.kind,
            sizePx = target,
        ) ?: return null
        return asBlitGridBitmap(system)
    }

    private fun decodeFile(path: String, target: Int): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(path, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        val longest = maxOf(bounds.outWidth, bounds.outHeight)
        while (longest / (sample * 2) >= target && sample < 32) sample *= 2
        val decoded = BitmapFactory.decodeFile(
            path,
            BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = blitGridBitmapConfig()
            },
        ) ?: return null
        return asBlitGridBitmap(decoded)
    }
}

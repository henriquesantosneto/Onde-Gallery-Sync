package com.onegallery.sync.ui.gallery

import java.time.LocalDateTime
import java.time.ZoneOffset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class FilenameCaptureDateTest {

    private val zone = ZoneOffset.UTC

    @Test
    fun readsCommonCameraAndChatNames() {
        assertEquals(epoch(2024, 12, 19, 14, 30, 22), FilenameCaptureDate.epochSeconds("IMG_20241219_143022.jpg", zone))
        assertEquals(epoch(2024, 12, 19, 14, 30, 22), FilenameCaptureDate.epochSeconds("VID_20241219_143022.mp4", zone))
        assertEquals(epoch(2024, 12, 19, 14, 30, 22), FilenameCaptureDate.epochSeconds("PXL_20241219_143022123.jpg", zone))
        assertEquals(epoch(2024, 12, 19, 0, 0, 0), FilenameCaptureDate.epochSeconds("IMG-20241219-WA0001.jpg", zone))
        assertEquals(epoch(2024, 12, 19, 14, 30, 22), FilenameCaptureDate.epochSeconds("Screenshot_2024-12-19-14-30-22.png", zone))
    }

    @Test
    fun ignoresNamesWithoutARealDate() {
        assertNull(FilenameCaptureDate.epochSeconds("foto-ferias.jpg", zone))
        assertNull(FilenameCaptureDate.epochSeconds("IMG_20241340_143022.jpg", zone))
    }

    @Test
    fun captureDateWinsOverFilenameAndModifiedDate() {
        val capture = epoch(2020, 1, 2, 3, 4, 5)
        val modified = epoch(2026, 6, 7, 8, 9, 10)
        assertEquals(
            capture,
            gallerySortTimestamp(
                capturedAtSeconds = capture,
                displayName = "IMG_20241219_143022.jpg",
                remoteModifiedAt = modified,
                localModifiedAt = modified,
            ),
        )
    }

    @Test
    fun filenameDateWinsOverModifiedDate() {
        val modified = epoch(2026, 6, 7, 8, 9, 10)
        assertEquals(
            epoch(2024, 12, 19, 14, 30, 22),
            gallerySortTimestamp(
                capturedAtSeconds = null,
                displayName = "IMG_20241219_143022.jpg",
                remoteModifiedAt = modified,
                localModifiedAt = modified,
            ),
        )
    }

    private fun epoch(
        year: Int,
        month: Int,
        day: Int,
        hour: Int,
        minute: Int,
        second: Int,
    ): Long = LocalDateTime.of(year, month, day, hour, minute, second).toEpochSecond(ZoneOffset.UTC)
}

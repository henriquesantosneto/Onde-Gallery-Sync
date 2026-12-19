package com.onegallery.sync.ui.gallery

import java.time.DateTimeException
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId

/**
 * Data que já vem no nome do arquivo, no mesmo eixo da data de captura.
 * Entra na ordenação só quando a captura (EXIF / DATE_TAKEN) não existe.
 */
object FilenameCaptureDate {
    private val separatedDateTime = Regex(
        """(?<!\d)((?:19|20)\d{2})-(\d{2})-(\d{2})[ T_-](\d{2})[.:_-](\d{2})[.:_-](\d{2})(?!\d)""",
    )
    private val compactDateTime = Regex(
        """(?<!\d)((?:19|20)\d{2})(\d{2})(\d{2})[_-]?(\d{2})(\d{2})(\d{2})(?:\d{1,3})?(?!\d)""",
    )
    private val separatedDate = Regex(
        """(?<!\d)((?:19|20)\d{2})-(\d{2})-(\d{2})(?!\d)""",
    )
    private val compactDate = Regex(
        """(?<!\d)((?:19|20)\d{2})(\d{2})(\d{2})(?!\d)""",
    )

    fun epochSeconds(
        displayName: String,
        zone: ZoneId = ZoneId.systemDefault(),
    ): Long? {
        val name = displayName.substringBeforeLast('.').ifBlank { displayName }
        parse(separatedDateTime, name, withTime = true, zone)?.let { return it }
        parse(compactDateTime, name, withTime = true, zone)?.let { return it }
        parse(separatedDate, name, withTime = false, zone)?.let { return it }
        return parse(compactDate, name, withTime = false, zone)
    }

    private fun parse(
        pattern: Regex,
        name: String,
        withTime: Boolean,
        zone: ZoneId,
    ): Long? {
        val match = pattern.find(name) ?: return null
        val year = match.groupValues[1].toInt()
        val month = match.groupValues[2].toInt()
        val day = match.groupValues[3].toInt()
        val date = try {
            LocalDate.of(year, month, day)
        } catch (_: DateTimeException) {
            return null
        }
        val time = if (withTime) {
            val hour = match.groupValues[4].toInt()
            val minute = match.groupValues[5].toInt()
            val second = match.groupValues[6].toInt()
            try {
                LocalTime.of(hour, minute, second)
            } catch (_: DateTimeException) {
                return null
            }
        } else {
            LocalTime.MIDNIGHT
        }
        return LocalDateTime.of(date, time).atZone(zone).toEpochSecond()
    }
}

/** Captura, depois a data do nome, depois a modificação. */
internal fun gallerySortTimestamp(
    capturedAtSeconds: Long?,
    displayName: String,
    remoteModifiedAt: Long?,
    localModifiedAt: Long?,
): Long {
    capturedAtSeconds?.takeIf { it > 0L }?.let { return it }
    FilenameCaptureDate.epochSeconds(displayName)?.let { return it }
    remoteModifiedAt?.takeIf { it > 0L }?.let { return it }
    localModifiedAt?.takeIf { it > 0L }?.let { return it }
    return 0L
}

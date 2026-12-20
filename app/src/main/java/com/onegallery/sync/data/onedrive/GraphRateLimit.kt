package com.onegallery.sync.data.onedrive

import retrofit2.HttpException

/** HTTP 429 do OneDrive: esperar o Retry-After e tentar de novo, sem mostrar o código cru. */
object GraphRateLimit {
    const val MESSAGE = "O OneDrive pediu para esperar antes de continuar."
    const val MAX_ATTEMPTS = 3
    const val MAX_WAIT_SECONDS = 20

    fun waitSeconds(retryAfterHeader: String?, attempt: Int): Int {
        val requested = retryAfterHeader?.trim()?.toIntOrNull()?.takeIf { it > 0 }
        val fallback = (1 shl attempt.coerceIn(0, 4)).coerceAtMost(MAX_WAIT_SECONDS)
        return (requested ?: fallback).coerceIn(1, MAX_WAIT_SECONDS)
    }

    fun isRateLimit(error: Throwable): Boolean {
        if (error is HttpException && error.code() == 429) return true
        return isRateLimitMessage(error.message)
    }

    fun isRateLimitMessage(message: String?): Boolean {
        val text = message.orEmpty()
        if (text.isBlank()) return false
        return text == MESSAGE || text.contains("HTTP 429")
    }

    fun friendlyError(error: Throwable): Throwable {
        if (!isRateLimit(error) || error.message == MESSAGE) return error
        return IllegalStateException(MESSAGE, error)
    }
}

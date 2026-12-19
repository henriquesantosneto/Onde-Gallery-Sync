package com.onegallery.sync.data.dropbox

/** Lê o JSON de erro do Dropbox e devolve texto para a tela, sem o corpo cru. */
object DropboxApiError {
    const val RATE_LIMIT_MESSAGE = "O Dropbox pediu para esperar antes de gravar de novo."

    private val tagPattern = Regex(""""\.tag"\s*:\s*"([^"]+)"""")
    private val retryPattern = Regex(""""retry_after"\s*:\s*(\d+)""")

    data class Parsed(
        val tag: String?,
        val retryAfterSeconds: Int?,
        val rateLimited: Boolean,
        val userMessage: String,
    )

    fun parse(code: Int, text: String): Parsed {
        val tags = tagPattern.findAll(text).map { it.groupValues[1] }.toList()
        val tag = tags.lastOrNull { it != "error" } ?: tags.lastOrNull()
        val retryAfter = retryPattern.find(text)?.groupValues?.get(1)?.toIntOrNull()?.takeIf { it > 0 }
        val rateLimited = code == 429 ||
            tag == "too_many_write_operations" ||
            tag == "too_many_requests" ||
            text.contains("too_many_write_operations") ||
            text.contains("too_many_requests")
        val userMessage = when {
            rateLimited -> RATE_LIMIT_MESSAGE
            text.isBlank() -> "Dropbox respondeu $code."
            tag == "insufficient_space" -> "O Dropbox está sem espaço para este arquivo."
            tag == "missing_scope" -> "O Dropbox não liberou a permissão necessária. Saia da conta e entre de novo."
            else -> "O Dropbox recusou esta operação ($code)."
        }
        return Parsed(
            tag = tag,
            retryAfterSeconds = retryAfter,
            rateLimited = rateLimited,
            userMessage = userMessage,
        )
    }

    fun isRateLimitMessage(message: String?): Boolean {
        val text = message.orEmpty()
        if (text.isBlank()) return false
        return text == RATE_LIMIT_MESSAGE ||
            text.contains("too_many_write_operations") ||
            text.contains("too_many_requests")
    }
}

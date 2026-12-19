package com.onegallery.sync.data.dropbox

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DropboxApiErrorTest {
    @Test
    fun rateLimitJsonBecomesWaitMessage() {
        val parsed = DropboxApiError.parse(
            429,
            """{"error":{"reason":{".tag":"too_many_write_operations"},"retry_after":1},"error_summary":"too_many_write_operations/"}""",
        )
        assertTrue(parsed.rateLimited)
        assertEquals(1, parsed.retryAfterSeconds)
        assertEquals(DropboxApiError.RATE_LIMIT_MESSAGE, parsed.userMessage)
        assertFalse(parsed.userMessage.contains("too_many_write_operations"))
    }

    @Test
    fun storedRawJsonStillCountsAsRateLimit() {
        assertTrue(
            DropboxApiError.isRateLimitMessage(
                """{"error":{"reason":{".tag":"too_many_write_operations"},"retry_after":1}}""",
            ),
        )
        assertFalse(DropboxApiError.isRateLimitMessage("Arquivo local não encontrado no aparelho."))
    }
}

package com.onegallery.sync.data.onedrive

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GraphRateLimitTest {
    @Test
    fun retryAfterHeaderWinsWithinTheCap() {
        assertEquals(3, GraphRateLimit.waitSeconds("3", attempt = 0))
        assertEquals(20, GraphRateLimit.waitSeconds("90", attempt = 0))
    }

    @Test
    fun missingHeaderUsesBackoff() {
        assertEquals(1, GraphRateLimit.waitSeconds(null, attempt = 0))
        assertEquals(4, GraphRateLimit.waitSeconds("", attempt = 2))
    }

    @Test
    fun rawHttp429CountsAsRateLimit() {
        assertTrue(GraphRateLimit.isRateLimitMessage("Upload falhou: HTTP 429 Too Many Requests"))
        assertTrue(GraphRateLimit.isRateLimitMessage(GraphRateLimit.MESSAGE))
        assertFalse(GraphRateLimit.isRateLimitMessage("Arquivo local não encontrado no aparelho."))
    }
}

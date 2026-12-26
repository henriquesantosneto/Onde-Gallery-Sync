package com.onegallery.sync.data.onedrive

import java.io.IOException
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GraphUnauthorizedTest {

    @Test
    fun partialDownload401IsUnauthorized() {
        val error = IOException("Download parcial falhou: HTTP 401 Unauthorized")
        assertTrue(isGraphUnauthorized(error))
    }

    @Test
    fun wrapped401IsUnauthorized() {
        val error = IllegalStateException("falhou", IOException("Download falhou: HTTP 401 "))
        assertTrue(isGraphUnauthorized(error))
    }

    @Test
    fun otherHttpStatusIsNotUnauthorized() {
        assertFalse(isGraphUnauthorized(IOException("Download parcial falhou: HTTP 403 Forbidden")))
        assertFalse(isGraphUnauthorized(IOException("Download parcial falhou: HTTP 404 Not Found")))
        assertFalse(isGraphUnauthorized(null))
    }
}

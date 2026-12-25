package com.onegallery.sync.data.cloud

import java.io.IOException
import java.io.InterruptedIOException
import kotlinx.coroutines.CancellationException
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SyncCanceledHttpTest {
    @Test
    fun canceledCallUsesIoException() {
        val error = syncCanceledIoException()
        assertTrue(error is InterruptedIOException)
        assertTrue(error.isSyncCanceledHttp())
    }

    @Test
    fun ordinaryNetworkErrorIsNotCancel() {
        assertFalse(IOException("timeout").isSyncCanceledHttp())
    }

    @Test
    fun wrappedCancelIsRecognized() {
        val wrapped = IOException("graph", syncCanceledIoException())
        assertTrue(wrapped.isSyncCanceledHttp())
    }

    @Test
    fun cancellationExceptionStillCountsAsCancel() {
        assertTrue(CancellationException(SYNC_CANCELED_HTTP_MESSAGE).isSyncCanceledHttp())
    }
}

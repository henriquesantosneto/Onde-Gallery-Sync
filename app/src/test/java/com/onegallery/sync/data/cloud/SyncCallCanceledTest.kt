package com.onegallery.sync.data.cloud

import java.io.IOException
import kotlinx.coroutines.CancellationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SyncCallCanceledTest {

    @Test
    fun canceledCall_isAnIoExceptionTheCoroutineCanTurnBackIntoCancellation() {
        val canceled = SyncCallCanceled()
        val mapped = canceled.syncCancellationOrNull()
        assertTrue(mapped is CancellationException)
        assertEquals("Sincronismo cancelado.", mapped?.message)
    }

    @Test
    fun wrappedCanceledCall_stillStopsTheSync() {
        val wrapped = IOException("retrofit", SyncCallCanceled())
        assertEquals("Sincronismo cancelado.", wrapped.syncCancellationOrNull()?.message)
    }

    @Test
    fun ordinaryNetworkError_isNotTreatedAsStop() {
        assertNull(IOException("timeout").syncCancellationOrNull())
    }
}

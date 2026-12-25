package com.onegallery.sync.data.cloud

import java.io.IOException
import java.io.InterruptedIOException
import kotlinx.coroutines.CancellationException

internal const val SYNC_CANCELED_HTTP_MESSAGE = "Sincronismo cancelado."

/**
 * OkHttp só aceita [IOException] no interceptor. [CancellationException] na thread
 * do dispatcher derruba o processo.
 */
internal fun syncCanceledIoException(): IOException =
    InterruptedIOException(SYNC_CANCELED_HTTP_MESSAGE)

internal fun Throwable.isSyncCanceledHttp(): Boolean {
    var current: Throwable? = this
    while (current != null) {
        val message = current.message
        if (message == SYNC_CANCELED_HTTP_MESSAGE &&
            (current is InterruptedIOException || current is CancellationException || current is IOException)
        ) {
            return true
        }
        current = current.cause
    }
    return false
}

internal fun Throwable.rethrowIfSyncCanceledHttp() {
    if (isSyncCanceledHttp()) {
        throw CancellationException(SYNC_CANCELED_HTTP_MESSAGE)
    }
}

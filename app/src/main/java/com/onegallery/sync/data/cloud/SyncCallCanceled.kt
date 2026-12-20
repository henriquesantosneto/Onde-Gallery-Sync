package com.onegallery.sync.data.cloud

import java.io.IOException
import kotlinx.coroutines.CancellationException

/**
 * OkHttp só aceita [IOException] na thread do dispatcher.
 * [CancellationException] ali fecha o app. A coroutine converte isto de volta em cancelamento.
 */
class SyncCallCanceled : IOException("Sincronismo cancelado.")

fun Throwable.syncCancellationOrNull(): CancellationException? {
    var current: Throwable? = this
    while (current != null) {
        if (current is CancellationException) return current
        if (current is SyncCallCanceled) {
            return CancellationException(current.message ?: "Sincronismo cancelado.")
        }
        current = current.cause
    }
    return null
}

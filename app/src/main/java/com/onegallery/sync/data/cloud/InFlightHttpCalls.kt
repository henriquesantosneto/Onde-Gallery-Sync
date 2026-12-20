package com.onegallery.sync.data.cloud

import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response

/** Chamadas HTTP bloqueantes do sync. Parar cancela a chamada em vez de esperar o timeout. */
class InFlightHttpCalls {
    private val calls = ConcurrentHashMap.newKeySet<Call>()

    fun execute(client: OkHttpClient, request: Request): Response {
        val call = client.newCall(request)
        calls.add(call)
        try {
            return call.execute()
        } catch (error: IOException) {
            if (call.isCanceled()) {
                throw CancellationException("Sincronismo cancelado.")
            }
            throw error
        } finally {
            calls.remove(call)
        }
    }

    fun track(call: Call) {
        calls.add(call)
    }

    fun untrack(call: Call) {
        calls.remove(call)
    }

    fun cancelAll() {
        calls.forEach { call -> call.cancel() }
    }
}

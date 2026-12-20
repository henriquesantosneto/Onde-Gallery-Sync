package com.onegallery.sync.sync

import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.delay

/**
 * O sync tocado na tela roda no processo. O worker só espera essa execução.
 * Se o processo morrer, o sinal some e o WorkManager refaz o sync.
 */
class UiSyncHandoffGate {
    private val active = AtomicBoolean(false)
    private val finishedInThisProcess = AtomicBoolean(false)

    fun begin() {
        finishedInThisProcess.set(false)
        active.set(true)
    }

    fun end() {
        active.set(false)
        finishedInThisProcess.set(true)
    }

    fun shouldWaitOrSkipRestart(): Boolean = active.get() || finishedInThisProcess.get()

    fun isActive(): Boolean = active.get()

    suspend fun awaitIdle() {
        while (active.get()) {
            delay(300)
        }
    }
}

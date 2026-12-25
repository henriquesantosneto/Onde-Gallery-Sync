package com.onegallery.sync.sync

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.PowerManager
import com.onegallery.sync.ui.gallery.GalleryGridScrollGate
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/**
 * Quantos itens do sync em massa andam ao mesmo tempo.
 * Celular em repouso usa mais. Enquanto a pessoa usa o aparelho, usa menos.
 * Cada etapa ainda respeita o próprio teto.
 */
object ThumbnailPace {
    const val RESTING = 8
    const val SYNC_SCREEN = 12
    const val APP_LOOKING = 4
    const val OTHER_APP = 8
    const val USER_ACTIVE = 2
    const val QUIET = 1
    const val IDLE_AFTER_MS = 8_000L

    @Volatile
    var appInForeground: Boolean = false

    @Volatile
    var screenInteractive: Boolean = true

    @Volatile
    var lastInteractionElapsed: Long = 0L

    /** Tela da fila aberta: o sync em massa passa do ritmo de repouso. */
    @Volatile
    var syncQueueScreenVisible: Boolean = false

    fun syncScreenBoost(): Boolean =
        syncQueueScreenVisible && appInForeground && screenInteractive

    fun stageCap(base: Int): Int =
        if (syncScreenBoost()) SYNC_SCREEN else base.coerceAtLeast(1)

    private val lock = Any()
    private var active = 0

    fun nowMs(): Long = System.nanoTime() / 1_000_000L

    fun noteInteraction(now: Long = nowMs()) {
        lastInteractionElapsed = now
    }

    fun currentSlots(now: Long = nowMs()): Int {
        if (syncScreenBoost()) return SYNC_SCREEN
        if (GalleryGridScrollGate.shouldUseQuietThumbnailSlot()) return QUIET
        if (!screenInteractive) return RESTING
        val usingNow = now - lastInteractionElapsed < IDLE_AFTER_MS
        if (appInForeground && usingNow) return USER_ACTIVE
        if (appInForeground) return APP_LOOKING
        return OTHER_APP
    }

    suspend fun <T> withPermit(
        maxSlots: Int = SYNC_SCREEN,
        block: suspend () -> T,
    ): T {
        if (coroutineContext[HeldPermit] != null) return block()
        while (true) {
            val entered = synchronized(lock) {
                val allowed = currentSlots().coerceAtMost(maxSlots.coerceAtLeast(1))
                if (active < allowed) {
                    active++
                    true
                } else {
                    false
                }
            }
            if (entered) break
            delay(32)
        }
        return try {
            withContext(HeldPermit) { block() }
        } finally {
            synchronized(lock) {
                if (active > 0) active--
            }
        }
    }

    private object HeldPermit : CoroutineContext.Element, CoroutineContext.Key<HeldPermit> {
        override val key: CoroutineContext.Key<*> = this
    }

    fun attach(context: Context) {
        val app = context.applicationContext
        val power = app.getSystemService(PowerManager::class.java)
        screenInteractive = power?.isInteractive != false
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_USER_PRESENT)
        }
        val receiver = object : android.content.BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent?) {
                screenInteractive = when (intent?.action) {
                    Intent.ACTION_SCREEN_OFF -> false
                    Intent.ACTION_SCREEN_ON, Intent.ACTION_USER_PRESENT -> true
                    else -> power?.isInteractive != false
                }
                if (intent?.action == Intent.ACTION_USER_PRESENT) {
                    noteInteraction()
                }
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            app.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            app.registerReceiver(receiver, filter)
        }
    }
}

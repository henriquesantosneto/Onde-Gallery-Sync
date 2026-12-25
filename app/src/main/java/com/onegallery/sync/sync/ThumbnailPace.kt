package com.onegallery.sync.sync

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.PowerManager
import com.onegallery.sync.ui.gallery.GalleryGridScrollGate
import java.io.File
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
    /**
     * Teto da tela da fila e do app minimizado com o celular folgado.
     * 16 sobe um terço acima de 12. Cada item da nuvem pode segurar 512 KiB de EXIF
     * e uma miniatura de até 1280 px. Acima disso a memória e o HTTP 429 do OneDrive
     * e do Dropbox comem o ganho. O OkHttp já limita o mesmo host, e a gravação
     * do Dropbox segue uma de cada vez. Os ritmos baixos de uso não sobem.
     */
    const val SYNC_SCREEN = 16
    const val APP_LOOKING = 4
    const val OTHER_APP = 8
    const val USER_ACTIVE = 2
    const val QUIET = 1
    const val IDLE_AFTER_MS = 8_000L
    const val LIGHT_CPU_MAX = 40
    const val BUSY_CPU_MIN = 70
    const val LIGHT_SAMPLES_NEEDED = 3
    const val LOAD_SAMPLE_MS = 2_000L

    @Volatile
    var appInForeground: Boolean = false

    @Volatile
    var screenInteractive: Boolean = true

    @Volatile
    var lastInteractionElapsed: Long = 0L

    /** Tela da fila aberta: o sync em massa passa do ritmo de repouso. */
    @Volatile
    var syncQueueScreenVisible: Boolean = false

    /** App minimizado e celular folgado: sobe para o mesmo ritmo da tela da fila. */
    @Volatile
    var phoneLightlyUsed: Boolean = false

    fun syncScreenBoost(): Boolean =
        syncQueueScreenVisible && appInForeground && screenInteractive

    fun minimizedLightBoost(): Boolean =
        !appInForeground && screenInteractive && phoneLightlyUsed

    fun highPace(): Boolean = syncScreenBoost() || minimizedLightBoost()

    fun stageCap(base: Int): Int =
        if (highPace()) SYNC_SCREEN else base.coerceAtLeast(1)

    private val lock = Any()
    private var active = 0

    fun nowMs(): Long = System.nanoTime() / 1_000_000L

    fun noteInteraction(now: Long = nowMs()) {
        lastInteractionElapsed = now
    }

    fun currentSlots(now: Long = nowMs()): Int {
        if (highPace()) return SYNC_SCREEN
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
        startLoadSampler(power)
    }

    private fun startLoadSampler(power: PowerManager?) {
        if (samplerStarted) return
        samplerStarted = true
        Thread({
            var previous: CpuTimes? = null
            var lowStreak = 0
            while (true) {
                val current = readCpuTimes()
                val cpu = if (previous != null && current != null) {
                    cpuUsagePercent(previous, current)
                } else {
                    null
                }
                if (current != null) previous = current
                val thermalBusy = thermalBusy(power)
                val next = nextLightState(phoneLightlyUsed, cpu, thermalBusy, lowStreak, cpuReadable = current != null)
                phoneLightlyUsed = next.light
                lowStreak = next.lowStreak
                try {
                    Thread.sleep(LOAD_SAMPLE_MS)
                } catch (_: InterruptedException) {
                    return@Thread
                }
            }
        }, "OneGalleryPace").apply {
            isDaemon = true
            start()
        }
    }

    private fun thermalBusy(power: PowerManager?): Boolean {
        if (power == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return false
        return power.currentThermalStatus >= PowerManager.THERMAL_STATUS_MODERATE
    }

    private fun readCpuTimes(): CpuTimes? {
        val line = runCatching { File("/proc/stat").bufferedReader().use { it.readLine() } }.getOrNull()
            ?: return null
        return parseProcStat(line)
    }

    @Volatile
    private var samplerStarted = false
}

internal data class CpuTimes(val idle: Long, val total: Long)

internal data class LightSample(val light: Boolean, val lowStreak: Int)

internal fun parseProcStat(line: String): CpuTimes? {
    val parts = line.trim().split(Regex("\\s+"))
    if (parts.size < 5 || parts[0] != "cpu") return null
    val values = parts.drop(1).mapNotNull { it.toLongOrNull() }
    if (values.size < 4) return null
    val idle = values[3] + values.getOrElse(4) { 0L }
    val total = values.sum()
    if (total <= 0L) return null
    return CpuTimes(idle = idle, total = total)
}

internal fun cpuUsagePercent(previous: CpuTimes, current: CpuTimes): Int? {
    val totalDelta = current.total - previous.total
    val idleDelta = current.idle - previous.idle
    if (totalDelta <= 0L) return null
    val busy = (totalDelta - idleDelta).coerceAtLeast(0L)
    return ((busy * 100L) / totalDelta).toInt().coerceIn(0, 100)
}

internal fun nextLightState(
    currentlyLight: Boolean,
    cpuPercent: Int?,
    thermalBusy: Boolean,
    lowStreak: Int,
    cpuReadable: Boolean,
): LightSample {
    if (thermalBusy) return LightSample(light = false, lowStreak = 0)
    if (!cpuReadable) {
        // Sem leitura do processador, o aquecimento já barrado acima libera o reforço.
        return LightSample(light = true, lowStreak = ThumbnailPace.LIGHT_SAMPLES_NEEDED)
    }
    val usage = cpuPercent ?: return LightSample(currentlyLight, lowStreak)
    if (currentlyLight) {
        return if (usage >= ThumbnailPace.BUSY_CPU_MIN) {
            LightSample(light = false, lowStreak = 0)
        } else {
            LightSample(light = true, lowStreak = ThumbnailPace.LIGHT_SAMPLES_NEEDED)
        }
    }
    val streak = if (usage <= ThumbnailPace.LIGHT_CPU_MAX) lowStreak + 1 else 0
    return LightSample(
        light = streak >= ThumbnailPace.LIGHT_SAMPLES_NEEDED,
        lowStreak = streak,
    )
}

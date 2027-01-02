package com.onegallery.sync.sync

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/**
 * Quantos itens do sync em massa andam ao mesmo tempo.
 * O número segue recursos e temperatura. Uso da galeria, rolagem e foto aberta
 * não baixam este ritmo: a pausa por uso já espera o próximo arquivo.
 * Cada etapa ainda respeita o próprio teto.
 * Com a tela de sincronismo aberta, a espera relê o teto 16 e não fica
 * presa no máximo com que o arquivo entrou.
 */
object ThumbnailPace {
    const val RESTING = 8
    /**
     * Teto do paralelo quando o app está minimizado e o celular folgado.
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
    const val LIGHT_SAMPLES_NEEDED = 3
    const val LOAD_SAMPLE_MS = 2_000L
    /** Thread principal parada além disso: o aparelho não está dando conta da tela. */
    const val MAIN_STALL_MS = 1_500L
    /** Degraus da queda e da volta quando o celular aperta ou alivia. */
    val LOAD_STEPS = intArrayOf(16, 8, 4, 2, 1)

    @Volatile
    var appInForeground: Boolean = false

    @Volatile
    var screenInteractive: Boolean = true

    @Volatile
    var lastInteractionElapsed: Long = 0L

    /** Tela da fila aberta: a pausa por uso da galeria não segura o sync, e o paralelo fica em 16. */
    @Volatile
    var syncQueueScreenVisible: Boolean = false

    /** App minimizado e celular folgado: sobe o paralelo por recurso. */
    @Volatile
    var phoneLightlyUsed: Boolean = false

    /**
     * Teto que desce um degrau a cada amostra enquanto o processador está alto
     * ou o celular aquece, e sobe um degrau quando alivia. Começa em 16.
     */
    @Volatile
    var loadCeiling: Int = SYNC_SCREEN

    fun minimizedLightBoost(): Boolean =
        !appInForeground && screenInteractive && phoneLightlyUsed

    /** A tela da fila não sobe o paralelo. Só o celular folgado, por recurso, sobe. */
    fun highPace(): Boolean = minimizedLightBoost()

    fun stageCap(base: Int): Int {
        if (syncQueueScreenVisible) return SYNC_SCREEN
        val wanted = if (highPace()) SYNC_SCREEN else base.coerceAtLeast(1)
        return wanted.coerceAtMost(loadCeiling).coerceAtLeast(1)
    }

    private val lock = Any()
    private var active = 0

    fun nowMs(): Long = System.nanoTime() / 1_000_000L

    fun noteInteraction(now: Long = nowMs()) {
        lastInteractionElapsed = now
    }

    /** Toque ou abertura recente. Depois de [IDLE_AFTER_MS] sem isso, a pessoa está sem interagir. */
    fun userInteractedRecently(now: Long = nowMs()): Boolean =
        lastInteractionElapsed > 0L && now - lastInteractionElapsed < IDLE_AFTER_MS

    fun currentSlots(): Int {
        if (syncQueueScreenVisible) return SYNC_SCREEN
        val wanted = if (highPace()) SYNC_SCREEN else RESTING
        return wanted.coerceAtMost(loadCeiling).coerceAtLeast(1)
    }

    suspend fun <T> withPermit(
        maxSlots: Int = SYNC_SCREEN,
        block: suspend () -> T,
    ): T {
        if (coroutineContext[HeldPermit] != null) return block()
        while (true) {
            val entered = synchronized(lock) {
                // A tela aberta solta quem já esperava com o teto antigo da etapa.
                val allowed = if (syncQueueScreenVisible) {
                    SYNC_SCREEN
                } else {
                    currentSlots().coerceAtMost(maxSlots.coerceAtLeast(1))
                }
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
        mainHandler = Handler(Looper.getMainLooper())
        lastMainBeatMs = SystemClock.elapsedRealtime()
        startLoadSampler(power)
    }

    private fun startLoadSampler(power: PowerManager?) {
        if (samplerStarted) return
        samplerStarted = true
        Thread({
            var previousCpuMs: Long? = null
            var previousWallMs: Long? = null
            var lowStreak = 0
            var easeStreak = 0
            val cores = Runtime.getRuntime().availableProcessors().coerceAtLeast(1)
            while (true) {
                val cpuMs = readProcessCpuMs()
                val wallMs = SystemClock.elapsedRealtime()
                val cpuReadable = cpuMs != null
                val cpu = if (cpuMs != null && previousCpuMs != null && previousWallMs != null) {
                    processCpuPercent(previousCpuMs, cpuMs, previousWallMs, wallMs, cores)
                } else {
                    null
                }
                if (cpuMs != null) {
                    previousCpuMs = cpuMs
                    previousWallMs = wallMs
                }
                mainHandler?.post { lastMainBeatMs = SystemClock.elapsedRealtime() }
                val thermalBusy = thermalBusy(power)
                val overloaded = mainThreadStalled(wallMs, lastMainBeatMs)
                val next = nextLightState(phoneLightlyUsed, cpu, thermalBusy, lowStreak, cpuReadable = cpuReadable)
                phoneLightlyUsed = next.light
                lowStreak = next.lowStreak
                val load = nextLoadCeiling(
                    current = loadCeiling,
                    thermalBusy = thermalBusy,
                    overloaded = overloaded,
                    easeStreak = easeStreak,
                )
                loadCeiling = load.ceiling
                easeStreak = load.easeStreak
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

    /**
     * Tempo de processador deste app. Qualquer celular libera essa leitura.
     * `/proc/stat` do aparelho inteiro fica bloqueado para app comum desde o Android 8.
     */
    private fun readProcessCpuMs(): Long? =
        runCatching { Process.getElapsedCpuTime() }.getOrNull()?.takeIf { it >= 0L }

    @Volatile
    private var samplerStarted = false

    @Volatile
    private var mainHandler: Handler? = null

    @Volatile
    private var lastMainBeatMs = 0L
}

internal data class LightSample(val light: Boolean, val lowStreak: Int)

internal data class LoadCeilingSample(val ceiling: Int, val easeStreak: Int)

/** Fatia do processador usada por este app, de 0 a 100, já dividida pelos núcleos. */
internal fun processCpuPercent(
    previousCpuMs: Long,
    currentCpuMs: Long,
    previousWallMs: Long,
    currentWallMs: Long,
    cores: Int,
): Int? {
    val wallDelta = currentWallMs - previousWallMs
    val cpuDelta = currentCpuMs - previousCpuMs
    if (wallDelta <= 0L || cpuDelta < 0L || cores <= 0) return null
    return ((cpuDelta * 100L) / (wallDelta * cores.toLong())).toInt().coerceIn(0, 100)
}

internal fun nextLightState(
    currentlyLight: Boolean,
    cpuPercent: Int?,
    thermalBusy: Boolean,
    lowStreak: Int,
    cpuReadable: Boolean,
): LightSample {
    if (thermalBusy) {
        // O reforço não entra agora. Se já estava valendo, o teto de carga desce aos poucos.
        return LightSample(light = currentlyLight, lowStreak = 0)
    }
    if (!cpuReadable) {
        // Sem leitura do processador, o aquecimento já barrado acima libera o reforço.
        return LightSample(light = true, lowStreak = ThumbnailPace.LIGHT_SAMPLES_NEEDED)
    }
    val usage = cpuPercent ?: return LightSample(currentlyLight, lowStreak)
    if (currentlyLight) {
        // Processador alto não derruba o reforço de uma vez. O teto de carga desce um degrau.
        return LightSample(light = true, lowStreak = ThumbnailPace.LIGHT_SAMPLES_NEEDED)
    }
    val streak = if (usage <= ThumbnailPace.LIGHT_CPU_MAX) lowStreak + 1 else 0
    return LightSample(
        light = streak >= ThumbnailPace.LIGHT_SAMPLES_NEEDED,
        lowStreak = streak,
    )
}

/**
 * Um degrau por amostra enquanto aperta. A volta também é um degrau,
 * e só depois de algumas amostras folgadas seguidas.
 */
internal fun mainThreadStalled(nowMs: Long, lastBeatMs: Long): Boolean =
    lastBeatMs > 0L && nowMs - lastBeatMs >= ThumbnailPace.MAIN_STALL_MS

/**
 * O processador deste app sobe no cache e no sync. Isso é trabalho normal e não baixa o teto.
 * Calor, ou a thread principal parada, descem um degrau. A volta também é um degrau.
 */
internal fun nextLoadCeiling(
    current: Int,
    thermalBusy: Boolean,
    overloaded: Boolean,
    easeStreak: Int,
): LoadCeilingSample {
    val ceiling = current.coerceIn(ThumbnailPace.QUIET, ThumbnailPace.SYNC_SCREEN)
    val pressured = thermalBusy || overloaded
    if (pressured) {
        return LoadCeilingSample(stepLoadCeiling(ceiling, down = true), easeStreak = 0)
    }
    val eased = !thermalBusy && !overloaded
    if (!eased) return LoadCeilingSample(ceiling, easeStreak = 0)
    val streak = easeStreak + 1
    if (streak < ThumbnailPace.LIGHT_SAMPLES_NEEDED) {
        return LoadCeilingSample(ceiling, easeStreak = streak)
    }
    return LoadCeilingSample(stepLoadCeiling(ceiling, down = false), easeStreak = 0)
}

internal fun stepLoadCeiling(current: Int, down: Boolean): Int {
    val steps = ThumbnailPace.LOAD_STEPS
    val index = steps.indexOfFirst { it <= current }.let { if (it < 0) steps.lastIndex else it }
    val next = if (down) (index + 1).coerceAtMost(steps.lastIndex) else (index - 1).coerceAtLeast(0)
    return steps[next]
}

package com.onegallery.sync.debug

import android.app.Application
import android.content.Context
import android.util.Log
import com.onegallery.sync.BuildConfig
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.util.ArrayDeque

/**
 * Guarda o fechamento inesperado ainda não visto e o histórico dos anteriores.
 * Queda nativa (vídeo/memória fora do Java) não passa por aqui.
 */
object DebugCrashLog {
    private const val FILE_NAME = "last-crash.txt"
    private const val HISTORY_DIR = "crash-history"
    private const val MAX_BREADCRUMBS = 30
    private const val MAX_REPORT_CHARS = 80_000
    internal const val MAX_HISTORY = 80

    private val breadcrumbs = ArrayDeque<String>()
    private val breadcrumbLock = Any()

    @Volatile
    private var reporting = false

    @Volatile
    private var activeHistoryDir: String? = null

    @Volatile
    private var activeHistoryName: String? = null

    @Volatile
    private var attachedFilesDir: File? = null

    @Volatile
    private var lastRecordedKey: String? = null

    @Volatile
    private var lastRecordedAtMs: Long = 0L

    fun install(app: Application) {
        attachedFilesDir = app.filesDir
        migratePendingIntoHistory(app.filesDir)
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            if (reporting) {
                previous?.uncaughtException(thread, error)
                return@setDefaultUncaughtExceptionHandler
            }
            reporting = true
            runCatching {
                val short = "${error.javaClass.name}: ${error.message}"
                write(app.filesDir, "OneGallery fechou\n$short\n")
                val report = buildReport(
                    versionName = BuildConfig.VERSION_NAME,
                    versionCode = BuildConfig.VERSION_CODE,
                    threadName = thread.name,
                    error = error,
                    breadcrumbs = snapshotBreadcrumbs(),
                )
                write(app.filesDir, report)
                Log.e("OneGalleryCrash", report)
            }
            previous?.uncaughtException(thread, error)
        }
    }

    fun record(where: String, error: Throwable) {
        if (!shouldKeepError(error)) return
        val detail = runCatching { errorDetail(error) }.getOrDefault(error.stackTraceToString())
        record(where, error.message ?: error.javaClass.simpleName, detail)
    }

    fun record(where: String, summary: String, detail: String) {
        runCatching {
            val dir = attachedFilesDir ?: return
            val text = summary.trim()
            if (text.isBlank()) return
            if (isExpectedMissingVideoThumbnail(text) || isExpectedMissingVideoThumbnail(detail)) return
            val key = "$where|$text"
            val now = System.currentTimeMillis()
            if (key == lastRecordedKey && now - lastRecordedAtMs < 15_000L) return
            lastRecordedKey = key
            lastRecordedAtMs = now
            appendHistory(
                dir,
                buildErrorReport(
                    versionName = BuildConfig.VERSION_NAME,
                    versionCode = BuildConfig.VERSION_CODE,
                    where = where,
                    summary = text,
                    detail = detail,
                    breadcrumbs = snapshotBreadcrumbs(),
                ),
            )
        }
    }

    internal fun shouldKeepError(error: Throwable): Boolean {
        if (error is kotlinx.coroutines.CancellationException) return false
        val message = error.message.orEmpty()
        if (message.contains("Sincronismo cancelado")) return false
        if (message.contains("HTTP 429") || message.contains("too_many_requests")) return false
        if (message.contains("HTTP 404") || message.contains("itemNotFound", ignoreCase = true)) return false
        if (isExpectedMissingVideoThumbnail(message)) return false
        return true
    }

    /** 406, 416 e lista sem miniatura: o vídeo ainda não tem quadro. Não é falha do app. */
    internal fun isExpectedMissingVideoThumbnail(text: String): Boolean {
        if (text.contains("HTTP 406")) return true
        if (text.contains("HTTP 416")) return true
        if (text.contains("Graph não listou miniatura utilizável")) return true
        if (text.contains("VideoThumbnailProcessingFailure", ignoreCase = true)) return true
        return false
    }

    internal fun errorDetail(error: Throwable): String {
        val trace = StringWriter()
        error.printStackTrace(PrintWriter(trace))
        val http = generateSequence(error) { it.cause }
            .filterIsInstance<retrofit2.HttpException>()
            .firstOrNull()
        val body = http?.response()?.errorBody()?.let { body ->
            runCatching { body.string() }.getOrNull()
        }.orEmpty()
        return buildString {
            if (http != null) {
                append("HTTP ")
                append(http.code())
                append('\n')
            }
            if (body.isNotBlank()) {
                append(body.take(4_000))
                append("\n\n")
            }
            append(trace)
        }
    }

    internal fun buildErrorReport(
        versionName: String,
        versionCode: Int,
        where: String,
        summary: String,
        detail: String,
        breadcrumbs: List<String>,
    ): String = buildString {
        append("OneGallery Sync ")
        append(versionName)
        append(" (")
        append(versionCode)
        append(")\n")
        append("onde: ")
        append(where)
        append('\n')
        append("quando: ")
        append(System.currentTimeMillis())
        append("\n\n")
        append("rastro:\n")
        if (breadcrumbs.isEmpty()) {
            append("(vazio)\n")
        } else {
            breadcrumbs.forEach { line ->
                append(line)
                append('\n')
            }
        }
        append("\nerro:\n")
        append(summary)
        append("\n\n")
        append(detail)
    }

    fun mark(message: String) {
        if (message.isBlank()) return
        val line = "${System.currentTimeMillis()} $message"
        synchronized(breadcrumbLock) {
            if (breadcrumbs.size >= MAX_BREADCRUMBS) breadcrumbs.removeFirst()
            breadcrumbs.addLast(line)
        }
    }

    fun read(context: Context): String? = read(context.filesDir)

    /** Tira o aviso da próxima abertura. O histórico continua. */
    fun clear(context: Context) {
        clear(context.filesDir)
    }

    fun history(context: Context): List<CrashHistoryEntry> = history(context.filesDir)

    fun readHistory(context: Context, id: String): String? = readHistory(context.filesDir, id)

    fun deleteHistory(context: Context, id: String) {
        deleteHistory(context.filesDir, id)
    }

    fun clearHistory(context: Context) {
        clearHistory(context.filesDir)
    }

    /** Apaga o erro que está na tela de abertura e o mesmo texto no histórico. */
    fun deletePending(context: Context) {
        deletePending(context.filesDir)
    }

    internal fun read(filesDir: File): String? {
        migratePendingIntoHistory(filesDir)
        val file = File(filesDir, FILE_NAME)
        if (!file.isFile || file.length() <= 0L) return null
        return runCatching { file.readText().take(MAX_REPORT_CHARS) }.getOrNull()
    }

    internal fun clear(filesDir: File) {
        runCatching { File(filesDir, FILE_NAME).delete() }
    }

    internal fun write(filesDir: File, report: String) {
        migratePendingIntoHistory(filesDir)
        val text = report.take(MAX_REPORT_CHARS)
        writeAtomic(File(filesDir, FILE_NAME), text)
        val historyFile = File(historyDir(filesDir), currentHistoryName(filesDir))
        writeAtomic(historyFile, text)
        trimHistory(filesDir)
    }

    internal fun appendHistory(filesDir: File, report: String) {
        val text = report.take(MAX_REPORT_CHARS)
        val name = "error-${System.currentTimeMillis()}-${System.nanoTime()}.txt"
        writeAtomic(File(historyDir(filesDir), name), text)
        trimHistory(filesDir)
    }

    internal fun history(filesDir: File): List<CrashHistoryEntry> {
        migratePendingIntoHistory(filesDir)
        val dir = historyDir(filesDir)
        val files = dir.listFiles()?.filter { it.isFile && it.name.endsWith(".txt") }.orEmpty()
        return files.mapNotNull { file ->
            val report = runCatching { file.readText().take(MAX_REPORT_CHARS) }.getOrNull()
                ?: return@mapNotNull null
            if (report.isBlank()) return@mapNotNull null
            CrashHistoryEntry(
                id = file.name,
                whenEpochMs = parseWhen(report) ?: file.lastModified(),
                summary = summaryOf(report),
            )
        }.sortedByDescending { it.whenEpochMs }
    }

    internal fun readHistory(filesDir: File, id: String): String? {
        val file = historyFile(filesDir, id) ?: return null
        if (!file.isFile || file.length() <= 0L) return null
        return runCatching { file.readText().take(MAX_REPORT_CHARS) }.getOrNull()
    }

    internal fun deleteHistory(filesDir: File, id: String) {
        val file = historyFile(filesDir, id) ?: return
        val report = runCatching { file.takeIf { it.isFile }?.readText() }.getOrNull()
        runCatching { file.delete() }
        val pending = pendingText(filesDir)
        if (report != null && pending == report) clear(filesDir)
    }

    internal fun clearHistory(filesDir: File) {
        historyDir(filesDir).listFiles()?.forEach { file ->
            runCatching { file.delete() }
        }
        clear(filesDir)
        activeHistoryName = null
    }

    internal fun deletePending(filesDir: File) {
        val pending = pendingText(filesDir) ?: return
        history(filesDir)
            .filter { readHistory(filesDir, it.id) == pending }
            .forEach { deleteHistory(filesDir, it.id) }
        clear(filesDir)
    }

    internal fun buildReport(
        versionName: String,
        versionCode: Int,
        threadName: String,
        error: Throwable,
        breadcrumbs: List<String>,
    ): String {
        val trace = StringWriter()
        error.printStackTrace(PrintWriter(trace))
        return buildString {
            append("OneGallery Sync ")
            append(versionName)
            append(" (")
            append(versionCode)
            append(")\n")
            append("thread: ")
            append(threadName)
            append('\n')
            append("quando: ")
            append(System.currentTimeMillis())
            append("\n\n")
            append("rastro:\n")
            if (breadcrumbs.isEmpty()) {
                append("(vazio)\n")
            } else {
                breadcrumbs.forEach { line ->
                    append(line)
                    append('\n')
                }
            }
            append("\nerro:\n")
            append(trace.toString())
        }
    }

    internal fun summaryOf(report: String): String {
        val lines = report.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
        val errorIndex = lines.indexOfFirst { it == "erro:" }
        if (errorIndex >= 0 && errorIndex + 1 < lines.size) return lines[errorIndex + 1].take(140)
        val stepIndex = lines.indexOfFirst { it == "Último passo:" }
        if (stepIndex >= 0 && stepIndex + 1 < lines.size) return lines[stepIndex + 1].take(140)
        return lines.firstOrNull { !it.startsWith("OneGallery Sync") }.orEmpty().take(140)
            .ifBlank { "Fechamento inesperado" }
    }

    internal fun parseWhen(report: String): Long? {
        val line = report.lineSequence().firstOrNull { it.startsWith("quando:") } ?: return null
        return line.removePrefix("quando:").trim().toLongOrNull()
    }

    private fun currentHistoryName(filesDir: File): String {
        val dirKey = filesDir.absolutePath
        val existing = activeHistoryName
        if (existing != null && activeHistoryDir == dirKey) return existing
        val name = "crash-${System.currentTimeMillis()}-${System.nanoTime()}.txt"
        activeHistoryDir = dirKey
        activeHistoryName = name
        return name
    }

    private fun migratePendingIntoHistory(filesDir: File) {
        val pending = pendingText(filesDir) ?: return
        val dir = historyDir(filesDir)
        val alreadySaved = dir.listFiles()?.any { file ->
            file.isFile && runCatching { file.readText() }.getOrNull() == pending
        } == true
        if (alreadySaved) return
        val name = "crash-${parseWhen(pending) ?: System.currentTimeMillis()}-migrated.txt"
        writeAtomic(File(dir, name), pending)
        trimHistory(filesDir)
    }

    private fun pendingText(filesDir: File): String? {
        val file = File(filesDir, FILE_NAME)
        if (!file.isFile || file.length() <= 0L) return null
        return runCatching { file.readText().take(MAX_REPORT_CHARS) }.getOrNull()
    }

    private fun trimHistory(filesDir: File) {
        val files = historyDir(filesDir).listFiles()
            ?.filter { it.isFile && it.name.endsWith(".txt") }
            .orEmpty()
            .sortedByDescending { it.lastModified() }
        files.drop(MAX_HISTORY).forEach { file ->
            runCatching { file.delete() }
        }
    }

    private fun historyDir(filesDir: File): File = File(filesDir, HISTORY_DIR).also { it.mkdirs() }

    private fun historyFile(filesDir: File, id: String): File? {
        if (id.isBlank() || id.contains('/') || id.contains('\\') || id.contains("..")) return null
        return File(historyDir(filesDir), id)
    }

    private fun writeAtomic(dest: File, text: String) {
        dest.parentFile?.mkdirs()
        val tmp = File(dest.parentFile, "${dest.name}.tmp")
        tmp.writeText(text)
        if (dest.exists() && !dest.delete()) {
            dest.writeText(tmp.readText())
            tmp.delete()
            return
        }
        if (!tmp.renameTo(dest)) {
            dest.writeText(tmp.readText())
            tmp.delete()
        }
    }

    private fun snapshotBreadcrumbs(): List<String> = synchronized(breadcrumbLock) {
        breadcrumbs.toList()
    }

    data class CrashHistoryEntry(
        val id: String,
        val whenEpochMs: Long,
        val summary: String,
    )
}

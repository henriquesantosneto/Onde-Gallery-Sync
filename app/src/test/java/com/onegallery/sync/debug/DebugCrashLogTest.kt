package com.onegallery.sync.debug

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class DebugCrashLogTest {
    @Test
    fun reportIncludesExceptionAndBreadcrumbs() {
        val report = DebugCrashLog.buildReport(
            versionName = "0.8.440",
            versionCode = 467,
            threadName = "main",
            error = IllegalStateException("grade quebrou"),
            breadcrumbs = listOf("scroll-start", "cell video clip.mp4"),
        )
        assertTrue(report.contains("0.8.440"))
        assertTrue(report.contains("467"))
        assertTrue(report.contains("main"))
        assertTrue(report.contains("grade quebrou"))
        assertTrue(report.contains("scroll-start"))
        assertTrue(report.contains("IllegalStateException"))
    }

    @Test
    fun writeReadClearRoundTrip() {
        val dir = tempDir()
        DebugCrashLog.write(dir, "stack de teste")
        assertEquals("stack de teste", DebugCrashLog.read(dir))
        DebugCrashLog.clear(dir)
        assertNull(DebugCrashLog.read(dir))
        assertEquals(1, DebugCrashLog.history(dir).size)
        assertEquals("stack de teste", DebugCrashLog.readHistory(dir, DebugCrashLog.history(dir).single().id))
        dir.deleteRecursively()
    }

    @Test
    fun secondWriteOfTheSameCrashReplacesTheHistoryEntry() {
        val dir = tempDir()
        DebugCrashLog.write(dir, "OneGallery fechou\ncurto\n")
        DebugCrashLog.write(dir, report("falha completa", 1_700_000_000_000L))
        val history = DebugCrashLog.history(dir)
        assertEquals(1, history.size)
        assertEquals("falha completa", history.single().summary)
        dir.deleteRecursively()
    }

    @Test
    fun aNewCrashKeepsThePreviousOne() {
        val dir = tempDir()
        DebugCrashLog.write(dir, report("primeiro", 1_700_000_000_000L))
        DebugCrashLog.clear(dir)
        // Outro processo: o arquivo ativo da gravação anterior não vale mais.
        DebugCrashLog.write(File(dir, "other").also { it.mkdirs() }, "ignorar")
        DebugCrashLog.write(dir, report("segundo", 1_700_000_100_000L))
        val history = DebugCrashLog.history(dir)
        assertEquals(2, history.size)
        assertEquals("segundo", history[0].summary)
        assertEquals("primeiro", history[1].summary)
        dir.deleteRecursively()
    }

    @Test
    fun deleteOneAndClearAll() {
        val dir = tempDir()
        DebugCrashLog.write(dir, report("primeiro", 1_700_000_000_000L))
        DebugCrashLog.write(File(dir, "other").also { it.mkdirs() }, "ignorar")
        DebugCrashLog.write(dir, report("segundo", 1_700_000_100_000L))
        val newest = DebugCrashLog.history(dir).first()
        DebugCrashLog.deleteHistory(dir, newest.id)
        assertNull(DebugCrashLog.read(dir))
        assertEquals(listOf("primeiro"), DebugCrashLog.history(dir).map { it.summary })
        DebugCrashLog.clearHistory(dir)
        assertTrue(DebugCrashLog.history(dir).isEmpty())
        assertNull(DebugCrashLog.read(dir))
        dir.deleteRecursively()
    }

    @Test
    fun softwareErrorGoesToHistoryWithoutTheReopenWarning() {
        val dir = tempDir()
        DebugCrashLog.appendHistory(dir, DebugCrashLog.buildErrorReport(
            versionName = "0.8.631",
            versionCode = 658,
            where = "OneDrive",
            summary = "HTTP 403",
            detail = "Forbidden: access denied",
            breadcrumbs = emptyList(),
        ))
        assertNull(DebugCrashLog.read(dir))
        val entry = DebugCrashLog.history(dir).single()
        assertEquals("HTTP 403", entry.summary)
        assertTrue(DebugCrashLog.readHistory(dir, entry.id).orEmpty().contains("access denied"))
        assertFalse(DebugCrashLog.shouldKeepError(kotlinx.coroutines.CancellationException("Sincronismo cancelado")))
        assertFalse(DebugCrashLog.shouldKeepError(IllegalStateException("HTTP 406 Not Acceptable")))
        assertFalse(DebugCrashLog.shouldKeepError(IllegalStateException("Download parcial falhou: HTTP 416")))
        assertFalse(DebugCrashLog.shouldKeepError(IllegalStateException("Graph não listou miniatura utilizável.")))
        assertTrue(DebugCrashLog.shouldKeepError(IllegalStateException("HTTP 403")))
        dir.deleteRecursively()
    }

    @Test
    fun oldPendingCrashIsCopiedIntoHistory() {
        val dir = tempDir()
        File(dir, "last-crash.txt").writeText(report("antigo", 1_700_000_000_000L))
        assertEquals(1, DebugCrashLog.history(dir).size)
        assertEquals("antigo", DebugCrashLog.history(dir).single().summary)
        dir.deleteRecursively()
    }

    private fun report(summary: String, whenEpochMs: Long): String = """
        OneGallery Sync 0.8.617 (644)
        thread: main
        quando: $whenEpochMs

        erro:
        $summary
    """.trimIndent()

    private fun tempDir(): File = File.createTempFile("crash", "dir").apply {
        delete()
        mkdirs()
    }
}

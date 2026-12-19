package com.onegallery.sync.data.dropbox

import java.io.File
import java.io.InputStream
import java.security.MessageDigest

/**
 * content_hash do Dropbox: SHA-256 de cada bloco de 4 MiB, concatenados, e SHA-256 do resultado.
 * O valor gravado é o hex minúsculo.
 */
object DropboxContentHash {
    private const val BLOCK_BYTES = 4 * 1024 * 1024

    fun hex(file: File): String = file.inputStream().buffered().use { hex(it) }

    fun hex(input: InputStream): String {
        val overall = MessageDigest.getInstance("SHA-256")
        val block = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(BLOCK_BYTES)
        var filled = 0
        while (true) {
            val read = input.read(buffer, filled, buffer.size - filled)
            if (read < 0) break
            filled += read
            if (filled == buffer.size) {
                overall.update(block.digest(buffer))
                block.reset()
                filled = 0
            }
        }
        if (filled > 0) {
            block.update(buffer, 0, filled)
            overall.update(block.digest())
        }
        return overall.digest().joinToString("") { byte -> "%02x".format(byte) }
    }

    fun normalize(hash: String?): String? =
        hash?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }

    /** content_hash do Dropbox: 64 caracteres hexadecimais. */
    fun looksLikeContentHash(hash: String?): Boolean {
        val value = normalize(hash) ?: return false
        return value.length == 64 && value.all { it in '0'..'9' || it in 'a'..'f' }
    }
}

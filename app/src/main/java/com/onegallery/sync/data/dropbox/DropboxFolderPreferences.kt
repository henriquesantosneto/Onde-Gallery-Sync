package com.onegallery.sync.data.dropbox

import android.content.Context

/** Pasta do Dropbox escolhida para o sync. O caminho vazio é a raiz da conta. */
class DropboxFolderPreferences(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(
        "onegallery_dropbox_folder",
        Context.MODE_PRIVATE,
    )

    var syncRootPath: String?
        get() = prefs.getString(KEY_PATH, null)
        set(value) = prefs.edit().putString(KEY_PATH, value).apply()

    var displayLabel: String?
        get() = prefs.getString(KEY_LABEL, null)
        set(value) = prefs.edit().putString(KEY_LABEL, value).apply()

    var cursor: String?
        get() = prefs.getString(KEY_CURSOR, null)
        set(value) = prefs.edit().putString(KEY_CURSOR, value?.ifBlank { null }).apply()

    fun isConfigured(): Boolean = syncRootPath != null

    fun matchesRoot(path: String): Boolean =
        normalize(syncRootPath.orEmpty()) == normalize(path)

    fun setSyncRoot(path: String, label: String) {
        val next = normalize(path)
        val previous = syncRootPath
        prefs.edit()
            .putString(KEY_PATH, next)
            .putString(KEY_LABEL, label)
            .apply()
        if (previous != next) clearCursor()
    }

    fun clearCursor() {
        prefs.edit().remove(KEY_CURSOR).apply()
    }

    fun clear() {
        prefs.edit().clear().apply()
    }

    companion object {
        fun normalize(path: String): String {
            val trimmed = path.trim().trim('/')
            return if (trimmed.isEmpty()) "" else "/$trimmed"
        }

        private const val KEY_PATH = "sync_root_path"
        private const val KEY_LABEL = "sync_root_label"
        private const val KEY_CURSOR = "list_cursor"
    }
}

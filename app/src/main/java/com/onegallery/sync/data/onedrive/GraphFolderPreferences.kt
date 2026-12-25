package com.onegallery.sync.data.onedrive

import android.content.Context

/** Pasta raiz escolhida no OneDrive (nuvem) para sync via Microsoft Graph. */
class GraphFolderPreferences(context: Context) {
    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences("onegallery_graph_folder", Context.MODE_PRIVATE)
    private val itemPathFile = java.io.File(appContext.filesDir, "graph_item_paths.txt")
    private val listingCheckpointFile = java.io.File(appContext.filesDir, "graph_listing_checkpoint.txt")

    var syncRootItemId: String?
        get() = prefs.getString(KEY_ITEM_ID, null)
        set(value) = prefs.edit().putString(KEY_ITEM_ID, value).apply()

    /** Caminho relativo à raiz do drive, ex.: `Fotos/MinhaGaleria` (sem barra inicial). */
    var syncRootDrivePath: String?
        get() = prefs.getString(KEY_DRIVE_PATH, null)
        set(value) = prefs.edit().putString(KEY_DRIVE_PATH, value?.trim('/')?.ifBlank { null }).apply()

    var displayLabel: String?
        get() = prefs.getString(KEY_LABEL, null)
        set(value) = prefs.edit().putString(KEY_LABEL, value).apply()

    fun isConfigured(): Boolean = !syncRootItemId.isNullOrBlank()

    fun matchesRoot(itemId: String, driveRelativePath: String): Boolean {
        val path = driveRelativePath.trim('/')
        return syncRootItemId == itemId && syncRootDrivePath?.trim('/') == path
    }

    fun setSyncRoot(itemId: String, driveRelativePath: String, label: String) {
        val previousItem = syncRootItemId
        val previousPath = syncRootDrivePath?.trim('/')
        val nextPath = driveRelativePath.trim('/')
        prefs.edit()
            .putString(KEY_ITEM_ID, itemId)
            .putString(KEY_DRIVE_PATH, nextPath)
            .putString(KEY_LABEL, label)
            .apply()
        if (previousItem != itemId || previousPath != nextPath) {
            clearDriveDeltaLink()
        }
    }

    /** Token @odata.deltaLink do Graph para listagem incremental da pasta de sync. */
    var driveDeltaLink: String?
        get() = prefs.getString(KEY_DRIVE_DELTA_LINK, null)
        set(value) = prefs.edit().putString(KEY_DRIVE_DELTA_LINK, value?.trim()?.ifBlank { null }).apply()

    fun clearDriveDeltaLink() {
        prefs.edit()
            .remove(KEY_DRIVE_DELTA_LINK)
            .apply()
        clearItemPaths()
        clearListingProgress()
    }

    /** A listagem parou no meio. A próxima continua do ponto gravado. */
    var listingIncomplete: Boolean
        get() = prefs.getBoolean(KEY_LISTING_INCOMPLETE, false)
        set(value) = prefs.edit().putBoolean(KEY_LISTING_INCOMPLETE, value).apply()

    var listingNextLink: String?
        get() = prefs.getString(KEY_LISTING_NEXT_LINK, null)
        set(value) = prefs.edit().putString(KEY_LISTING_NEXT_LINK, value?.trim()?.ifBlank { null }).apply()

    var listingWasIncremental: Boolean
        get() = prefs.getBoolean(KEY_LISTING_WAS_INCREMENTAL, false)
        set(value) = prefs.edit().putBoolean(KEY_LISTING_WAS_INCREMENTAL, value).apply()

    var listingDeltaDone: Boolean
        get() = prefs.getBoolean(KEY_LISTING_DELTA_DONE, false)
        set(value) = prefs.edit().putBoolean(KEY_LISTING_DELTA_DONE, value).apply()

    var listingNeedsRecursive: Boolean
        get() = prefs.getBoolean(KEY_LISTING_NEEDS_RECURSIVE, false)
        set(value) = prefs.edit().putBoolean(KEY_LISTING_NEEDS_RECURSIVE, value).apply()

    var listingPendingDeltaLink: String?
        get() = prefs.getString(KEY_LISTING_PENDING_DELTA, null)
        set(value) = prefs.edit().putString(KEY_LISTING_PENDING_DELTA, value?.trim()?.ifBlank { null }).apply()

    var listingDeltaChangeCount: Int
        get() = prefs.getInt(KEY_LISTING_DELTA_CHANGES, 0).coerceAtLeast(0)
        set(value) = prefs.edit().putInt(KEY_LISTING_DELTA_CHANGES, value.coerceAtLeast(0)).apply()

    var listingUnresolvedSkips: Int
        get() = prefs.getInt(KEY_LISTING_UNRESOLVED, 0).coerceAtLeast(0)
        set(value) = prefs.edit().putInt(KEY_LISTING_UNRESOLVED, value.coerceAtLeast(0)).apply()

    fun beginListingProgress(incremental: Boolean, needsRecursive: Boolean) {
        prefs.edit()
            .putBoolean(KEY_LISTING_INCOMPLETE, true)
            .putBoolean(KEY_LISTING_WAS_INCREMENTAL, incremental)
            .putBoolean(KEY_LISTING_DELTA_DONE, false)
            .putBoolean(KEY_LISTING_NEEDS_RECURSIVE, needsRecursive)
            .putInt(KEY_LISTING_DELTA_CHANGES, 0)
            .putInt(KEY_LISTING_UNRESOLVED, 0)
            .remove(KEY_LISTING_NEXT_LINK)
            .remove(KEY_LISTING_PENDING_DELTA)
            .apply()
        clearListingCheckpoint()
    }

    fun clearListingProgress() {
        prefs.edit()
            .putBoolean(KEY_LISTING_INCOMPLETE, false)
            .putBoolean(KEY_LISTING_WAS_INCREMENTAL, false)
            .putBoolean(KEY_LISTING_DELTA_DONE, false)
            .putBoolean(KEY_LISTING_NEEDS_RECURSIVE, false)
            .putInt(KEY_LISTING_DELTA_CHANGES, 0)
            .putInt(KEY_LISTING_UNRESOLVED, 0)
            .remove(KEY_LISTING_NEXT_LINK)
            .remove(KEY_LISTING_PENDING_DELTA)
            .apply()
        clearListingCheckpoint()
    }

    fun saveListingCheckpoint(body: String) {
        listingCheckpointFile.writeText(body)
    }

    fun loadListingCheckpoint(): String? {
        if (!listingCheckpointFile.isFile) return null
        return listingCheckpointFile.readText().ifBlank { null }
    }

    fun clearListingCheckpoint() {
        if (listingCheckpointFile.exists()) listingCheckpointFile.delete()
        listingNextLink = null
    }

    /** Id do OneDrive → caminho dentro da pasta de sync. Pastas e arquivos. */
    fun loadItemPaths(): MutableMap<String, String> {
        if (!itemPathFile.isFile) return mutableMapOf()
        val loaded = mutableMapOf<String, String>()
        itemPathFile.forEachLine { line ->
            val split = line.indexOf('\t')
            if (split <= 0) return@forEachLine
            val id = line.substring(0, split)
            val path = line.substring(split + 1)
            if (id.isNotBlank()) loaded[id] = path
        }
        return loaded
    }

    fun saveItemPaths(paths: Map<String, String>) {
        val body = buildString {
            paths.forEach { (id, path) ->
                if (id.isBlank() || path.contains('\n') || path.contains('\t')) return@forEach
                append(id)
                append('\t')
                append(path)
                append('\n')
            }
        }
        itemPathFile.writeText(body)
    }

    fun clearItemPaths() {
        if (itemPathFile.exists()) itemPathFile.delete()
    }

    /** Última listagem recursiva completa (complemento ao delta). */
    var lastFullRemoteListingAtMs: Long
        get() = prefs.getLong(KEY_LAST_FULL_REMOTE_LISTING_MS, 0L)
        set(value) = prefs.edit().putLong(KEY_LAST_FULL_REMOTE_LISTING_MS, value).apply()

    /** Arquivos vistos na última varredura recursiva da pasta de sync (referência vs índice Room). */
    var lastRecursiveRemoteFileCount: Int
        get() = prefs.getInt(KEY_LAST_RECURSIVE_FILE_COUNT, 0).coerceAtLeast(0)
        set(value) = prefs.edit().putInt(KEY_LAST_RECURSIVE_FILE_COUNT, value.coerceAtLeast(0)).apply()

    fun clear() {
        prefs.edit().clear().apply()
        clearItemPaths()
        clearListingCheckpoint()
    }

    companion object {
        private const val KEY_ITEM_ID = "sync_root_item_id"
        private const val KEY_DRIVE_PATH = "sync_root_drive_path"
        private const val KEY_LABEL = "sync_root_label"
        private const val KEY_DRIVE_DELTA_LINK = "sync_root_drive_delta_link"
        private const val KEY_LAST_FULL_REMOTE_LISTING_MS = "sync_root_last_full_listing_ms"
        private const val KEY_LAST_RECURSIVE_FILE_COUNT = "sync_root_last_recursive_file_count"
        private const val KEY_LISTING_INCOMPLETE = "sync_root_listing_incomplete"
        private const val KEY_LISTING_NEXT_LINK = "sync_root_listing_next_link"
        private const val KEY_LISTING_WAS_INCREMENTAL = "sync_root_listing_was_incremental"
        private const val KEY_LISTING_DELTA_DONE = "sync_root_listing_delta_done"
        private const val KEY_LISTING_NEEDS_RECURSIVE = "sync_root_listing_needs_recursive"
        private const val KEY_LISTING_PENDING_DELTA = "sync_root_listing_pending_delta"
        private const val KEY_LISTING_DELTA_CHANGES = "sync_root_listing_delta_changes"
        private const val KEY_LISTING_UNRESOLVED = "sync_root_listing_unresolved"
    }
}

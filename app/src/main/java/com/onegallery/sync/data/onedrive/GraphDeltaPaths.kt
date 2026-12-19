package com.onegallery.sync.data.onedrive

import com.onegallery.sync.sync.SyncPaths

/**
 * Caminho de um item do delta a partir do pai já conhecido.
 * A raiz de sync tem caminho vazio.
 */
internal fun canonicalPathFromKnownParent(
    itemName: String,
    parentId: String?,
    syncRootId: String,
    pathsByItemId: Map<String, String>,
): String? {
    val name = itemName.trim().trim('/')
    if (name.isEmpty() || parentId.isNullOrBlank()) return null
    val parentPath = when {
        parentId == syncRootId -> ""
        else -> pathsByItemId[parentId] ?: return null
    }
    val raw = if (parentPath.isBlank()) name else "$parentPath/$name"
    return SyncPaths.shortenWhatsAppPath(raw)
}

/** Troca o prefixo de uma pasta e de tudo que está dentro dela. */
internal fun rewriteGraphPathPrefix(
    pathsByItemId: MutableMap<String, String>,
    oldPrefix: String,
    newPrefix: String,
) {
    if (oldPrefix == newPrefix) return
    val updates = pathsByItemId.entries.mapNotNull { (id, path) ->
        val rewritten = rewriteOneGraphPath(path, oldPrefix, newPrefix) ?: return@mapNotNull null
        id to rewritten
    }
    updates.forEach { (id, path) -> pathsByItemId[id] = path }
}

internal fun rewriteOneGraphPath(path: String, oldPrefix: String, newPrefix: String): String? {
    if (path == oldPrefix) return newPrefix
    if (oldPrefix.isEmpty()) return null
    val marker = "$oldPrefix/"
    if (!path.startsWith(marker)) return null
    val rest = path.removePrefix(marker)
    return if (newPrefix.isEmpty()) rest else "$newPrefix/$rest"
}

internal fun removeGraphPathAndChildren(
    pathsByItemId: MutableMap<String, String>,
    removedPath: String,
) {
    if (removedPath.isEmpty()) return
    val marker = "$removedPath/"
    val ids = pathsByItemId.entries
        .filter { it.value == removedPath || it.value.startsWith(marker) }
        .map { it.key }
    ids.forEach { pathsByItemId.remove(it) }
}

/**
 * Listagem recursiva só quando o delta não basta.
 * O dia a dia fica no delta; a varredura completa não volta só porque passaram 24 h.
 */
internal fun shouldRunRecursiveRemoteComplement(
    forceRecursiveComplement: Boolean,
    indexBaselineSize: Int,
    mergedFileCount: Int,
    unresolvedDeltaSkips: Int,
    lastRecursiveRemoteFileCount: Int,
    completedFullListing: Boolean,
): Boolean {
    if (forceRecursiveComplement) return true
    if (!completedFullListing) return true
    if (indexBaselineSize == 0 && mergedFileCount == 0) return true
    if (unresolvedDeltaSkips > 0) return true
    if (lastRecursiveRemoteFileCount > 0 && mergedFileCount + 64 < lastRecursiveRemoteFileCount) {
        return true
    }
    if (indexBaselineSize > 0 &&
        mergedFileCount <= indexBaselineSize &&
        lastRecursiveRemoteFileCount > indexBaselineSize
    ) {
        return true
    }
    return false
}

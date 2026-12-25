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
 * A quantidade de alterações do delta não é o total da pasta, então essa conta
 * sozinha não manda varrer de novo. Item sem caminho ainda pede a varredura.
 */
internal fun shouldRunRecursiveRemoteComplement(
    forceRecursiveComplement: Boolean,
    unresolvedDeltaSkips: Int,
): Boolean {
    if (forceRecursiveComplement) return true
    if (unresolvedDeltaSkips > 0) return true
    return false
}

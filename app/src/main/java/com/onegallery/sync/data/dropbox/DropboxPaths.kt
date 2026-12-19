package com.onegallery.sync.data.dropbox

/**
 * O Dropbox pode devolver em `path_display` o caminho visível na conta
 * (`/Apps/NomeDoApp/Pasta`) enquanto a API espera o caminho a partir da raiz do app (`/Pasta`).
 */
internal object DropboxPaths {
    fun mountPrefix(rootEntries: List<Pair<String, String>>): String {
        val prefixes = rootEntries.mapNotNull { (name, display) ->
            val path = display.trim().trimEnd('/')
            val leaf = name.trim().trim('/')
            if (leaf.isEmpty() || path.isEmpty()) return@mapNotNull null
            val expected = "/$leaf"
            when {
                path.equals(expected, ignoreCase = true) -> null
                path.endsWith("/$leaf", ignoreCase = true) -> path.dropLast(leaf.length + 1)
                else -> null
            }
        }.filter { it.isNotBlank() && it != "/" }.distinctBy { it.lowercase() }
        return prefixes.singleOrNull().orEmpty()
    }

    fun apiPath(pathDisplay: String, mountPrefix: String): String {
        val path = pathDisplay.trim().trimEnd('/')
        if (path.isEmpty() || path == "/") return ""
        val prefix = mountPrefix.trim().trimEnd('/')
        if (prefix.isEmpty()) return if (path.startsWith("/")) path else "/$path"
        return when {
            path.equals(prefix, ignoreCase = true) -> ""
            path.startsWith("$prefix/", ignoreCase = true) -> path.substring(prefix.length)
            path.startsWith("/") -> path
            else -> "/$path"
        }
    }

    fun childPath(parentApiPath: String, name: String): String {
        val parent = DropboxFolderPreferences.normalize(parentApiPath)
        val leaf = name.trim().trim('/')
        return if (parent.isEmpty()) "/$leaf" else "$parent/$leaf"
    }
}

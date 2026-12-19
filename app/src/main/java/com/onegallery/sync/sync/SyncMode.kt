package com.onegallery.sync.sync

enum class SyncMode {
    LOCAL_ONLY,
    /** Pasta Pictures/OneGallerySync — o app OneDrive faz upload automático. */
    ONEDRIVE_LOCAL_MIRROR,
    /** SAF: usuário escolhe pasta na nuvem (quando o seletor mostra OneDrive). */
    ONEDRIVE_FOLDER,
    ONEDRIVE_GRAPH,
    /** Login Dropbox + pasta na nuvem. */
    DROPBOX,
}

fun SyncMode.usesCloudApi(): Boolean =
    this == SyncMode.ONEDRIVE_GRAPH || this == SyncMode.DROPBOX

/** Nome da nuvem nas mensagens de sync. */
fun SyncMode.cloudServiceName(): String = when (this) {
    SyncMode.DROPBOX -> "Dropbox"
    SyncMode.LOCAL_ONLY -> "nuvem"
    else -> "OneDrive"
}

fun SyncMode.syncingMessage(): String = when (this) {
    SyncMode.LOCAL_ONLY -> "Sincronizando a galeria…"
    else -> "Sincronizando com ${cloudServiceName()}…"
}

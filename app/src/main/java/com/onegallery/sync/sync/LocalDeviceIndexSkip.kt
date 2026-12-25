package com.onegallery.sync.sync

/** Data deste arquivo já foi lida. O GPS fica no passo final do sincronismo. */
internal fun localMetadataAlreadyPrepared(
    capturedAtSeconds: Long?,
    localCaptureTimeProbed: Boolean,
): Boolean {
    return (capturedAtSeconds ?: 0L) > 0L || localCaptureTimeProbed
}

/** Arquivo igual ao índice, metadados já lidos e miniatura pronta: o sync não reabre o original. */
internal fun canSkipPreparedLocalDeviceItem(
    unchanged: Boolean,
    metadataPrepared: Boolean,
    needsThumbnail: Boolean,
): Boolean = unchanged && metadataPrepared && !needsThumbnail

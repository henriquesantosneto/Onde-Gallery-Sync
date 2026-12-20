package com.onegallery.sync.sync

/** Data e GPS deste arquivo já foram lidos. Sem coordenada, a leitura anterior já concluiu que o arquivo não tem GPS. */
internal fun localMetadataAlreadyPrepared(
    capturedAtSeconds: Long?,
    localCaptureTimeProbed: Boolean,
    latitude: Double?,
    longitude: Double?,
    localGpsProbed: Boolean,
): Boolean {
    val captureReady = (capturedAtSeconds ?: 0L) > 0L || localCaptureTimeProbed
    val gpsReady = (latitude != null && longitude != null) || localGpsProbed
    return captureReady && gpsReady
}

/** Arquivo igual ao índice, metadados já lidos e miniatura pronta: o sync não reabre o original. */
internal fun canSkipPreparedLocalDeviceItem(
    unchanged: Boolean,
    metadataPrepared: Boolean,
    needsThumbnail: Boolean,
): Boolean = unchanged && metadataPrepared && !needsThumbnail

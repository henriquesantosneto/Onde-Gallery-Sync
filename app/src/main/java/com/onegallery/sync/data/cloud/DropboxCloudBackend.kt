package com.onegallery.sync.data.cloud

import com.onegallery.sync.data.dropbox.DropboxRepository
import java.io.File

class DropboxCloudBackend(
    private val dropboxRepository: DropboxRepository,
) : CloudSyncBackend {
    override val provider: CloudProvider = CloudProvider.DROPBOX

    override suspend fun ensureSession(): Result<Unit> = dropboxRepository.ensureSession()

    override fun syncRootLabel(): String? = dropboxRepository.syncRootLabel()

    override fun isSyncRootConfigured(): Boolean = dropboxRepository.isSyncRootConfigured()

    override suspend fun listRemoteFiles(
        indexBaseline: List<RemoteCloudFile>,
        forceRecursiveComplement: Boolean,
        onListed: (suspend (listedCount: Int, files: List<RemoteCloudFile>) -> Unit)?,
        onRemoved: (suspend (itemIds: List<String>) -> Unit)?,
    ): Result<CloudRemoteListing> {
        val baseline = indexBaseline.map { it.toRemoteDriveFile() }
        val driveListed: (suspend (Int, List<com.onegallery.sync.data.onedrive.RemoteDriveFile>) -> Unit)? =
            onListed?.let { callback ->
                { count, files ->
                    callback(
                        count,
                        files.map { file ->
                            RemoteCloudFile(
                                remoteItemId = file.itemId,
                                name = file.name,
                                canonicalPath = file.canonicalPath,
                                modifiedAtEpoch = file.modifiedAtEpoch,
                                sizeBytes = file.sizeBytes,
                                contentHash = file.quickXorHash,
                                hashKind = if (file.quickXorHash != null) {
                                    RemoteContentHashKind.CONTENT_HASH
                                } else {
                                    RemoteContentHashKind.UNKNOWN
                                },
                            )
                        },
                    )
                }
            }
        return dropboxRepository.listRemoteFiles(
            baseline,
            forceRecursiveComplement,
            driveListed,
            onRemoved,
        ).map { listing ->
            CloudRemoteListing(
                files = listing.files.map { file ->
                    RemoteCloudFile(
                        remoteItemId = file.itemId,
                        name = file.name,
                        canonicalPath = file.canonicalPath,
                        modifiedAtEpoch = file.modifiedAtEpoch,
                        sizeBytes = file.sizeBytes,
                        contentHash = file.quickXorHash,
                        hashKind = if (file.quickXorHash != null) {
                            RemoteContentHashKind.CONTENT_HASH
                        } else {
                            RemoteContentHashKind.UNKNOWN
                        },
                    )
                },
                incremental = listing.incremental,
                deltaChangeCount = listing.deltaChangeCount,
                unresolvedDeltaSkips = listing.unresolvedDeltaSkips,
                supplementalFromRecursive = listing.supplementalFromRecursive,
            )
        }
    }

    override suspend fun uploadLocalFile(
        canonicalPath: String,
        sourceFile: File,
        mimeType: String?,
        onProgress: ((Long, Long?) -> Unit)?,
    ): Result<String> = dropboxRepository.uploadLocalFile(canonicalPath, sourceFile, onProgress)

    override suspend fun downloadToFile(
        remoteItemId: String,
        destination: File,
        onProgress: ((Long, Long?) -> Unit)?,
    ): Result<Unit> = dropboxRepository.downloadToFile(remoteItemId, destination, onProgress)

    override suspend fun downloadItemContentToFile(
        remoteItemId: String,
        destination: File,
    ): Result<Unit> = dropboxRepository.downloadToFile(remoteItemId, destination, onProgress = null)

    override suspend fun deleteRemoteItem(remoteItemId: String): Result<Unit> =
        dropboxRepository.deleteRemoteItem(remoteItemId)
}

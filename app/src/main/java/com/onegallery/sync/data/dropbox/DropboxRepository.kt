package com.onegallery.sync.data.dropbox

import android.content.Context
import com.onegallery.sync.data.local.MediaCaptureTimeResolver
import com.onegallery.sync.data.local.MediaLocation
import com.onegallery.sync.data.local.MediaLocationResolver
import com.onegallery.sync.data.cloud.InFlightHttpCalls
import com.onegallery.sync.data.onedrive.RemoteDriveFile
import com.onegallery.sync.data.onedrive.RemoteDriveListing
import com.onegallery.sync.sync.SyncPaths
import java.io.File
import java.time.Instant
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject

data class DropboxBrowseEntry(
    val path: String,
    val name: String,
    val isFolder: Boolean,
)

class DropboxRepository(
    context: Context,
    private val auth: DropboxAuthManager,
    private val folders: DropboxFolderPreferences,
) {
    private val appContext = context.applicationContext
    private val http = OkHttpClient.Builder()
        .connectTimeout(30, java.util.concurrent.TimeUnit.SECONDS)
        .readTimeout(90, java.util.concurrent.TimeUnit.SECONDS)
        .writeTimeout(90, java.util.concurrent.TimeUnit.SECONDS)
        .callTimeout(120, java.util.concurrent.TimeUnit.SECONDS)
        .build()
    private val inFlightCalls = InFlightHttpCalls()
    private val writeLock = Any()
    @Volatile private var mountPrefix: String? = null
    @Volatile private var stopRequested = false

    fun cancelInFlightCalls() {
        stopRequested = true
        inFlightCalls.cancelAll()
    }

    fun resumeCalls() {
        stopRequested = false
    }

    fun syncRootLabel(): String? = folders.displayLabel

    fun isSyncRootConfigured(): Boolean = folders.isConfigured()

    fun isDifferentSyncRoot(path: String): Boolean =
        folders.isConfigured() && !folders.matchesRoot(path)

    fun setSyncRoot(path: String, label: String) {
        folders.setSyncRoot(path, label)
    }

    fun listingWillResume(): Boolean = folders.listingIncomplete && !folders.cursor.isNullOrBlank()

    fun resetRemoteListingState() {
        folders.clearCursor()
        mountPrefix = null
    }

    suspend fun ensureSession(): Result<Unit> = auth.ensureAccessToken().map { }

    suspend fun listRemoteFiles(
        @Suppress("UNUSED_PARAMETER") indexBaseline: List<RemoteDriveFile>,
        forceFullListing: Boolean,
        onListed: (suspend (listedCount: Int, files: List<RemoteDriveFile>) -> Unit)? = null,
        onRemoved: (suspend (keys: List<String>) -> Unit)? = null,
    ): Result<RemoteDriveListing> = withContext(Dispatchers.IO) {
        try {
            val root = folders.syncRootPath ?: error("Escolha a pasta do Dropbox.")
            ensureMountPrefix()
            val cursor = folders.cursor
            if (folders.listingIncomplete && !cursor.isNullOrBlank()) {
                return@withContext Result.success(fullListing(root, onListed, resume = true))
            }
            if (!forceFullListing && !cursor.isNullOrBlank()) {
                val delta = continueListing(cursor, root, onListed, onRemoved)
                if (delta != null) return@withContext Result.success(delta)
            }
            Result.success(fullListing(root, onListed, resume = false))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Result.failure(error)
        }
    }

    suspend fun uploadLocalFile(
        canonicalPath: String,
        sourceFile: File,
        onProgress: ((Long, Long?) -> Unit)?,
    ): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val remotePath = remotePathFor(canonicalPath)
            if (sourceFile.length() <= SIMPLE_UPLOAD_MAX_BYTES) {
                uploadSimple(remotePath, sourceFile, onProgress)
            } else {
                uploadSession(remotePath, sourceFile, onProgress)
            }
        }
    }

    suspend fun downloadToFile(
        remoteItemId: String,
        destination: File,
        onProgress: ((Long, Long?) -> Unit)?,
    ): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching { downloadContent(remoteItemId, destination, rangeHeader = null, onProgress) }
    }

    suspend fun downloadThumbnailToFile(remoteItemId: String, destination: File): Result<Unit> =
        withContext(Dispatchers.IO) {
            runCatching {
                destination.parentFile?.mkdirs()
                val arg = JSONObject()
                    .put(
                        "resource",
                        JSONObject().put(".tag", "path").put("path", remoteItemId),
                    )
                    .put("format", "jpeg")
                    .put("size", "w256h256")
                    .put("mode", "strict")
                contentCall(
                    url = "https://content.dropboxapi.com/2/files/get_thumbnail_v2",
                    apiArg = arg.toString(),
                    body = null,
                    destination = destination,
                    rangeHeader = null,
                    onProgress = null,
                )
                if (!destination.isFile || destination.length() <= 0L) {
                    error("Dropbox não gerou a miniatura.")
                }
            }
        }

    suspend fun downloadPrefixToFile(
        remoteItemId: String,
        destination: File,
        maxBytes: Long,
    ): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            downloadContent(
                remoteItemId,
                destination,
                rangeHeader = "bytes=0-${(maxBytes - 1).coerceAtLeast(0)}",
                onProgress = null,
            )
        }
    }

    suspend fun deleteRemoteItem(remoteItemId: String): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            rpc("files/delete_v2", JSONObject().put("path", remoteItemId))
            Unit
        }
    }

    suspend fun lookupRemoteFile(canonicalPath: String): Result<RemoteDriveFile?> =
        withContext(Dispatchers.IO) {
            runCatching {
                ensureMountPrefix()
                val json = rpcOrNull(
                    "files/get_metadata",
                    JSONObject().put("path", remotePathFor(canonicalPath)),
                ) ?: return@runCatching null
                fileFromMetadata(json, folders.syncRootPath.orEmpty())
            }
        }

    suspend fun getRemoteFileById(remoteItemId: String, canonicalPath: String): Result<RemoteDriveFile?> =
        withContext(Dispatchers.IO) {
            runCatching {
                ensureMountPrefix()
                val json = rpcOrNull(
                    "files/get_metadata",
                    JSONObject().put("path", remoteItemId),
                ) ?: return@runCatching null
                fileFromMetadata(json, folders.syncRootPath.orEmpty())
                    ?.copy(canonicalPath = canonicalPath)
            }
        }

    suspend fun listFolders(path: String): Result<List<DropboxBrowseEntry>> = withContext(Dispatchers.IO) {
        try {
            val parent = DropboxFolderPreferences.normalize(path)
            if (parent.isNotEmpty()) ensureMountPrefix()
            val entries = mutableListOf<DropboxBrowseEntry>()
            val rootNames = mutableListOf<Pair<String, String>>()
            var cursor: String? = null
            var hasMore = true
            var first = true
            while (hasMore) {
                coroutineContext.ensureActive()
                val json = if (first) {
                    rpc(
                        "files/list_folder",
                        JSONObject()
                            .put("path", parent)
                            .put("recursive", false),
                    )
                } else {
                    rpc("files/list_folder/continue", JSONObject().put("cursor", cursor))
                }
                first = false
                val array = json.optJSONArray("entries") ?: JSONArray()
                for (index in 0 until array.length()) {
                    val entry = array.getJSONObject(index)
                    val name = entry.optString("name")
                    if (parent.isEmpty()) {
                        rootNames += name to entry.optString("path_display").ifBlank { entry.optString("path_lower") }
                    }
                    if (entry.optString(".tag") != "folder") continue
                    entries += DropboxBrowseEntry(
                        path = DropboxPaths.childPath(parent, name),
                        name = name,
                        isFolder = true,
                    )
                }
                cursor = json.optString("cursor")
                hasMore = json.optBoolean("has_more")
            }
            if (parent.isEmpty() && rootNames.isNotEmpty()) {
                mountPrefix = DropboxPaths.mountPrefix(rootNames)
            }
            Result.success(entries.sortedBy { it.name.lowercase() })
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Result.failure(error)
        }
    }

    suspend fun createFolder(parentPath: String, name: String): Result<DropboxBrowseEntry> =
        withContext(Dispatchers.IO) {
            try {
                val parent = DropboxFolderPreferences.normalize(parentPath)
                val folderName = name.trim().trim('/')
                if (folderName.isEmpty() || folderName.contains('/')) {
                    return@withContext Result.failure(IllegalArgumentException("Digite um nome de pasta."))
                }
                ensureMountPrefix()
                val path = DropboxPaths.childPath(parent, folderName)
                val json = try {
                    rpc(
                        "files/create_folder_v2",
                        JSONObject()
                            .put("path", path)
                            .put("autorename", false),
                    )
                } catch (error: DropboxApiException) {
                    if (error.responseBody.contains("conflict/folder") ||
                        error.responseBody.contains("\".tag\": \"folder\"")
                    ) {
                        return@withContext Result.success(
                            DropboxBrowseEntry(path = path, name = folderName, isFolder = true),
                        )
                    }
                    throw error
                }
                val metadata = json.optJSONObject("metadata") ?: json
                Result.success(
                    DropboxBrowseEntry(
                        path = path,
                        name = metadata.optString("name").ifBlank { folderName },
                        isFolder = true,
                    ),
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Result.failure(error)
            }
        }

    fun folderErrorMessage(error: Throwable): String {
        val raw = (error as? DropboxApiException)?.responseBody ?: error.message.orEmpty()
        return when {
            raw.contains("missing_scope") || raw.contains("files.content.write") ->
                "O Dropbox não liberou permissão para criar pastas. Saia da conta e entre de novo."
            raw.contains("conflict") && raw.contains("file") ->
                "Já existe um arquivo com esse nome nesta pasta."
            raw.contains("malformed_path") ->
                "Esse nome de pasta não é aceito pelo Dropbox."
            error is IllegalArgumentException -> raw
            raw.isBlank() -> "Não foi possível criar a pasta no Dropbox."
            else -> "Não foi possível criar a pasta no Dropbox."
        }
    }

    suspend fun probeExifLocation(
        remoteItemId: String,
        locationResolver: MediaLocationResolver,
        fileNameHint: String?,
    ): Result<MediaLocation?> = withContext(Dispatchers.IO) {
        runCatching {
            probeFile(remoteItemId, fileNameHint) { file -> locationResolver.resolveFromFile(file) }
        }
    }

    suspend fun probeExifCaptureTime(
        remoteItemId: String,
        captureResolver: MediaCaptureTimeResolver,
        fileNameHint: String?,
    ): Result<Long?> = withContext(Dispatchers.IO) {
        runCatching {
            probeFile(remoteItemId, fileNameHint) { file -> captureResolver.resolveFromFile(file) }
        }
    }

    suspend fun refreshAccountLabel() {
        runCatching {
            val json = rpc("users/get_current_account", JSONObject())
            val name = json.optJSONObject("name")?.optString("display_name")
            val email = json.optString("email")
            auth.rememberAccountLabel(name?.takeIf { it.isNotBlank() } ?: email.takeIf { it.isNotBlank() })
        }
    }

    private suspend fun fullListing(
        root: String,
        onListed: (suspend (listedCount: Int, files: List<RemoteDriveFile>) -> Unit)? = null,
        resume: Boolean = false,
    ): RemoteDriveListing {
        var listed = 0
        if (!resume) folders.cursor = null
        var cursor: String? = if (resume) folders.cursor else null
        var hasMore = true
        var first = !resume
        var changes = 0
        folders.listingIncomplete = true
        while (hasMore) {
            coroutineContext.ensureActive()
            val json = if (first) {
                rpc(
                    "files/list_folder",
                    JSONObject()
                        .put("path", root)
                        .put("recursive", true)
                        .put("include_deleted", false)
                        .put("limit", DROPBOX_LIST_PAGE_SIZE),
                )
            } else {
                rpc("files/list_folder/continue", JSONObject().put("cursor", cursor))
            }
            first = false
            val pageFiles = mutableListOf<RemoteDriveFile>()
            changes += collectFiles(json, root, pageFiles)
            listed += pageFiles.size
            onListed?.invoke(listed, pageFiles)
            cursor = json.optString("cursor")
            folders.cursor = cursor
            hasMore = json.optBoolean("has_more")
        }
        folders.listingIncomplete = false
        return RemoteDriveListing(
            files = emptyList(),
            incremental = false,
            deltaChangeCount = changes,
        )
    }

    private suspend fun continueListing(
        cursor: String,
        root: String,
        onListed: (suspend (listedCount: Int, files: List<RemoteDriveFile>) -> Unit)? = null,
        onRemoved: (suspend (keys: List<String>) -> Unit)? = null,
    ): RemoteDriveListing? {
        var next = cursor
        var hasMore = true
        var changes = 0
        var listed = 0
        try {
            while (hasMore) {
                coroutineContext.ensureActive()
                val json = rpc(
                    "files/list_folder/continue",
                    JSONObject().put("cursor", next),
                )
                val entries = json.optJSONArray("entries") ?: JSONArray()
                val pageFiles = ArrayList<RemoteDriveFile>()
                val removed = ArrayList<String>()
                for (index in 0 until entries.length()) {
                    val entry = entries.getJSONObject(index)
                    changes++
                    when (entry.optString(".tag")) {
                        "deleted" -> relativePath(entry, root)?.let { removed.add(it) }
                        "file" -> fileFromMetadata(entry, root)?.let { pageFiles.add(it) }
                    }
                }
                next = json.optString("cursor")
                hasMore = json.optBoolean("has_more")
                listed += pageFiles.size
                if (removed.isNotEmpty()) onRemoved?.invoke(removed)
                onListed?.invoke(listed, pageFiles)
                folders.cursor = next
            }
        } catch (failure: DropboxApiException) {
            if (failure.resetCursor) {
                folders.clearCursor()
                return null
            }
            throw failure
        }
        folders.cursor = next
        return RemoteDriveListing(
            files = emptyList(),
            incremental = true,
            deltaChangeCount = changes,
        )
    }

    private fun collectFiles(json: JSONObject, root: String, files: MutableList<RemoteDriveFile>): Int {
        val entries = json.optJSONArray("entries") ?: JSONArray()
        var count = 0
        for (index in 0 until entries.length()) {
            val entry = entries.getJSONObject(index)
            if (entry.optString(".tag") != "file") continue
            fileFromMetadata(entry, root)?.let {
                files += it
                count++
            }
        }
        return count
    }

    private fun fileFromMetadata(entry: JSONObject, root: String): RemoteDriveFile? {
        if (entry.optString(".tag").ifBlank { "file" } != "file" && entry.has(".tag")) {
            if (entry.optString(".tag") != "file") return null
        }
        val relative = relativePath(entry, root) ?: return null
        val modified = entry.optString("server_modified").ifBlank { entry.optString("client_modified") }
        return RemoteDriveFile(
            itemId = entry.optString("id"),
            name = entry.optString("name"),
            canonicalPath = relative,
            modifiedAtEpoch = modified.takeIf { it.isNotBlank() }?.let {
                runCatching { Instant.parse(it).epochSecond }.getOrNull()
            },
            sizeBytes = entry.optLong("size").takeIf { entry.has("size") },
            quickXorHash = DropboxContentHash.normalize(entry.optString("content_hash")),
        )
    }

    private fun relativePath(entry: JSONObject, root: String): String? {
        val display = entry.optString("path_display").ifBlank { entry.optString("path_lower") }
        if (display.isBlank()) return null
        val normalizedRoot = DropboxFolderPreferences.normalize(root)
        val normalizedPath = DropboxPaths.apiPath(display, mountPrefix.orEmpty()).trimEnd('/')
        val relative = if (normalizedRoot.isEmpty()) {
            normalizedPath.trimStart('/')
        } else {
            if (!normalizedPath.startsWith(normalizedRoot, ignoreCase = true)) return null
            normalizedPath.substring(normalizedRoot.length).trimStart('/')
        }
        return relative.takeIf { it.isNotBlank() }
    }

    private fun remotePathFor(canonicalPath: String): String {
        val root = folders.syncRootPath ?: error("Escolha a pasta do Dropbox.")
        val relative = SyncPaths.collapseRepeatedMirrorFolder(
            canonicalPath,
            chosenRoot = root,
        )
        return if (root.isEmpty()) "/$relative" else "$root/$relative"
    }

    private fun ensureMountPrefix() {
        if (mountPrefix != null) return
        val names = mutableListOf<Pair<String, String>>()
        var cursor: String? = null
        var hasMore = true
        var first = true
        while (hasMore) {
            val json = if (first) {
                rpc(
                    "files/list_folder",
                    JSONObject()
                        .put("path", "")
                        .put("recursive", false),
                )
            } else {
                rpc("files/list_folder/continue", JSONObject().put("cursor", cursor))
            }
            first = false
            val array = json.optJSONArray("entries") ?: JSONArray()
            for (index in 0 until array.length()) {
                val entry = array.getJSONObject(index)
                names += entry.optString("name") to
                    entry.optString("path_display").ifBlank { entry.optString("path_lower") }
            }
            cursor = json.optString("cursor")
            hasMore = json.optBoolean("has_more")
        }
        if (names.isNotEmpty()) {
            mountPrefix = DropboxPaths.mountPrefix(names)
        }
    }

    private fun uploadSimple(
        remotePath: String,
        sourceFile: File,
        onProgress: ((Long, Long?) -> Unit)?,
    ): String {
        onProgress?.invoke(0L, sourceFile.length())
        val arg = JSONObject()
            .put("path", remotePath)
            .put("mode", "overwrite")
            .put("mute", true)
        val json = contentJson(
            url = "https://content.dropboxapi.com/2/files/upload",
            apiArg = arg.toString(),
            body = sourceFile.asRequestBody("application/octet-stream".toMediaType()),
        )
        onProgress?.invoke(sourceFile.length(), sourceFile.length())
        return json.optString("id").ifBlank { error("Upload no Dropbox terminou sem id.") }
    }

    private fun uploadSession(
        remotePath: String,
        sourceFile: File,
        onProgress: ((Long, Long?) -> Unit)?,
    ): String {
        val total = sourceFile.length()
        var offset = 0L
        var sessionId: String? = null
        sourceFile.inputStream().buffered().use { input ->
            val buffer = ByteArray(SESSION_CHUNK_BYTES)
            while (offset < total) {
                val read = input.read(buffer)
                if (read <= 0) break
                val chunk = buffer.copyOf(read)
                val last = offset + read >= total
                if (sessionId == null) {
                    val started = contentJson(
                        url = "https://content.dropboxapi.com/2/files/upload_session/start",
                        apiArg = JSONObject().put("close", false).toString(),
                        body = chunk.toRequestBody("application/octet-stream".toMediaType()),
                    )
                    sessionId = started.optString("session_id")
                } else if (!last) {
                    contentCall(
                        url = "https://content.dropboxapi.com/2/files/upload_session/append_v2",
                        apiArg = JSONObject()
                            .put(
                                "cursor",
                                JSONObject().put("session_id", sessionId).put("offset", offset),
                            )
                            .put("close", false)
                            .toString(),
                        body = chunk.toRequestBody("application/octet-stream".toMediaType()),
                        destination = null,
                        rangeHeader = null,
                        onProgress = null,
                    )
                } else {
                    val finished = contentJson(
                        url = "https://content.dropboxapi.com/2/files/upload_session/finish",
                        apiArg = JSONObject()
                            .put(
                                "cursor",
                                JSONObject().put("session_id", sessionId).put("offset", offset),
                            )
                            .put(
                                "commit",
                                JSONObject()
                                    .put("path", remotePath)
                                    .put("mode", "overwrite")
                                    .put("mute", true),
                            )
                            .toString(),
                        body = chunk.toRequestBody("application/octet-stream".toMediaType()),
                    )
                    onProgress?.invoke(total, total)
                    return finished.optString("id").ifBlank { error("Upload no Dropbox terminou sem id.") }
                }
                offset += read
                onProgress?.invoke(offset, total)
            }
        }
        error("Upload no Dropbox não terminou.")
    }

    private fun downloadContent(
        remoteItemId: String,
        destination: File,
        rangeHeader: String?,
        onProgress: ((Long, Long?) -> Unit)?,
    ) {
        destination.parentFile?.mkdirs()
        contentCall(
            url = "https://content.dropboxapi.com/2/files/download",
            apiArg = JSONObject().put("path", remoteItemId).toString(),
            body = null,
            destination = destination,
            rangeHeader = rangeHeader,
            onProgress = onProgress,
        )
    }

    private fun <T> probeFile(
        remoteItemId: String,
        fileNameHint: String?,
        read: (File) -> T?,
    ): T? {
        val suffix = fileNameHint?.substringAfterLast('.', "")?.takeIf { it.isNotBlank() }?.let { ".$it" } ?: ".bin"
        val temp = File.createTempFile("ogs-dbx-exif-", suffix, appContext.cacheDir)
        try {
            downloadContent(remoteItemId, temp, "bytes=0-${EXIF_PROBE_BYTES - 1}", null)
            read(temp)?.let { return it }
            val size = rpcOrNull("files/get_metadata", JSONObject().put("path", remoteItemId))
                ?.optLong("size")
            if (size != null && size > EXIF_PROBE_BYTES) {
                downloadContent(remoteItemId, temp, "bytes=-$EXIF_PROBE_BYTES", null)
                return read(temp)
            }
            return null
        } finally {
            temp.delete()
        }
    }

    private fun rpc(route: String, arg: JSONObject): JSONObject {
        return rpcOrNull(route, arg) ?: error("Dropbox não encontrou o item.")
    }

    private fun rpcOrNull(route: String, arg: JSONObject): JSONObject? {
        return withDropboxRetry {
            val call = {
                val token = tokenBlocking()
                val request = Request.Builder()
                    .url("https://api.dropboxapi.com/2/$route")
                    .header("Authorization", "Bearer $token")
                    .post(arg.toString().toRequestBody("application/json".toMediaType()))
                    .build()
                inFlightCalls.execute(http, request).use { response ->
                    val text = response.body?.string().orEmpty()
                    if (response.code == 409 && text.contains("not_found")) return@use null
                    if (!response.isSuccessful) throw apiError(response.code, text)
                    if (text.isBlank()) JSONObject() else JSONObject(text)
                }
            }
            if (isWriteRoute(route)) synchronized(writeLock) { call() } else call()
        }
    }

    private fun contentJson(url: String, apiArg: String, body: RequestBody?): JSONObject {
        val bytes = contentCall(url, apiArg, body, destination = null, rangeHeader = null, onProgress = null)
        val text = bytes?.decodeToString().orEmpty()
        return if (text.isBlank()) JSONObject() else JSONObject(text)
    }

    private fun contentCall(
        url: String,
        apiArg: String,
        body: RequestBody?,
        destination: File?,
        rangeHeader: String?,
        onProgress: ((Long, Long?) -> Unit)?,
    ): ByteArray? {
        return withDropboxRetry {
            val once = {
                executeUploadOnce(url, apiArg, body, destination, rangeHeader, onProgress)
            }
            if (url.contains("/files/upload")) synchronized(writeLock) { once() } else once()
        }
    }

    private fun executeUploadOnce(
        url: String,
        apiArg: String,
        body: RequestBody?,
        destination: File?,
        rangeHeader: String?,
        onProgress: ((Long, Long?) -> Unit)?,
    ): ByteArray? {
        val token = tokenBlocking()
        val requestBody = body ?: ByteArray(0).toRequestBody(null)
        val builder = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $token")
            .header("Dropbox-API-Arg", asciiApiArg(apiArg))
            .post(requestBody)
        if (rangeHeader != null) builder.header("Range", rangeHeader)
        inFlightCalls.execute(http, builder.build()).use { response ->
            if (!response.isSuccessful) {
                val text = response.body?.string().orEmpty()
                throw apiError(response.code, text)
            }
            val responseBody = response.body ?: error("Dropbox devolveu resposta vazia.")
            if (destination == null) return responseBody.bytes()
            destination.outputStream().use { out ->
                responseBody.byteStream().use { input ->
                    val buffer = ByteArray(64 * 1024)
                    var done = 0L
                    val total = responseBody.contentLength().takeIf { it > 0L }
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        out.write(buffer, 0, read)
                        done += read
                        onProgress?.invoke(done, total)
                    }
                }
            }
            return null
        }
    }

    private fun <T> withDropboxRetry(block: () -> T): T {
        var attempt = 0
        while (true) {
            if (stopRequested) throw CancellationException("Sincronismo cancelado.")
            try {
                return block()
            } catch (error: DropboxApiException) {
                if (!error.rateLimited || attempt >= RATE_LIMIT_RETRIES) throw error
                attempt++
                pauseForRetry(error.retryAfterSeconds ?: 1)
            }
        }
    }

    private fun pauseForRetry(seconds: Int) {
        val waitMs = seconds.coerceIn(1, 20) * 1000L
        val deadline = System.currentTimeMillis() + waitMs
        while (System.currentTimeMillis() < deadline) {
            if (stopRequested) throw CancellationException("Sincronismo cancelado.")
            Thread.sleep(200L)
        }
    }

    private fun isWriteRoute(route: String): Boolean {
        return route.startsWith("files/delete") ||
            route.startsWith("files/create_folder") ||
            route.startsWith("files/move") ||
            route.startsWith("files/copy")
    }

    private fun tokenBlocking(): String {
        return kotlinx.coroutines.runBlocking { auth.ensureAccessToken().getOrThrow() }
    }

    private fun apiError(code: Int, text: String): DropboxApiException {
        val parsed = DropboxApiError.parse(code, text)
        if (!parsed.rateLimited && code != 404) {
            com.onegallery.sync.debug.DebugCrashLog.record(
                "Dropbox",
                parsed.userMessage,
                "HTTP $code\n$text",
            )
        }
        return DropboxApiException(
            message = parsed.userMessage,
            resetCursor = text.contains("reset"),
            responseBody = text,
            rateLimited = parsed.rateLimited,
            retryAfterSeconds = parsed.retryAfterSeconds,
        )
    }

    companion object {
        private const val SIMPLE_UPLOAD_MAX_BYTES = 8L * 1024L * 1024L
        private const val SESSION_CHUNK_BYTES = 8 * 1024 * 1024
        private const val EXIF_PROBE_BYTES = 512 * 1024L
        private const val RATE_LIMIT_RETRIES = 6
        private const val DROPBOX_LIST_PAGE_SIZE = 2000

        fun asciiApiArg(json: String): String = buildString(json.length) {
            json.forEach { ch ->
                if (ch.code in 0x20..0x7e) append(ch) else append("\\u%04x".format(ch.code))
            }
        }
    }
}

class DropboxApiException(
    override val message: String,
    val resetCursor: Boolean,
    val responseBody: String = message,
    val rateLimited: Boolean = false,
    val retryAfterSeconds: Int? = null,
) : Exception(message)

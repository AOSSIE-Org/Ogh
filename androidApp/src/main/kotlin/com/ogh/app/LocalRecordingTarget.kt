package org.aossie.ogh

import android.content.ContentValues
import android.content.Context
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.os.StatFs
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.system.Os
import androidx.annotation.RequiresApi
import androidx.core.net.toUri
import com.ogh.shared.domain.RecordingPolicy
import com.ogh.shared.domain.StorageCheck
import com.pedro.library.base.recording.RecordController
import com.pedro.library.util.AndroidMuxerRecordController
import java.io.File
import java.io.FileDescriptor
import java.nio.ByteBuffer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

interface LocalRecordingListener {
    fun onRecordingStarted(notice: String? = null)
    fun onRecordingStopped(saved: Boolean, message: String?)
    fun onRecordingError(message: String, partialSaved: Boolean)
}

/**
 * Delegating [RecordController] that supports file-descriptor output and blocks
 * frame forwarding until the underlying muxer has been created by [startRecord].
 */
internal class FdAwareRecordController(
    private val delegate: RecordController = AndroidMuxerRecordController(),
) : RecordController by delegate {
    @Volatile
    private var pendingFd: FileDescriptor? = null

    @Volatile
    private var muxerReady = false

    @Volatile
    private var hasVideoFormat = false

    @Volatile
    private var hasAudioFormat = false

    fun setPendingFileDescriptor(fd: FileDescriptor?) {
        pendingFd = fd
    }

    override fun setVideoFormat(videoFormat: android.media.MediaFormat) {
        hasVideoFormat = true
        delegate.setVideoFormat(videoFormat)
    }

    override fun setAudioFormat(audioFormat: android.media.MediaFormat) {
        hasAudioFormat = true
        delegate.setAudioFormat(audioFormat)
    }

    override fun resetFormats() {
        hasVideoFormat = false
        hasAudioFormat = false
        delegate.resetFormats()
    }

    override fun recordVideo(videoBuffer: ByteBuffer, videoInfo: android.media.MediaCodec.BufferInfo) {
        if (!muxerReady) return
        delegate.recordVideo(videoBuffer, videoInfo)
    }

    override fun recordAudio(audioBuffer: ByteBuffer, audioInfo: android.media.MediaCodec.BufferInfo) {
        if (!muxerReady) return
        delegate.recordAudio(audioBuffer, audioInfo)
    }

    override fun startRecord(
        path: String,
        listener: RecordController.Listener?,
        tracks: RecordController.RecordTracks,
    ) {
        val fd = pendingFd
        pendingFd = null
        muxerReady = false

        val guardedListener = listener?.let { GuardedListener(it, tracks) }
        try {
            if (fd != null) {
                delegate.startRecord(fd, guardedListener, tracks)
            } else {
                delegate.startRecord(path, guardedListener, tracks)
            }
            muxerReady = true
        } catch (error: Throwable) {
            muxerReady = false
            throw error
        }

        if (guardedListener?.deferredAudioRecording == true) {
            listener.onStatusChange(RecordController.Status.RECORDING)
        }
    }

    override fun stopRecord() {
        muxerReady = false
        delegate.stopRecord()
    }

    private fun hasRequiredFormats(tracks: RecordController.RecordTracks): Boolean = when (tracks) {
        RecordController.RecordTracks.ALL -> hasVideoFormat && hasAudioFormat
        RecordController.RecordTracks.VIDEO -> hasVideoFormat
        RecordController.RecordTracks.AUDIO -> hasAudioFormat
    }

    private inner class GuardedListener(
        private val target: RecordController.Listener,
        private val tracks: RecordController.RecordTracks,
    ) : RecordController.Listener {
        @Volatile
        var deferredAudioRecording = false

        override fun onStatusChange(status: RecordController.Status) {
            if (status == RecordController.Status.RECORDING) {
                if (!hasRequiredFormats(tracks)) {
                    target.onError(IllegalStateException("Recording track format is not configured"))
                    return
                }
                if (!muxerReady) {
                    if (tracks == RecordController.RecordTracks.AUDIO) {
                        // Audio-only init() runs synchronously at the end of startRecordImp after muxer creation.
                        deferredAudioRecording = true
                        return
                    }
                    target.onError(IllegalStateException("Recorder entered RECORDING before muxer was ready"))
                    return
                }
            }
            target.onStatusChange(status)
        }

        override fun onError(e: Exception?) {
            target.onError(e)
        }
    }
}

internal interface RecordingDescriptor {
    val fileDescriptor: FileDescriptor?
    val statSize: Long
    fun close()
}

private class ParcelRecordingDescriptor(
    private val pfd: ParcelFileDescriptor,
) : RecordingDescriptor {
    override val fileDescriptor: FileDescriptor
        get() = pfd.fileDescriptor

    override val statSize: Long
        get() = runCatching { pfd.statSize }.getOrDefault(-1L)

    override fun close() {
        pfd.close()
    }
}

internal class LocalRecordingHandle(
    val descriptor: RecordingDescriptor?,
    val mediaStoreUri: String?,
    val safUri: String?,
    val legacyFile: File?,
    val stagingFile: File? = null,
    val filePath: String,
    val displayName: String,
    val folderUri: String?,
    val storageCheckUnmeasured: Boolean = false,
    @Volatile var hasMuxedFrames: Boolean = false,
) {
    val fileDescriptor: FileDescriptor?
        get() = descriptor?.fileDescriptor

    fun withoutOpenFd(): LocalRecordingHandle = LocalRecordingHandle(
        descriptor = null,
        mediaStoreUri = mediaStoreUri,
        safUri = safUri,
        legacyFile = legacyFile,
        stagingFile = stagingFile,
        filePath = filePath,
        displayName = displayName,
        folderUri = folderUri,
        storageCheckUnmeasured = storageCheckUnmeasured,
        hasMuxedFrames = hasMuxedFrames,
    )
}

internal sealed interface FinalizeResult {
    data object Saved : FinalizeResult
    data object Discarded : FinalizeResult
    data class PublicationFailed(val handle: LocalRecordingHandle, val reason: String) : FinalizeResult
}

internal sealed interface TerminalRecordingOutcome {
    data class Stopped(val saved: Boolean, val message: String?) : TerminalRecordingOutcome
    data class Error(val message: String, val partialSaved: Boolean) : TerminalRecordingOutcome
}

internal class PendingPublicationQueue {
    private val lock = Any()
    private val pending = mutableListOf<LocalRecordingHandle>()
    private val retrying = mutableSetOf<LocalRecordingHandle>()

    fun recordIfFailed(result: FinalizeResult) {
        if (result !is FinalizeResult.PublicationFailed) return
        synchronized(lock) {
            if (pending.none { it === result.handle }) {
                pending.add(result.handle)
            }
        }
    }

    fun acquireRetryBatch(): List<LocalRecordingHandle> = synchronized(lock) {
        pending.filter { it !in retrying }.also { retrying.addAll(it) }
    }

    fun finishRetry(handle: LocalRecordingHandle, saved: Boolean) {
        synchronized(lock) {
            retrying.remove(handle)
            if (saved) {
                pending.removeAll { it === handle }
            }
        }
    }

    fun snapshotPending(): List<LocalRecordingHandle> = synchronized(lock) { pending.toList() }
}

internal interface RecordingStorageBridge {
    fun probeSafDirectoryBytes(folderUri: String): Long?
    fun probeFileDescriptorBytes(fd: FileDescriptor): Long?
    fun availableBytesForDirectory(dir: File): Long
    fun primaryMoviesAvailableBytes(): Long
    fun legacyMoviesOghDirectory(): File
    fun stagingDirectory(): File
    fun createSafDocument(folderUri: String, fileName: String, mimeType: String): String
    fun openSafDescriptor(uri: String): RecordingDescriptor
    fun createMediaStoreVideo(
        fileName: String,
        mimeType: String,
        relativeDir: String,
    ): Pair<String, RecordingDescriptor>
    fun clearMediaStorePending(uri: String): Int
    fun copyFileToSaf(source: File, destinationUri: String): Long
    fun scanLegacyFile(file: File, mimeType: String)
    fun deleteMediaStore(uri: String)
    fun deleteSafDocument(uri: String)
}

private class AndroidRecordingStorageBridge(context: Context) : RecordingStorageBridge {
    private val appContext = context.applicationContext

    override fun probeSafDirectoryBytes(folderUri: String): Long? {
        var descriptor: ParcelFileDescriptor? = null
        return try {
            val treeUri = folderUri.toUri()
            val docUri = DocumentsContract.buildDocumentUriUsingTree(
                treeUri,
                DocumentsContract.getTreeDocumentId(treeUri),
            )
            descriptor = appContext.contentResolver.openFileDescriptor(docUri, "r") ?: return null
            val stat = Os.fstatvfs(descriptor.fileDescriptor)
            stat.f_bavail * stat.f_bsize
        } catch (_: Throwable) {
            null
        } finally {
            runCatching { descriptor?.close() }
        }
    }

    override fun probeFileDescriptorBytes(fd: FileDescriptor): Long? = runCatching {
        val stat = Os.fstatvfs(fd)
        stat.f_bavail * stat.f_bsize
    }.getOrNull()

    override fun availableBytesForDirectory(dir: File): Long = runCatching {
        StatFs(dir.path).availableBytes
    }.getOrDefault(0L)

    @Suppress("DEPRECATION")
    override fun primaryMoviesAvailableBytes(): Long = runCatching {
        val moviesDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES)
        val probeDir = if (moviesDir.exists()) moviesDir else Environment.getExternalStorageDirectory()
        StatFs(probeDir.path).availableBytes
    }.getOrDefault(0L)

    @Suppress("DEPRECATION")
    override fun legacyMoviesOghDirectory(): File {
        val moviesDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES)
        return File(moviesDir, LocalRecordingStorage.OGH_DIRECTORY)
    }

    override fun stagingDirectory(): File =
        File(appContext.cacheDir, LocalRecordingStorage.STAGING_DIRECTORY)

    override fun createSafDocument(folderUri: String, fileName: String, mimeType: String): String {
        val resolver = appContext.contentResolver
        val treeUri = folderUri.toUri()
        val parentDocUri = DocumentsContract.buildDocumentUriUsingTree(
            treeUri,
            DocumentsContract.getTreeDocumentId(treeUri),
        )
        return DocumentsContract.createDocument(resolver, parentDocUri, mimeType, fileName)?.toString()
            ?: error("Could not create recording file in selected folder")
    }

    @android.annotation.SuppressLint("Recycle") // Ownership transfers to ParcelRecordingDescriptor.
    override fun openSafDescriptor(uri: String): RecordingDescriptor {
        val pfd = appContext.contentResolver.openFileDescriptor(uri.toUri(), "rw")
            ?: error("Could not open recording file")
        return ParcelRecordingDescriptor(pfd)
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    override fun createMediaStoreVideo(
        fileName: String,
        mimeType: String,
        relativeDir: String,
    ): Pair<String, RecordingDescriptor> {
        val resolver = appContext.contentResolver
        val collection = MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, fileName)
            put(MediaStore.Video.Media.MIME_TYPE, mimeType)
            put(MediaStore.Video.Media.RELATIVE_PATH, relativeDir)
            put(MediaStore.Video.Media.IS_PENDING, 1)
        }
        val uri = resolver.insert(collection, values)
            ?: error("Could not create MediaStore recording entry")

        val pfd = runCatching {
            resolver.openFileDescriptor(uri, "rw")
                ?: error("Could not open MediaStore recording descriptor")
        }.getOrElse { error ->
            runCatching { resolver.delete(uri, null, null) }
            throw error
        }
        return uri.toString() to ParcelRecordingDescriptor(pfd)
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    override fun clearMediaStorePending(uri: String): Int {
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.IS_PENDING, 0)
        }
        return appContext.contentResolver.update(uri.toUri(), values, null, null)
    }

    override fun copyFileToSaf(source: File, destinationUri: String): Long {
        var totalBytes = 0L
        appContext.contentResolver.openOutputStream(destinationUri.toUri(), "w")?.use { out ->
            source.inputStream().use { input ->
                val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                while (true) {
                    val read = input.read(buffer)
                    if (read <= 0) break
                    out.write(buffer, 0, read)
                    totalBytes += read
                }
            }
            out.flush()
        } ?: error("Could not open selected folder output stream")
        return totalBytes
    }

    override fun scanLegacyFile(file: File, mimeType: String) {
        MediaScannerConnection.scanFile(
            appContext,
            arrayOf(file.absolutePath),
            arrayOf(mimeType),
            null,
        )
    }

    override fun deleteMediaStore(uri: String) {
        runCatching { appContext.contentResolver.delete(uri.toUri(), null, null) }
    }

    override fun deleteSafDocument(uri: String) {
        runCatching { DocumentsContract.deleteDocument(appContext.contentResolver, uri.toUri()) }
    }
}

internal object LocalRecordingStorage {
    const val OGH_DIRECTORY = "Ogh"
    const val STAGING_DIRECTORY = "ogh_recordings"
    const val LOW_STORAGE_REASON = "Low storage"
    private const val MP4_MIME_TYPE = "video/mp4"
    private const val MAX_LEGACY_FILENAME_ATTEMPTS = 1_000
    const val UNMEASURED_STORAGE_NOTICE = "Recording — free space check unavailable for selected folder"

    fun resolveTerminalOutcome(
        result: FinalizeResult,
        reason: String?,
        isError: Boolean,
    ): TerminalRecordingOutcome = when (result) {
        is FinalizeResult.Saved -> {
            if (isError) {
                val message = if (reason == LOW_STORAGE_REASON) {
                    "Low storage — partial recording saved"
                } else {
                    reason ?: "Local recording failed"
                }
                TerminalRecordingOutcome.Error(message = message, partialSaved = true)
            } else {
                TerminalRecordingOutcome.Stopped(saved = true, message = reason)
            }
        }
        is FinalizeResult.Discarded -> {
            if (isError) {
                val message = if (reason == LOW_STORAGE_REASON) {
                    "Low storage — no video recorded"
                } else {
                    reason ?: "Local recording failed"
                }
                TerminalRecordingOutcome.Error(message = message, partialSaved = false)
            } else {
                TerminalRecordingOutcome.Stopped(saved = false, message = reason)
            }
        }
        is FinalizeResult.PublicationFailed -> {
            val failureMessage = if (reason != null) "$reason (${result.reason})" else result.reason
            TerminalRecordingOutcome.Error(message = failureMessage, partialSaved = false)
        }
    }

    fun checkStartStorage(
        bridge: RecordingStorageBridge,
        folderUri: String?,
    ): StorageCheck = if (folderUri != null) {
        bridge.probeSafDirectoryBytes(folderUri)
            ?.let(StorageCheck::Available)
            ?: StorageCheck.Unmeasured
    } else {
        StorageCheck.Available(bridge.primaryMoviesAvailableBytes())
    }

    fun checkActiveRecordingStorage(
        context: Context,
        handle: LocalRecordingHandle,
    ): StorageCheck = checkActiveRecordingStorage(AndroidRecordingStorageBridge(context), handle)

    fun checkActiveRecordingStorage(
        bridge: RecordingStorageBridge,
        handle: LocalRecordingHandle,
    ): StorageCheck {
        if (handle.folderUri == null) {
            return StorageCheck.Available(bridge.primaryMoviesAvailableBytes())
        }

        if (handle.stagingFile != null) {
            val stagingDir = handle.stagingFile.parentFile ?: bridge.stagingDirectory()
            val stagingBytes = bridge.availableBytesForDirectory(stagingDir)
            if (!RecordingPolicy.hasSufficientSpaceWhileRecording(stagingBytes)) {
                return StorageCheck.Available(stagingBytes)
            }
        }

        val safBytes = handle.fileDescriptor?.let(bridge::probeFileDescriptorBytes)
            ?: bridge.probeSafDirectoryBytes(handle.folderUri)
        return safBytes?.let(StorageCheck::Available) ?: StorageCheck.Unmeasured
    }

    fun openRecordingHandle(
        context: Context,
        folderUri: String?,
        sdkInt: Int = Build.VERSION.SDK_INT,
        timestamp: String = currentTimestamp(),
    ): Result<LocalRecordingHandle> = openRecordingHandle(
        bridge = AndroidRecordingStorageBridge(context),
        folderUri = folderUri,
        sdkInt = sdkInt,
        timestamp = timestamp,
    )

    fun openRecordingHandle(
        bridge: RecordingStorageBridge,
        folderUri: String?,
        sdkInt: Int = Build.VERSION.SDK_INT,
        timestamp: String = currentTimestamp(),
    ): Result<LocalRecordingHandle> = runCatching {
        val startCheck = checkStartStorage(bridge, folderUri)
        if (!RecordingPolicy.hasSufficientSpaceForStart(startCheck)) {
            error(
                if (folderUri != null) {
                    "Not enough free storage space in selected folder"
                } else {
                    "Not enough free storage space to record"
                },
            )
        }

        val fileName = RecordingPolicy.buildFileName(timestamp)
        when {
            folderUri != null && sdkInt >= Build.VERSION_CODES.O ->
                openSafDescriptorHandle(bridge, folderUri, fileName, startCheck)
            folderUri != null ->
                openSafStagedHandle(bridge, folderUri, fileName, startCheck)
            sdkInt >= Build.VERSION_CODES.Q ->
                openMediaStoreHandle(bridge, fileName)
            else ->
                openLegacyFileHandle(bridge, timestamp)
        }
    }

    fun finalizeRecordingHandle(
        context: Context,
        handle: LocalRecordingHandle,
        sdkInt: Int = Build.VERSION.SDK_INT,
    ): FinalizeResult = finalizeRecordingHandle(
        bridge = AndroidRecordingStorageBridge(context),
        handle = handle,
        sdkInt = sdkInt,
    )

    fun finalizeRecordingHandle(
        bridge: RecordingStorageBridge,
        handle: LocalRecordingHandle,
        sdkInt: Int = Build.VERSION.SDK_INT,
    ): FinalizeResult {
        val fdSize = runCatching { handle.descriptor?.statSize ?: -1L }.getOrDefault(-1L)
        runCatching { handle.descriptor?.close() }

        val fileSize = when {
            handle.legacyFile != null -> handle.legacyFile.length()
            handle.stagingFile != null -> handle.stagingFile.length()
            fdSize >= 0L -> fdSize
            else -> if (handle.hasMuxedFrames) 1L else 0L
        }
        val keepRecording = handle.hasMuxedFrames && fileSize > 0L

        if (!keepRecording) {
            deleteHandleTarget(bridge, handle)
            return FinalizeResult.Discarded
        }

        return publishRecordingHandle(bridge, handle, sdkInt)
    }

    fun publishRecordingHandle(
        context: Context,
        handle: LocalRecordingHandle,
        sdkInt: Int = Build.VERSION.SDK_INT,
    ): FinalizeResult = publishRecordingHandle(
        bridge = AndroidRecordingStorageBridge(context),
        handle = handle,
        sdkInt = sdkInt,
    )

    fun publishRecordingHandle(
        bridge: RecordingStorageBridge,
        handle: LocalRecordingHandle,
        sdkInt: Int = Build.VERSION.SDK_INT,
    ): FinalizeResult {
        if (handle.mediaStoreUri != null && sdkInt >= Build.VERSION_CODES.Q) {
            val updateResult = runCatching { bridge.clearMediaStorePending(handle.mediaStoreUri) }
            val updatedRows = updateResult.getOrNull() ?: 0
            if (updateResult.isFailure || updatedRows <= 0) {
                return FinalizeResult.PublicationFailed(
                    handle = handle.withoutOpenFd(),
                    reason = "Could not publish recording to MediaStore",
                )
            }
        } else if (handle.stagingFile != null && handle.safUri != null) {
            val expectedLength = handle.stagingFile.length()
            val copyResult = runCatching { bridge.copyFileToSaf(handle.stagingFile, handle.safUri) }
            val copiedBytes = copyResult.getOrNull() ?: 0L
            if (copyResult.isFailure || copiedBytes <= 0L || copiedBytes < expectedLength) {
                return FinalizeResult.PublicationFailed(
                    handle = handle.withoutOpenFd(),
                    reason = "Could not save recording to selected folder",
                )
            }
            runCatching { if (handle.stagingFile.exists()) handle.stagingFile.delete() }
        } else if (handle.legacyFile != null) {
            bridge.scanLegacyFile(handle.legacyFile, MP4_MIME_TYPE)
        }
        return FinalizeResult.Saved
    }

    private fun openSafDescriptorHandle(
        bridge: RecordingStorageBridge,
        folderUri: String,
        fileName: String,
        initialCheck: StorageCheck,
    ): LocalRecordingHandle {
        val createdUri = bridge.createSafDocument(folderUri, fileName, MP4_MIME_TYPE)
        val descriptor = runCatching {
            bridge.openSafDescriptor(createdUri)
        }.getOrElse { error ->
            bridge.deleteSafDocument(createdUri)
            throw error
        }

        var unmeasured = initialCheck is StorageCheck.Unmeasured
        if (unmeasured) {
            val fdBytes = descriptor.fileDescriptor?.let(bridge::probeFileDescriptorBytes)
            if (fdBytes != null) {
                unmeasured = false
                if (!RecordingPolicy.hasSufficientSpaceForStart(fdBytes)) {
                    runCatching { descriptor.close() }
                    bridge.deleteSafDocument(createdUri)
                    error("Not enough free storage space in selected folder")
                }
            }
        }

        return LocalRecordingHandle(
            descriptor = descriptor,
            mediaStoreUri = null,
            safUri = createdUri,
            legacyFile = null,
            filePath = createdUri,
            displayName = fileName,
            folderUri = folderUri,
            storageCheckUnmeasured = unmeasured,
        )
    }

    private fun openSafStagedHandle(
        bridge: RecordingStorageBridge,
        folderUri: String,
        fileName: String,
        initialCheck: StorageCheck,
    ): LocalRecordingHandle {
        val stagingDir = bridge.stagingDirectory()
        if (!stagingDir.exists() && !stagingDir.mkdirs()) {
            error("Could not create staging directory for recording")
        }
        val stagingBytes = bridge.availableBytesForDirectory(stagingDir)
        if (!RecordingPolicy.hasSufficientSpaceForStart(stagingBytes)) {
            error("Not enough free storage space to record")
        }

        val createdUri = bridge.createSafDocument(folderUri, fileName, MP4_MIME_TYPE)
        val stagingFile = runCatching {
            File.createTempFile("Ogh_stage_", ".mp4", stagingDir)
        }.getOrElse { error ->
            bridge.deleteSafDocument(createdUri)
            throw error
        }

        return LocalRecordingHandle(
            descriptor = null,
            mediaStoreUri = null,
            safUri = createdUri,
            legacyFile = null,
            stagingFile = stagingFile,
            filePath = stagingFile.absolutePath,
            displayName = fileName,
            folderUri = folderUri,
            storageCheckUnmeasured = initialCheck is StorageCheck.Unmeasured,
        )
    }

    private fun openMediaStoreHandle(
        bridge: RecordingStorageBridge,
        fileName: String,
    ): LocalRecordingHandle {
        val relativeDir = "${Environment.DIRECTORY_MOVIES}/$OGH_DIRECTORY"
        val (uri, descriptor) = bridge.createMediaStoreVideo(fileName, MP4_MIME_TYPE, relativeDir)
        return LocalRecordingHandle(
            descriptor = descriptor,
            mediaStoreUri = uri,
            safUri = null,
            legacyFile = null,
            filePath = uri,
            displayName = fileName,
            folderUri = null,
        )
    }

    private fun openLegacyFileHandle(
        bridge: RecordingStorageBridge,
        timestamp: String,
    ): LocalRecordingHandle {
        val oghDir = bridge.legacyMoviesOghDirectory()
        if (!oghDir.exists() && !oghDir.mkdirs()) {
            error("Could not create Movies/$OGH_DIRECTORY directory")
        }
        val file = reserveUniqueLegacyFile(oghDir, timestamp)
        return LocalRecordingHandle(
            descriptor = null,
            mediaStoreUri = null,
            safUri = null,
            legacyFile = file,
            filePath = file.absolutePath,
            displayName = file.name,
            folderUri = null,
        )
    }

    fun reserveUniqueLegacyFile(oghDir: File, timestamp: String): File {
        for (attempt in 0 until MAX_LEGACY_FILENAME_ATTEMPTS) {
            val candidate = File(oghDir, RecordingPolicy.buildFileName(timestamp, attempt))
            if (candidate.createNewFile()) {
                return candidate
            }
        }
        error("Could not reserve a unique recording file")
    }

    private fun deleteHandleTarget(bridge: RecordingStorageBridge, handle: LocalRecordingHandle) {
        handle.mediaStoreUri?.let(bridge::deleteMediaStore)
        handle.safUri?.let(bridge::deleteSafDocument)
        handle.legacyFile?.let { file -> runCatching { if (file.exists()) file.delete() } }
        handle.stagingFile?.let { file -> runCatching { if (file.exists()) file.delete() } }
    }

    private fun currentTimestamp(): String =
        SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
}

package org.aossie.ogh

import android.content.ContentValues
import android.content.Context
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.os.StatFs
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.system.Os
import android.system.OsConstants
import androidx.annotation.RequiresApi
import androidx.core.content.edit
import androidx.core.net.toUri
import com.ogh.shared.domain.RecordingPolicy
import com.ogh.shared.domain.StorageCheck
import com.pedro.library.base.recording.RecordController
import com.pedro.library.util.AndroidMuxerRecordController
import org.json.JSONArray
import org.json.JSONObject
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

    @Volatile
    private var activeTracks: RecordController.RecordTracks = RecordController.RecordTracks.ALL

    @Volatile
    private var onFirstSampleWritten: (() -> Unit)? = null

    @Volatile
    private var sampleNotificationSent = false

    fun setPendingFileDescriptor(fd: FileDescriptor?) {
        pendingFd = fd
    }

    fun setOnFirstSampleWritten(callback: (() -> Unit)?) {
        onFirstSampleWritten = callback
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
        if (!sampleNotificationSent &&
            videoInfo.size > 0 &&
            (videoInfo.flags and android.media.MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0
        ) {
            sampleNotificationSent = true
            onFirstSampleWritten?.invoke()
        }
    }

    override fun recordAudio(audioBuffer: ByteBuffer, audioInfo: android.media.MediaCodec.BufferInfo) {
        if (!muxerReady) return
        delegate.recordAudio(audioBuffer, audioInfo)
        if (!sampleNotificationSent &&
            activeTracks == RecordController.RecordTracks.AUDIO &&
            audioInfo.size > 0 &&
            (audioInfo.flags and android.media.MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0
        ) {
            sampleNotificationSent = true
            onFirstSampleWritten?.invoke()
        }
    }

    override fun startRecord(
        path: String,
        listener: RecordController.Listener?,
        tracks: RecordController.RecordTracks,
    ) {
        val fd = pendingFd
        pendingFd = null
        muxerReady = false
        activeTracks = tracks
        sampleNotificationSent = false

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
        sampleNotificationSent = false
        onFirstSampleWritten = null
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
    data class FinalizationFailed(val reason: String) : FinalizeResult
    data class PublicationFailed(val handle: LocalRecordingHandle, val reason: String) : FinalizeResult
}

internal sealed interface TerminalRecordingOutcome {
    data class Stopped(val saved: Boolean, val message: String?) : TerminalRecordingOutcome
    data class Error(val message: String, val partialSaved: Boolean) : TerminalRecordingOutcome
}

internal interface PendingPublicationStore {
    fun load(): List<LocalRecordingHandle>
    fun save(handles: List<LocalRecordingHandle>)
}

internal object PendingPublicationJsonCodec {
    fun encode(handles: List<LocalRecordingHandle>): String {
        val array = JSONArray()
        handles.forEach { handle ->
            array.put(
                JSONObject().apply {
                    put("mediaStoreUri", handle.mediaStoreUri)
                    put("safUri", handle.safUri)
                    put("stagingPath", handle.stagingFile?.absolutePath)
                    put("filePath", handle.filePath)
                    put("displayName", handle.displayName)
                    put("folderUri", handle.folderUri)
                    put("hasMuxedFrames", handle.hasMuxedFrames)
                },
            )
        }
        return array.toString()
    }

    fun decode(
        raw: String,
        fileExists: (File) -> Boolean = File::exists,
    ): List<LocalRecordingHandle> = runCatching {
        val array = JSONArray(raw)
        buildList {
            for (i in 0 until array.length()) {
                val obj = array.optJSONObject(i) ?: continue
                val stagingFile = obj.nullableString("stagingPath")?.let(::File)
                val mediaStoreUri = obj.nullableString("mediaStoreUri")
                val safUri = obj.nullableString("safUri")
                if (stagingFile != null && !fileExists(stagingFile)) continue
                if (mediaStoreUri == null && (safUri == null || stagingFile == null)) continue
                add(
                    LocalRecordingHandle(
                        descriptor = null,
                        mediaStoreUri = mediaStoreUri,
                        safUri = safUri,
                        legacyFile = null,
                        stagingFile = stagingFile,
                        filePath = obj.nullableString("filePath")
                            ?: stagingFile?.absolutePath
                            ?: mediaStoreUri.orEmpty(),
                        displayName = obj.nullableString("displayName") ?: "recording.mp4",
                        folderUri = obj.nullableString("folderUri"),
                        hasMuxedFrames = obj.optBoolean("hasMuxedFrames", true),
                    ),
                )
            }
        }
    }.getOrDefault(emptyList())

    private fun JSONObject.nullableString(key: String): String? =
        if (has(key) && !isNull(key)) getString(key).takeIf(String::isNotBlank) else null
}

internal class SharedPrefsPendingPublicationStore(context: Context) : PendingPublicationStore {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    override fun load(): List<LocalRecordingHandle> {
        val raw = prefs.getString(KEY_PENDING, null) ?: return emptyList()
        return PendingPublicationJsonCodec.decode(raw)
    }

    override fun save(handles: List<LocalRecordingHandle>) {
        prefs.edit {
            if (handles.isEmpty()) {
                remove(KEY_PENDING)
            } else {
                putString(KEY_PENDING, PendingPublicationJsonCodec.encode(handles))
            }
        }
    }

    private companion object {
        const val PREFS_NAME = "ogh_pending_publications"
        const val KEY_PENDING = "pending_handles_v1"
    }
}

internal class PendingPublicationQueue(
    private val store: PendingPublicationStore? = null,
) {
    private val lock = Any()
    private val pending = mutableListOf<LocalRecordingHandle>()
    private val retrying = mutableSetOf<LocalRecordingHandle>()

    init {
        store?.load()?.let { loaded ->
            pending.addAll(loaded)
        }
    }

    fun recordIfFailed(result: FinalizeResult) {
        if (result !is FinalizeResult.PublicationFailed) return
        val snapshot = synchronized(lock) {
            if (pending.none { it === result.handle || sameTarget(it, result.handle) }) {
                pending.add(result.handle)
            }
            pending.toList()
        }
        store?.save(snapshot)
    }

    fun acquireRetryBatch(): List<LocalRecordingHandle> = synchronized(lock) {
        pending.filter { it !in retrying }.also { retrying.addAll(it) }
    }

    fun finishRetry(handle: LocalRecordingHandle, remove: Boolean) {
        val snapshot = synchronized(lock) {
            retrying.remove(handle)
            if (remove) {
                pending.removeAll { it === handle || sameTarget(it, handle) }
                pending.toList()
            } else {
                null
            }
        }
        if (snapshot != null) {
            store?.save(snapshot)
        }
    }

    fun hasPendingForFolder(folderUri: String): Boolean = synchronized(lock) {
        pending.any { it.folderUri == folderUri }
    }

    fun snapshotPending(): List<LocalRecordingHandle> = synchronized(lock) { pending.toList() }

    private fun sameTarget(a: LocalRecordingHandle, b: LocalRecordingHandle): Boolean =
        (a.mediaStoreUri != null && a.mediaStoreUri == b.mediaStoreUri) ||
            (a.safUri != null && a.safUri == b.safUri)
}

internal interface RecordingStorageBridge {
    fun probeSafDirectoryBytes(folderUri: String): Long?
    fun probeFileDescriptorBytes(fd: FileDescriptor): Long?
    fun isDescriptorSeekable(descriptor: RecordingDescriptor): Boolean = true
    fun validatePlayableMp4(handle: LocalRecordingHandle): Boolean = true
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

    override fun isDescriptorSeekable(descriptor: RecordingDescriptor): Boolean {
        val fd = descriptor.fileDescriptor ?: return false
        return runCatching {
            Os.lseek(fd, 0L, OsConstants.SEEK_CUR)
            true
        }.getOrDefault(false)
    }

    override fun validatePlayableMp4(handle: LocalRecordingHandle): Boolean {
        val extractor = MediaExtractor()
        var pfd: ParcelFileDescriptor? = null
        return try {
            when {
                handle.legacyFile != null -> extractor.setDataSource(handle.legacyFile.absolutePath)
                handle.stagingFile != null -> extractor.setDataSource(handle.stagingFile.absolutePath)
                handle.safUri != null -> {
                    pfd = appContext.contentResolver.openFileDescriptor(handle.safUri.toUri(), "r")
                        ?: return false
                    extractor.setDataSource(pfd.fileDescriptor)
                }
                handle.mediaStoreUri != null -> {
                    pfd = appContext.contentResolver.openFileDescriptor(handle.mediaStoreUri.toUri(), "r")
                        ?: return false
                    extractor.setDataSource(pfd.fileDescriptor)
                }
                else -> return false
            }

            var selectedTrack = -1
            for (i in 0 until extractor.trackCount) {
                val mime = extractor.getTrackFormat(i).getString(MediaFormat.KEY_MIME)
                if (mime?.startsWith("video/") == true) {
                    selectedTrack = i
                    break
                }
                if (selectedTrack < 0 && mime?.startsWith("audio/") == true) {
                    selectedTrack = i
                }
            }
            if (selectedTrack < 0) return false
            extractor.selectTrack(selectedTrack)
            extractor.sampleTime >= 0L
        } catch (_: Throwable) {
            false
        } finally {
            runCatching { extractor.release() }
            runCatching { pfd?.close() }
        }
    }

    override fun stagingDirectory(): File =
        File(appContext.filesDir, LocalRecordingStorage.STAGING_DIRECTORY)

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
        val uri = destinationUri.toUri()
        val stream = runCatching { appContext.contentResolver.openOutputStream(uri, "wt") }
            .getOrElse { error ->
                if (error is IllegalArgumentException || error is UnsupportedOperationException) {
                    appContext.contentResolver.openOutputStream(uri, "w")
                } else {
                    throw error
                }
            }
            ?: error("Could not open selected folder output stream")

        stream.use { out ->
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
        }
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
        is FinalizeResult.FinalizationFailed -> {
            val failureMessage = if (reason != null) "$reason (${result.reason})" else result.reason
            TerminalRecordingOutcome.Error(message = failureMessage, partialSaved = false)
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

        if (!bridge.validatePlayableMp4(handle)) {
            deleteHandleTarget(bridge, handle)
            return FinalizeResult.FinalizationFailed("Could not finalize MP4 recording")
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
            if (!handle.stagingFile.exists()) {
                bridge.deleteSafDocument(handle.safUri)
                return FinalizeResult.FinalizationFailed("Staged recording file is no longer available")
            }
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
            runCatching { bridge.scanLegacyFile(handle.legacyFile, MP4_MIME_TYPE) }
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
        }.getOrElse {
            bridge.deleteSafDocument(createdUri)
            return openSafStagedHandle(bridge, folderUri, fileName, initialCheck)
        }

        if (!bridge.isDescriptorSeekable(descriptor)) {
            runCatching { descriptor.close() }
            bridge.deleteSafDocument(createdUri)
            return openSafStagedHandle(bridge, folderUri, fileName, initialCheck)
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

    fun cleanupOrphanedStagingFiles(
        context: Context,
        retainedHandles: List<LocalRecordingHandle>,
    ) = cleanupOrphanedStagingFiles(
        bridge = AndroidRecordingStorageBridge(context),
        retainedHandles = retainedHandles,
    )

    fun cleanupOrphanedStagingFiles(
        bridge: RecordingStorageBridge,
        retainedHandles: List<LocalRecordingHandle>,
    ) {
        val stagingDir = bridge.stagingDirectory()
        if (!stagingDir.exists()) return
        val retainedPaths = retainedHandles.mapNotNull { it.stagingFile?.absolutePath }.toSet()
        stagingDir.listFiles()?.forEach { file ->
            if (file.isFile && file.name.startsWith("Ogh_stage_") && file.absolutePath !in retainedPaths) {
                runCatching { file.delete() }
            }
        }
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

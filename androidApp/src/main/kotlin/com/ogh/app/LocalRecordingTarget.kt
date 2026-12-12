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
import com.pedro.library.base.recording.RecordController
import com.pedro.library.util.AndroidMuxerRecordController
import java.io.File
import java.io.FileDescriptor
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

interface LocalRecordingListener {
    fun onRecordingStarted()
    fun onRecordingStopped(saved: Boolean, message: String?)
    fun onRecordingError(message: String, partialSaved: Boolean)
}

internal class FdAwareRecordController(
    private val delegate: AndroidMuxerRecordController = AndroidMuxerRecordController(),
) : RecordController by delegate {
    @Volatile
    private var pendingFd: FileDescriptor? = null

    fun setPendingFileDescriptor(fd: FileDescriptor?) {
        pendingFd = fd
    }

    override fun startRecord(
        path: String,
        listener: RecordController.Listener?,
        tracks: RecordController.RecordTracks,
    ) {
        val fd = pendingFd
        pendingFd = null
        if (fd != null) {
            delegate.startRecord(fd, listener, tracks)
        } else {
            delegate.startRecord(path, listener, tracks)
        }
    }
}

internal class LocalRecordingHandle(
    val pfd: ParcelFileDescriptor?,
    val mediaStoreUri: Uri?,
    val safUri: Uri?,
    val legacyFile: File?,
    val filePath: String,
    val displayName: String,
    val folderUri: String?,
    @Volatile var hasMuxedFrames: Boolean = false,
) {
    val fileDescriptor: FileDescriptor?
        get() = pfd?.fileDescriptor
}

internal object LocalRecordingStorage {
    private const val OGH_DIRECTORY = "Ogh"
    private const val MP4_MIME_TYPE = "video/mp4"

    fun availableStorageBytes(context: Context, folderUri: String?): Long {
        if (folderUri != null) {
            runCatching {
                val treeUri = folderUri.toUri()
                val docUri = DocumentsContract.buildDocumentUriUsingTree(
                    treeUri,
                    DocumentsContract.getTreeDocumentId(treeUri),
                )
                val pfd = context.contentResolver.openFileDescriptor(docUri, "r")
                if (pfd != null) {
                    try {
                        val stat = Os.fstatvfs(pfd.fileDescriptor)
                        return stat.f_bavail * stat.f_bsize
                    } finally {
                        pfd.close()
                    }
                }
            }
        }
        return runCatching {
            val moviesDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES)
            val probeDir = if (moviesDir.exists()) moviesDir else Environment.getExternalStorageDirectory()
            StatFs(probeDir.path).availableBytes
        }.getOrDefault(0L)
    }

    fun openRecordingHandle(context: Context, folderUri: String?): Result<LocalRecordingHandle> = runCatching {
        val available = availableStorageBytes(context, folderUri)
        if (!RecordingPolicy.hasSufficientSpaceForStart(available)) {
            error("Not enough free storage space to record")
        }

        val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val fileName = RecordingPolicy.buildFileName(timestamp)

        if (folderUri != null) {
            openSafHandle(context, folderUri, fileName)
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            openMediaStoreHandle(context, fileName)
        } else {
            openLegacyFileHandle(fileName)
        }
    }

    fun finalizeRecordingHandle(context: Context, handle: LocalRecordingHandle): Boolean {
        val fdSize = runCatching { handle.pfd?.statSize ?: -1L }.getOrDefault(-1L)
        runCatching { handle.pfd?.close() }

        val fileSize = when {
            handle.legacyFile != null -> handle.legacyFile.length()
            fdSize >= 0L -> fdSize
            else -> if (handle.hasMuxedFrames) 1L else 0L
        }
        val keepRecording = handle.hasMuxedFrames && fileSize > 0L

        if (!keepRecording) {
            deleteHandleTarget(context, handle)
            return false
        }

        if (handle.mediaStoreUri != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            runCatching {
                val values = ContentValues().apply {
                    put(MediaStore.Video.Media.IS_PENDING, 0)
                }
                context.contentResolver.update(handle.mediaStoreUri, values, null, null)
            }
        } else if (handle.legacyFile != null) {
            MediaScannerConnection.scanFile(
                context,
                arrayOf(handle.legacyFile.absolutePath),
                arrayOf(MP4_MIME_TYPE),
                null,
            )
        }
        return true
    }

    private fun openSafHandle(
        context: Context,
        folderUri: String,
        fileName: String,
    ): LocalRecordingHandle {
        val resolver = context.contentResolver
        val treeUri = folderUri.toUri()
        val parentDocUri = DocumentsContract.buildDocumentUriUsingTree(
            treeUri,
            DocumentsContract.getTreeDocumentId(treeUri),
        )
        val createdUri = DocumentsContract.createDocument(resolver, parentDocUri, MP4_MIME_TYPE, fileName)
            ?: error("Could not create recording file in selected folder")

        val pfd = runCatching {
            resolver.openFileDescriptor(createdUri, "rw")
                ?: error("Could not open recording file")
        }.getOrElse { error ->
            runCatching { DocumentsContract.deleteDocument(resolver, createdUri) }
            throw error
        }

        return LocalRecordingHandle(
            pfd = pfd,
            mediaStoreUri = null,
            safUri = createdUri,
            legacyFile = null,
            filePath = createdUri.toString(),
            displayName = fileName,
            folderUri = folderUri,
        )
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    private fun openMediaStoreHandle(context: Context, fileName: String): LocalRecordingHandle {
        val resolver = context.contentResolver
        val collection = MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, fileName)
            put(MediaStore.Video.Media.MIME_TYPE, MP4_MIME_TYPE)
            put(MediaStore.Video.Media.RELATIVE_PATH, "${Environment.DIRECTORY_MOVIES}/$OGH_DIRECTORY")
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

        return LocalRecordingHandle(
            pfd = pfd,
            mediaStoreUri = uri,
            safUri = null,
            legacyFile = null,
            filePath = uri.toString(),
            displayName = fileName,
            folderUri = null,
        )
    }

    @Suppress("DEPRECATION")
    private fun openLegacyFileHandle(fileName: String): LocalRecordingHandle {
        val moviesDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES)
        val oghDir = File(moviesDir, OGH_DIRECTORY)
        if (!oghDir.exists() && !oghDir.mkdirs()) {
            error("Could not create Movies/$OGH_DIRECTORY directory")
        }
        val file = File(oghDir, fileName)
        return LocalRecordingHandle(
            pfd = null,
            mediaStoreUri = null,
            safUri = null,
            legacyFile = file,
            filePath = file.absolutePath,
            displayName = fileName,
            folderUri = null,
        )
    }

    private fun deleteHandleTarget(context: Context, handle: LocalRecordingHandle) {
        val resolver = context.contentResolver
        handle.mediaStoreUri?.let { uri -> runCatching { resolver.delete(uri, null, null) } }
        handle.safUri?.let { uri -> runCatching { DocumentsContract.deleteDocument(resolver, uri) } }
        handle.legacyFile?.let { file -> runCatching { if (file.exists()) file.delete() } }
    }
}

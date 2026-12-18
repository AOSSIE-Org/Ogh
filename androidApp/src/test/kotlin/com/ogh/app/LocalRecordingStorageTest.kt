package org.aossie.ogh

import com.ogh.shared.domain.RecordingPolicy
import com.ogh.shared.domain.StorageCheck
import java.io.File
import java.io.FileDescriptor
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LocalRecordingStorageTest {

    @Test
    fun reserveUniqueLegacyFile_preventsTimestampCollisionOverwrite() {
        val dir = Files.createTempDirectory("ogh-legacy-test").toFile()
        try {
            val first = LocalRecordingStorage.reserveUniqueLegacyFile(dir, "20261215_120000")
            val second = LocalRecordingStorage.reserveUniqueLegacyFile(dir, "20261215_120000")
            val third = LocalRecordingStorage.reserveUniqueLegacyFile(dir, "20261215_120000")

            assertEquals("Ogh_20261215_120000.mp4", first.name)
            assertEquals("Ogh_20261215_120000_1.mp4", second.name)
            assertEquals("Ogh_20261215_120000_2.mp4", third.name)
            assertNotEquals(first.absolutePath, second.absolutePath)
            assertTrue(first.exists() && second.exists() && third.exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun safSelectedFolder_belowApi26_usesStagingFileAndExportsOnFinalize() {
        val root = Files.createTempDirectory("ogh-saf-stage").toFile()
        try {
            val bridge = FakeRecordingStorageBridge(root).apply {
                safDirectoryBytes = RecordingPolicy.MIN_START_FREE_BYTES + 1_000L
                stagingDirBytes = RecordingPolicy.MIN_START_FREE_BYTES + 1_000L
            }

            val handle = LocalRecordingStorage.openRecordingHandle(
                bridge = bridge,
                folderUri = "content://tree/custom",
                sdkInt = 25,
                timestamp = "20261215_120000",
            ).getOrThrow()

            assertNull(handle.fileDescriptor)
            val stagingFile = assertNotNull(handle.stagingFile)
            assertTrue(stagingFile.exists())
            assertEquals(stagingFile.absolutePath, handle.filePath)

            stagingFile.writeBytes(byteArrayOf(1, 2, 3, 4))
            handle.hasMuxedFrames = true

            val result = LocalRecordingStorage.finalizeRecordingHandle(bridge, handle, sdkInt = 25)
            assertEquals(FinalizeResult.Saved, result)
            assertFalse(stagingFile.exists())
            assertEquals(listOf(1, 2, 3, 4), bridge.exportedSafData[handle.safUri]?.map { it.toInt() })
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun safSelectedFolder_belowApi26_retainsStagingHandleWhenExportFailsAndRetries() {
        val root = Files.createTempDirectory("ogh-saf-retry").toFile()
        try {
            val bridge = FakeRecordingStorageBridge(root).apply {
                safDirectoryBytes = RecordingPolicy.MIN_START_FREE_BYTES + 1_000L
                stagingDirBytes = RecordingPolicy.MIN_START_FREE_BYTES + 1_000L
                failSafCopy = true
            }

            val handle = LocalRecordingStorage.openRecordingHandle(
                bridge = bridge,
                folderUri = "content://tree/custom",
                sdkInt = 24,
                timestamp = "20261215_120000",
            ).getOrThrow()

            val stagingFile = assertNotNull(handle.stagingFile)
            stagingFile.writeBytes(byteArrayOf(9, 8, 7))
            handle.hasMuxedFrames = true

            val failed = LocalRecordingStorage.finalizeRecordingHandle(bridge, handle, sdkInt = 24)
            assertTrue(failed is FinalizeResult.PublicationFailed)
            assertTrue(stagingFile.exists())

            bridge.failSafCopy = false
            val retried = LocalRecordingStorage.publishRecordingHandle(bridge, failed.handle, sdkInt = 24)
            assertEquals(FinalizeResult.Saved, retried)
            assertFalse(stagingFile.exists())
            assertEquals(listOf(9, 8, 7), bridge.exportedSafData[handle.safUri]?.map { it.toInt() })
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun safSelectedFolder_unmeasuredDoesNotFallbackToLowPrimaryVolume() {
        val root = Files.createTempDirectory("ogh-saf-unmeasured").toFile()
        try {
            val bridge = FakeRecordingStorageBridge(root).apply {
                safDirectoryBytes = null
                fdBytes = null
                primaryBytes = 100L // Very low primary storage must NOT block or stop SAF folder.
            }

            val handle = LocalRecordingStorage.openRecordingHandle(
                bridge = bridge,
                folderUri = "content://tree/sd",
                sdkInt = 30,
                timestamp = "20261215_120000",
            ).getOrThrow()

            assertTrue(handle.storageCheckUnmeasured)
            val activeCheck = LocalRecordingStorage.checkActiveRecordingStorage(bridge, handle)
            assertEquals(StorageCheck.Unmeasured, activeCheck)
            assertTrue(RecordingPolicy.hasSufficientSpaceWhileRecording(activeCheck))

            // Empty recording with no muxed frames must delete the SAF document.
            val discarded = LocalRecordingStorage.finalizeRecordingHandle(bridge, handle, sdkInt = 30)
            assertEquals(FinalizeResult.Discarded, discarded)
            assertTrue(handle.safUri in bridge.deletedSafUris)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun mediaStorePublication_handlesZeroRowsAndExceptionsAndSupportsRetry() {
        val root = Files.createTempDirectory("ogh-mediastore").toFile()
        try {
            val bridge = FakeRecordingStorageBridge(root).apply {
                primaryBytes = RecordingPolicy.MIN_START_FREE_BYTES + 1_000L
                mediaStoreUpdateRows = 0
            }

            val handle = LocalRecordingStorage.openRecordingHandle(
                bridge = bridge,
                folderUri = null,
                sdkInt = 34,
                timestamp = "20261215_120000",
            ).getOrThrow()
            handle.hasMuxedFrames = true
            (handle.descriptor as FakeDescriptor).size = 256L

            val zeroRowsResult = LocalRecordingStorage.finalizeRecordingHandle(bridge, handle, sdkInt = 34)
            assertTrue(zeroRowsResult is FinalizeResult.PublicationFailed)
            assertFalse(handle.mediaStoreUri in bridge.deletedMediaStoreUris)

            bridge.mediaStoreUpdateRows = 1
            bridge.failMediaStoreUpdate = true
            val exceptionResult = LocalRecordingStorage.publishRecordingHandle(
                bridge,
                zeroRowsResult.handle,
                sdkInt = 34,
            )
            assertTrue(exceptionResult is FinalizeResult.PublicationFailed)

            bridge.failMediaStoreUpdate = false
            val retrySuccess = LocalRecordingStorage.publishRecordingHandle(
                bridge,
                exceptionResult.handle,
                sdkInt = 34,
            )
            assertEquals(FinalizeResult.Saved, retrySuccess)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun pendingPublicationQueue_retainsEarlierFailedPublicationAcrossLaterRecordings() {
        val queue = PendingPublicationQueue()
        val handleA = LocalRecordingHandle(
            descriptor = null,
            mediaStoreUri = "content://media/external/video/1",
            safUri = null,
            legacyFile = null,
            filePath = "content://media/external/video/1",
            displayName = "A.mp4",
            folderUri = null,
        )
        val handleB = LocalRecordingHandle(
            descriptor = null,
            mediaStoreUri = "content://media/external/video/2",
            safUri = null,
            legacyFile = null,
            filePath = "content://media/external/video/2",
            displayName = "B.mp4",
            folderUri = null,
        )

        queue.recordIfFailed(FinalizeResult.PublicationFailed(handleA, "fail A"))
        queue.recordIfFailed(FinalizeResult.Saved)
        queue.recordIfFailed(FinalizeResult.Discarded)
        assertEquals(listOf(handleA), queue.snapshotPending())

        // Retry batch marks handleA in-flight; a second retry batch won't duplicate it.
        val firstBatch = queue.acquireRetryBatch()
        assertEquals(listOf(handleA), firstBatch)
        assertTrue(queue.acquireRetryBatch().isEmpty())

        // Retry of A still fails; recording B succeeds or fails independently without erasing A.
        queue.finishRetry(handleA, remove = false)
        queue.recordIfFailed(FinalizeResult.PublicationFailed(handleB, "fail B"))
        assertEquals(listOf(handleA, handleB), queue.snapshotPending())

        // Succeeding B removes only B and keeps A retryable.
        val secondBatch = queue.acquireRetryBatch()
        assertEquals(listOf(handleA, handleB), secondBatch)
        queue.finishRetry(handleA, remove = false)
        queue.finishRetry(handleB, remove = true)
        assertEquals(listOf(handleA), queue.snapshotPending())
    }

    @Test
    fun resolveTerminalOutcome_distinguishesPartialSaveDiscardedAndPublicationFailureOnLowStorage() {
        val handle = LocalRecordingHandle(
            descriptor = null,
            mediaStoreUri = "content://media/external/video/1",
            safUri = null,
            legacyFile = null,
            filePath = "content://media/external/video/1",
            displayName = "A.mp4",
            folderUri = null,
        )

        val savedLowStorage = LocalRecordingStorage.resolveTerminalOutcome(
            result = FinalizeResult.Saved,
            reason = LocalRecordingStorage.LOW_STORAGE_REASON,
            isError = true,
        )
        assertEquals(
            TerminalRecordingOutcome.Error("Low storage — partial recording saved", partialSaved = true),
            savedLowStorage,
        )

        val discardedLowStorage = LocalRecordingStorage.resolveTerminalOutcome(
            result = FinalizeResult.Discarded,
            reason = LocalRecordingStorage.LOW_STORAGE_REASON,
            isError = true,
        )
        assertEquals(
            TerminalRecordingOutcome.Error("Low storage — no video recorded", partialSaved = false),
            discardedLowStorage,
        )

        val pubFailedLowStorage = LocalRecordingStorage.resolveTerminalOutcome(
            result = FinalizeResult.PublicationFailed(handle, "Could not publish recording to MediaStore"),
            reason = LocalRecordingStorage.LOW_STORAGE_REASON,
            isError = true,
        )
        assertEquals(
            TerminalRecordingOutcome.Error(
                "Low storage (Could not publish recording to MediaStore)",
                partialSaved = false,
            ),
            pubFailedLowStorage,
        )
    }

    @Test
    fun unfinalizedCorruptMp4AfterSamplesWritten_isDeletedAndNotReportedSaved() {
        val root = Files.createTempDirectory("ogh-corrupt-mp4").toFile()
        try {
            val bridge = FakeRecordingStorageBridge(root).apply {
                primaryBytes = RecordingPolicy.MIN_START_FREE_BYTES + 1_000L
                validMp4 = false
            }

            val handle = LocalRecordingStorage.openRecordingHandle(
                bridge = bridge,
                folderUri = null,
                sdkInt = 34,
                timestamp = "20261215_120000",
            ).getOrThrow()
            handle.hasMuxedFrames = true
            (handle.descriptor as FakeDescriptor).size = 4096L

            val result = LocalRecordingStorage.finalizeRecordingHandle(bridge, handle, sdkInt = 34)
            assertTrue(result is FinalizeResult.FinalizationFailed)
            assertTrue(handle.mediaStoreUri in bridge.deletedMediaStoreUris)

            val outcome = LocalRecordingStorage.resolveTerminalOutcome(
                result = result,
                reason = LocalRecordingStorage.LOW_STORAGE_REASON,
                isError = true,
            )
            assertEquals(
                TerminalRecordingOutcome.Error(
                    "Low storage (Could not finalize MP4 recording)",
                    partialSaved = false,
                ),
                outcome,
            )
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun nonSeekableSafDescriptor_fallsBackToStagingFileAndExports() {
        val root = Files.createTempDirectory("ogh-nonseekable-saf").toFile()
        try {
            val bridge = FakeRecordingStorageBridge(root).apply {
                safDirectoryBytes = RecordingPolicy.MIN_START_FREE_BYTES + 1_000L
                stagingDirBytes = RecordingPolicy.MIN_START_FREE_BYTES + 1_000L
                seekableDescriptor = false
            }

            val handle = LocalRecordingStorage.openRecordingHandle(
                bridge = bridge,
                folderUri = "content://tree/cloud",
                sdkInt = 33,
                timestamp = "20261215_120000",
            ).getOrThrow()

            assertNull(handle.fileDescriptor)
            val stagingFile = assertNotNull(handle.stagingFile)
            assertTrue(bridge.deletedSafUris.isNotEmpty())
            stagingFile.writeBytes(byteArrayOf(7, 6, 5))
            handle.hasMuxedFrames = true

            val result = LocalRecordingStorage.finalizeRecordingHandle(bridge, handle, sdkInt = 33)
            assertEquals(FinalizeResult.Saved, result)
            assertFalse(stagingFile.exists())
            assertEquals(listOf(7, 6, 5), bridge.exportedSafData[handle.safUri]?.map { it.toInt() })
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun pendingPublicationQueue_persistsAcrossInstancesAndTracksFolderGrantNeed() {
        val store = InMemoryPendingPublicationStore()
        val handle = LocalRecordingHandle(
            descriptor = null,
            mediaStoreUri = null,
            safUri = "content://tree/custom/doc_1",
            legacyFile = null,
            stagingFile = File("/tmp/stage_1.mp4"),
            filePath = "/tmp/stage_1.mp4",
            displayName = "Ogh_1.mp4",
            folderUri = "content://tree/custom",
        )

        val queue1 = PendingPublicationQueue(store)
        queue1.recordIfFailed(FinalizeResult.PublicationFailed(handle, "export failed"))
        assertTrue(queue1.hasPendingForFolder("content://tree/custom"))

        val queue2 = PendingPublicationQueue(store)
        assertTrue(queue2.hasPendingForFolder("content://tree/custom"))
        val batch = queue2.acquireRetryBatch()
        assertEquals(1, batch.size)
        queue2.finishRetry(batch.single(), remove = true)
        assertFalse(queue2.hasPendingForFolder("content://tree/custom"))
        assertTrue(store.load().isEmpty())
    }

    @Test
    fun publishRecordingHandle_missingStagingFileReturnsFinalizationFailedAndCleansSafDoc() {
        val root = Files.createTempDirectory("ogh-missing-stage").toFile()
        try {
            val bridge = FakeRecordingStorageBridge(root)
            val missingFile = File(root, "cache/ogh_recordings/deleted.mp4")
            val handle = LocalRecordingHandle(
                descriptor = null,
                mediaStoreUri = null,
                safUri = "content://tree/custom/doc_orphan",
                legacyFile = null,
                stagingFile = missingFile,
                filePath = missingFile.absolutePath,
                displayName = "Ogh_missing.mp4",
                folderUri = "content://tree/custom",
            )

            val result = LocalRecordingStorage.publishRecordingHandle(bridge, handle, sdkInt = 25)
            assertTrue(result is FinalizeResult.FinalizationFailed)
            assertTrue("content://tree/custom/doc_orphan" in bridge.deletedSafUris)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun cleanupOrphanedStagingFiles_deletesOnlyUnreferencedStagingFiles() {
        val root = Files.createTempDirectory("ogh-orphan-stage").toFile()
        try {
            val bridge = FakeRecordingStorageBridge(root)
            val stagingDir = bridge.stagingDirectory().apply { mkdirs() }
            val retained = File(stagingDir, "Ogh_stage_retained.mp4").apply { writeBytes(byteArrayOf(1)) }
            val orphan = File(stagingDir, "Ogh_stage_orphan.mp4").apply { writeBytes(byteArrayOf(2)) }
            val handle = LocalRecordingHandle(
                descriptor = null,
                mediaStoreUri = null,
                safUri = "content://tree/custom/doc_1",
                legacyFile = null,
                stagingFile = retained,
                filePath = retained.absolutePath,
                displayName = "Ogh_retained.mp4",
                folderUri = "content://tree/custom",
            )

            LocalRecordingStorage.cleanupOrphanedStagingFiles(bridge, listOf(handle))
            assertTrue(retained.exists())
            assertFalse(orphan.exists())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun pendingPublicationJsonCodec_roundTripsAndFiltersMissingFilesAndCorruptJson() {
        val root = Files.createTempDirectory("ogh-pending-codec").toFile()
        try {
            val existingStage = File(root, "stage_exists.mp4").apply { writeBytes(byteArrayOf(1, 2)) }
            val missingStage = File(root, "stage_missing.mp4")
            val handles = listOf(
                LocalRecordingHandle(
                    descriptor = null,
                    mediaStoreUri = "content://media/external/video/9",
                    safUri = null,
                    legacyFile = null,
                    filePath = "content://media/external/video/9",
                    displayName = "Ogh_ms.mp4",
                    folderUri = null,
                ),
                LocalRecordingHandle(
                    descriptor = null,
                    mediaStoreUri = null,
                    safUri = "content://tree/custom/doc_1",
                    legacyFile = null,
                    stagingFile = existingStage,
                    filePath = existingStage.absolutePath,
                    displayName = "Ogh_saf.mp4",
                    folderUri = "content://tree/custom",
                ),
                LocalRecordingHandle(
                    descriptor = null,
                    mediaStoreUri = null,
                    safUri = "content://tree/custom/doc_2",
                    legacyFile = null,
                    stagingFile = missingStage,
                    filePath = missingStage.absolutePath,
                    displayName = "Ogh_gone.mp4",
                    folderUri = "content://tree/custom",
                ),
            )

            val encoded = PendingPublicationJsonCodec.encode(handles)
            val decoded = PendingPublicationJsonCodec.decode(encoded)
            assertEquals(2, decoded.size)
            assertEquals("content://media/external/video/9", decoded[0].mediaStoreUri)
            assertNull(decoded[0].folderUri)
            assertEquals(existingStage.absolutePath, decoded[1].stagingFile?.absolutePath)
            assertEquals("content://tree/custom", decoded[1].folderUri)

            assertTrue(PendingPublicationJsonCodec.decode("not json").isEmpty())
        } finally {
            root.deleteRecursively()
        }
    }

    private class InMemoryPendingPublicationStore : PendingPublicationStore {
        private var stored: List<LocalRecordingHandle> = emptyList()
        override fun load(): List<LocalRecordingHandle> = stored
        override fun save(handles: List<LocalRecordingHandle>) {
            stored = handles
        }
    }

    private class FakeDescriptor(var size: Long = 0L) : RecordingDescriptor {
        var closed = false
        override val fileDescriptor: FileDescriptor = FileDescriptor()
        override val statSize: Long get() = size
        override fun close() {
            closed = true
        }
    }

    private class FakeRecordingStorageBridge(private val root: File) : RecordingStorageBridge {
        var safDirectoryBytes: Long? = null
        var fdBytes: Long? = null
        var primaryBytes: Long = 100L * 1024L * 1024L
        var stagingDirBytes: Long = 100L * 1024L * 1024L
        var mediaStoreUpdateRows: Int = 1
        var failMediaStoreUpdate: Boolean = false
        var failSafCopy: Boolean = false
        var seekableDescriptor: Boolean = true
        var validMp4: Boolean = true

        val deletedMediaStoreUris = mutableListOf<String>()
        val deletedSafUris = mutableListOf<String>()
        val exportedSafData = mutableMapOf<String, ByteArray>()
        private var counter = 0

        override fun probeSafDirectoryBytes(folderUri: String): Long? = safDirectoryBytes
        override fun probeFileDescriptorBytes(fd: FileDescriptor): Long? = fdBytes
        override fun isDescriptorSeekable(descriptor: RecordingDescriptor): Boolean = seekableDescriptor
        override fun validatePlayableMp4(handle: LocalRecordingHandle): Boolean = validMp4
        override fun availableBytesForDirectory(dir: File): Long = stagingDirBytes
        override fun primaryMoviesAvailableBytes(): Long = primaryBytes
        override fun legacyMoviesOghDirectory(): File = File(root, "Movies/Ogh")
        override fun stagingDirectory(): File = File(root, "cache/ogh_recordings")

        override fun createSafDocument(folderUri: String, fileName: String, mimeType: String): String =
            "$folderUri/doc_${++counter}_$fileName"

        override fun openSafDescriptor(uri: String): RecordingDescriptor = FakeDescriptor()

        override fun createMediaStoreVideo(
            fileName: String,
            mimeType: String,
            relativeDir: String,
        ): Pair<String, RecordingDescriptor> = "content://media/external/video/${++counter}" to FakeDescriptor()

        override fun clearMediaStorePending(uri: String): Int {
            if (failMediaStoreUpdate) error("resolver failure")
            return mediaStoreUpdateRows
        }

        override fun copyFileToSaf(source: File, destinationUri: String): Long {
            if (failSafCopy) error("copy failure")
            val bytes = source.readBytes()
            exportedSafData[destinationUri] = bytes
            return bytes.size.toLong()
        }

        override fun scanLegacyFile(file: File, mimeType: String) = Unit
        override fun deleteMediaStore(uri: String) {
            deletedMediaStoreUris.add(uri)
        }

        override fun deleteSafDocument(uri: String) {
            deletedSafUris.add(uri)
        }
    }
}

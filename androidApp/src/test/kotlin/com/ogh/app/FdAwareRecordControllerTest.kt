package org.aossie.ogh

import android.media.MediaCodec
import android.media.MediaFormat
import com.pedro.common.AudioCodec
import com.pedro.common.VideoCodec
import com.pedro.library.base.recording.RecordController
import java.io.FileDescriptor
import java.nio.ByteBuffer
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame
import kotlin.test.assertTrue

class FdAwareRecordControllerTest {

    @Test
    fun startRecord_routesDescriptorWhenPendingAndPathOtherwise() {
        val fake = FakeRecordController()
        val controller = FdAwareRecordController(fake)
        val fd = FileDescriptor()

        controller.setPendingFileDescriptor(fd)
        controller.startRecord("/ignored", null, RecordController.RecordTracks.VIDEO)
        assertSame(fd, fake.lastStartedFd)
        assertEquals(null, fake.lastStartedPath)

        controller.stopRecord()
        controller.startRecord("/tmp/out.mp4", null, RecordController.RecordTracks.VIDEO)
        assertEquals(null, fake.lastStartedFd)
        assertEquals("/tmp/out.mp4", fake.lastStartedPath)
    }

    @Test
    fun recordFrames_areBlockedUntilStartRecordCompletesAndStoppedOnStop() {
        val fake = FakeRecordController()
        val controller = FdAwareRecordController(fake)
        val buf = ByteBuffer.allocate(4)
        val info = MediaCodec.BufferInfo()

        controller.recordVideo(buf, info)
        controller.recordAudio(buf, info)
        assertEquals(0, fake.videoFrames)
        assertEquals(0, fake.audioFrames)

        fake.onDuringStartRecord = {
            // Simulate live streaming encoder pushing a keyframe while MediaMuxer is not yet assigned.
            controller.recordVideo(buf, info)
            controller.recordAudio(buf, info)
        }
        controller.setVideoFormat(MediaFormat())
        controller.setAudioFormat(MediaFormat())
        controller.startRecord("/tmp/out.mp4", null, RecordController.RecordTracks.ALL)
        assertEquals(0, fake.videoFrames)
        assertEquals(0, fake.audioFrames)

        controller.recordVideo(buf, info)
        controller.recordAudio(buf, info)
        assertEquals(1, fake.videoFrames)
        assertEquals(1, fake.audioFrames)

        controller.stopRecord()
        controller.recordVideo(buf, info)
        assertEquals(1, fake.videoFrames)
    }

    @Test
    fun firstSampleCallback_ignoresCodecConfigAndFiresOncePerSession() {
        val fake = FakeRecordController()
        val controller = FdAwareRecordController(fake)
        var firstSampleCount = 0
        controller.setOnFirstSampleWritten { firstSampleCount += 1 }

        val buf = ByteBuffer.allocate(8)
        val configInfo = MediaCodec.BufferInfo().apply {
            size = 8
            flags = MediaCodec.BUFFER_FLAG_CODEC_CONFIG
        }
        val frameInfo = MediaCodec.BufferInfo().apply {
            size = 8
            flags = MediaCodec.BUFFER_FLAG_KEY_FRAME
        }

        controller.setVideoFormat(MediaFormat())
        controller.setAudioFormat(MediaFormat())
        controller.startRecord("/tmp/out.mp4", null, RecordController.RecordTracks.ALL)

        controller.recordVideo(buf, configInfo)
        assertEquals(0, firstSampleCount)

        controller.recordVideo(buf, frameInfo)
        controller.recordVideo(buf, frameInfo)
        assertEquals(1, firstSampleCount)

        controller.stopRecord()
        controller.setOnFirstSampleWritten { firstSampleCount += 1 }
        controller.startRecord("/tmp/out2.mp4", null, RecordController.RecordTracks.ALL)
        controller.recordVideo(buf, frameInfo)
        assertEquals(2, firstSampleCount)
    }

    @Test
    fun prematureRecordingStatusBeforeMuxerReadyOrMissingFormatsReportsError() {
        val fake = FakeRecordController()
        val controller = FdAwareRecordController(fake)
        val statuses = mutableListOf<RecordController.Status>()
        val errors = mutableListOf<Throwable?>()
        val listener = object : RecordController.Listener {
            override fun onStatusChange(status: RecordController.Status) {
                statuses.add(status)
            }

            override fun onError(e: Exception?) {
                errors.add(e)
            }
        }

        // Case 1: VIDEO/ALL emits RECORDING inside startRecord before muxerReady -> rejected as error.
        controller.setVideoFormat(MediaFormat())
        controller.setAudioFormat(MediaFormat())
        fake.onDuringStartRecord = {
            fake.lastListener?.onStatusChange(RecordController.Status.RECORDING)
        }
        controller.startRecord("/tmp/out.mp4", listener, RecordController.RecordTracks.ALL)
        assertTrue(statuses.isEmpty())
        assertEquals(1, errors.size)

        // Case 2: AUDIO-only synchronous init inside startRecord delivers RECORDING after startRecord returns.
        statuses.clear()
        errors.clear()
        controller.stopRecord()
        fake.onDuringStartRecord = {
            fake.lastListener?.onStatusChange(RecordController.Status.RECORDING)
        }
        controller.startRecord("/tmp/audio.mp4", listener, RecordController.RecordTracks.AUDIO)
        assertEquals(listOf(RecordController.Status.RECORDING), statuses)
        assertTrue(errors.isEmpty())
    }

    @Test
    fun startRecordFailure_keepsFrameGateClosedAndClearsPendingFd() {
        val fake = FakeRecordController()
        val controller = FdAwareRecordController(fake)
        val buf = ByteBuffer.allocate(4)
        val info = MediaCodec.BufferInfo()

        controller.setPendingFileDescriptor(FileDescriptor())
        fake.failStart = true
        assertFailsWith<IllegalStateException> {
            controller.startRecord("/tmp/out.mp4", null, RecordController.RecordTracks.VIDEO)
        }

        controller.recordVideo(buf, info)
        assertEquals(0, fake.videoFrames)

        fake.failStart = false
        controller.startRecord("/tmp/fallback.mp4", null, RecordController.RecordTracks.VIDEO)
        assertEquals(null, fake.lastStartedFd)
        assertEquals("/tmp/fallback.mp4", fake.lastStartedPath)
    }

    private class FakeRecordController : RecordController {
        var lastStartedPath: String? = null
        var lastStartedFd: FileDescriptor? = null
        var lastListener: RecordController.Listener? = null
        var onDuringStartRecord: (() -> Unit)? = null
        var failStart = false
        var videoFrames = 0
        var audioFrames = 0

        override fun startRecord(
            path: String,
            listener: RecordController.Listener?,
            tracks: RecordController.RecordTracks,
        ) {
            if (failStart) error("boom")
            lastStartedPath = path
            lastStartedFd = null
            lastListener = listener
            onDuringStartRecord?.invoke()
        }

        override fun startRecord(
            fd: FileDescriptor,
            listener: RecordController.Listener?,
            tracks: RecordController.RecordTracks,
        ) {
            if (failStart) error("boom")
            lastStartedFd = fd
            lastStartedPath = null
            lastListener = listener
            onDuringStartRecord?.invoke()
        }

        override fun stopRecord() = Unit
        override fun recordVideo(videoBuffer: ByteBuffer, videoInfo: MediaCodec.BufferInfo) {
            videoFrames += 1
        }
        override fun recordAudio(audioBuffer: ByteBuffer, audioInfo: MediaCodec.BufferInfo) {
            audioFrames += 1
        }
        override fun setVideoFormat(videoFormat: MediaFormat) = Unit
        override fun setAudioFormat(audioFormat: MediaFormat) = Unit
        override fun resetFormats() = Unit
        override fun isRunning(): Boolean = false
        override fun isRecording(): Boolean = false
        override fun setVideoCodec(videoCodec: VideoCodec) = Unit
        override fun setAudioCodec(audioCodec: AudioCodec) = Unit
        override fun pauseRecord() = Unit
        override fun resumeRecord() = Unit
        override fun updateInfo(videoCodec: VideoCodec, audioCodec: AudioCodec) = Unit
        override fun getVideoCodec(): VideoCodec = VideoCodec.H264
        override fun getAudioCodec(): AudioCodec = AudioCodec.AAC
        override fun setRequestKeyFrame(requestKeyFrame: RecordController.RequestKeyFrame?) = Unit
        override fun getStatus(): RecordController.Status = RecordController.Status.STOPPED
    }
}
